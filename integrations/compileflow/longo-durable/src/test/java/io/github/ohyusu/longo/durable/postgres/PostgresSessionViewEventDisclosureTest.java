package io.github.ohyusu.longo.durable.postgres;

import java.sql.Statement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.ReadCut;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Isolated Event cursor oracle; it does not provide production disclosure authorization.
 */
class PostgresSessionViewEventDisclosureTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DOMAIN = "event-domain";
    private static final String SNAPSHOT = "snap-1";
    private static final String VIEW = "view-test";
    private static final byte[] SECRET = new byte[32];
    private static final SessionRef SESSION = SessionRef.of("scope-1", "session-1");
    private static final ReadCut CUT = new ReadCut(SESSION.scope(), 2, VIEW, Instant.parse("2026-10-25T00:00:00Z"));
    private static final Instant EXPIRY = Instant.parse("2030-01-01T00:00:00Z");
    private static final String OWNER = "sha256:" + "a".repeat(64);

    @Test
    void hiddenEffectNotificationsAdvanceOnlyTheValidatedSourcePrefix() throws Exception {
        AtomicInteger reads = new AtomicInteger(), acl = new AtomicInteger();
        byte[] bytes =
                view()
            .events(database(effectEvents(1, 2), reads), owner(), SESSION, CUT, cursor(0), c -> {
                acl.incrementAndGet();
                return false;
            })
            .bytes();
        var result = JSON.readTree(bytes);
        assertThat(result.path("events").size()).isZero();
        assertThat(result.path("coverage").path("throughSequence").asString()).isEqualTo("2");
        assertThat(result.path("nextCursor").asString()).isEqualTo(cursor(2));
        assertThat(acl).hasValue(1);
        assertThat(reads).hasValue(1);
    }

    @Test
    void authorizedEffectNotificationsKeepTheExactTurnButNoBusinessPayload() throws Exception {
        AtomicInteger reads = new AtomicInteger(), acl = new AtomicInteger();
        var result = JSON.readTree(view()
            .events(database(effectEvents(1, 2), reads), owner(), SESSION, CUT, cursor(0), c -> {
                acl.incrementAndGet();
                return true;
            })
            .bytes());
        assertThat(result.path("events").size()).isEqualTo(2);
        assertThat(result.path("events").get(0).path("kind").asString()).isEqualTo("EFFECT_OBSERVED");
        assertThat(result.path("events").get(1).path("subject").path("type").asString()).isEqualTo("TURN");
        assertThat(result.path("events").get(1).path("subject").path("turnRef").path("turnId").asString()).isEqualTo(
                "turn-1");
        assertThat(result.path("coverage").path("throughSequence").asString()).isEqualTo("2");
        assertThat(acl).hasValue(1);
        assertThat(reads).hasValue(1);
    }

    @Test
    void aTamperedCursorCannotProbeEventVisibility() throws Exception {
        AtomicInteger reads = new AtomicInteger(), acl = new AtomicInteger();
        assertThatThrownBy(() -> view()
            .events(database(effectEvents(1, 2), reads), owner(), SESSION, CUT, SNAPSHOT + ".0." + "0".repeat(64), c -> {
                acl.incrementAndGet();
                return true;
            }))
            .isInstanceOfSatisfying(SessionAuthorityException.class, e -> assertThat(e.reason())
                .isEqualTo(SessionAuthorityException.Reason.INVALID_CURSOR));
        assertThat(reads).hasValue(0);
        assertThat(acl).hasValue(0);
    }

    @Test
    void hiddenEventsCannotSkipARevisionGap() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        assertThatThrownBy(() -> view()
            .events(database(effectEvents(1, 3), reads), owner(), SESSION, new ReadCut(SESSION.scope(), 3, VIEW,
                    CUT.observedAt()), cursor(0), c -> false))
            .isInstanceOfSatisfying(SessionAuthorityException.class, e -> assertThat(e.reason())
                .isEqualTo(SessionAuthorityException.Reason.CURSOR_GAP));
        assertThat(reads).hasValue(1);
    }

    @Test
    void currentDisclosureFailureDoesNotProduceAnyEventPage() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        assertThatThrownBy(() -> view()
            .events(database(effectEvents(1, 2), reads), owner(), SESSION, CUT, cursor(0), c -> {
                throw new SessionAuthorityException(SessionAuthorityException.Reason.UNAUTHORIZED);
            }))
            .isInstanceOfSatisfying(SessionAuthorityException.class, e -> assertThat(e.reason())
                .isEqualTo(SessionAuthorityException.Reason.UNAUTHORIZED));
        assertThat(reads).hasValue(1);
    }

    private static PostgresSessionViews view() throws IOException {
        byte[] profile;
        try (var input =
                PostgresSessionViewEventDisclosureTest.class.getResourceAsStream("/material-v2/readonly-profile.json")) {
            if (input == null) {
                throw new IOException("Exact profile fixture missing");
            }
            profile = input.readAllBytes();
        }
        EffectiveProfile effective = ProfileReaderV1.readEffective(profile, 1_048_576);
        return new PostgresSessionViews(DOMAIN,
                new SessionContractSettings(effective, "sha256:" + "b".repeat(64), "event-test-materials", 1, 1, 1, ref -> Optional.empty(), (
                                                                                                                                                     actor,
                                                                                                                                                     owner,
                                                                                                                                                     action
                                                                                                                                             ) -> false));
    }

    private static TrustedOwner owner() {
        return new TrustedOwner(new IntentActor("fixture-iam", "owner", ActorKind.HUMAN), OWNER, action -> true);
    }

    private static String cursor(long after) throws Exception {
        String key = SNAPSHOT + "." + after;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET, "HmacSHA256"));
        return key + "." + HexFormat.of().formatHex(mac.doFinal(key.getBytes(StandardCharsets.US_ASCII)));
    }

    private record EventRow(long revision, byte[] bytes) {}

    private static List<EventRow> effectEvents(long... revisions) {
        List<EventRow> rows = new ArrayList<>();
        for (long revision : revisions) {
            byte[] bytes = PostgresSessionMaterials.canonical(Map.of("turnRef",
                    Map.of("sessionRef", Map.of("scope", SESSION.scope(), "sessionId", SESSION.sessionId()), "turnId",
                            "turn-1"), "operationRef", Map.of("scope", SESSION.scope(), "operationId", "operation-1"),
                    "effectRevision", Long.toString(revision)));
            rows.add(new EventRow(revision, bytes));
        }
        return rows;
    }

    private static Connection database(List<EventRow> events, AtomicInteger reads) {
        return proxy(Connection.class, (ignored, method, args) -> {
            if (method.getName().equals("createStatement")) {
                return proxy(Statement.class, (statement, action, parameters) -> switch (action.getName()) {
                    case "close" -> null;
                    case "executeQuery" -> {
                        assertThat(parameters[0]).isEqualTo("SELECT clock_timestamp()");
                        AtomicInteger calls = new AtomicInteger();
                        yield proxy(ResultSet.class, (result, read, values) -> switch (read.getName()) {
                            case "next" -> calls.getAndIncrement() == 0;
                            case "getTimestamp" -> {
                                assertThat(values[0]).isEqualTo(1);
                                yield Timestamp.from(Instant.parse("2026-10-25T00:00:01Z"));
                            }
                            case "close" -> null;
                            default -> throw new AssertionError("Unexpected Clock operation " + read);
                        });
                    }
                    default -> throw new AssertionError("Unexpected Clock statement " + action);
                });
            }
            if (!method.getName().equals("prepareStatement")) {
                throw new AssertionError("Unexpected Connection operation " + method);
            }
            String sql = (String) args[0];
            if (sql.contains("FROM cfa_session_view_snapshot")) {
                return statement(() -> snapshotResult());
            }
            if (sql.contains("FROM cfa_durable_session_revision_fact")) {
                return statement(() -> {
                    reads.incrementAndGet();
                    return eventsResult(events);
                });
            }
            throw new AssertionError("Unexpected query " + sql);
        });
    }

    @FunctionalInterface
    private interface QueryResult {
        ResultSet get() throws Exception;
    }

    private static PreparedStatement statement(QueryResult result) {
        return proxy(PreparedStatement.class, (ignored, method, args) -> switch (method.getName()) {
            case "setObject", "setTimestamp", "close" -> null;
            case "executeQuery" -> result.get();
            default -> throw new AssertionError("Unexpected Statement operation " + method);
        });
    }

    private static ResultSet snapshotResult() {
        AtomicInteger pos = new AtomicInteger();
        return proxy(ResultSet.class, (ignored, method, args) -> {
            String name = method.getName();
            if (name.equals("next")) {
                return pos.getAndIncrement() == 0;
            }
            if (name.equals("close")) {
                return null;
            }
            String column = (String) args[0];
            return switch (name) {
                case "getString" -> switch (column) {
                    case "scope_id" -> DOMAIN;
                    case "scope_ref" -> SESSION.scope();
                    case "session_id" -> SESSION.sessionId();
                    case "owner_binding_ref" -> OWNER.substring(7);
                    case "view_ref" -> VIEW;
                    default -> throw new AssertionError(column);
                };
                case "getLong" -> {
                    assertThat(column).isEqualTo("tail_sequence");
                    yield 0L;
                }
                case "getTimestamp" -> {
                    assertThat(column).isEqualTo("cursor_expires_at");
                    yield Timestamp.from(EXPIRY);
                }
                case "getBytes" -> {
                    assertThat(column).isEqualTo("cursor_key");
                    yield SECRET.clone();
                }
                default -> throw new AssertionError("Unexpected Snapshot operation " + method);
            };
        });
    }

    private static ResultSet eventsResult(List<EventRow> events) {
        AtomicInteger pos = new AtomicInteger(-1);
        return proxy(ResultSet.class, (ignored, method, args) -> {
            String name = method.getName();
            if (name.equals("next")) {
                return pos.incrementAndGet() < events.size();
            }
            if (name.equals("close")) {
                return null;
            }
            EventRow current = events.get(pos.get());
            String column = (String) args[0];
            return switch (name) {
                case "getString" -> switch (column) {
                    case "kind" -> "EFFECT_OBSERVED";
                    case "fact_digest" -> EvidenceDigests.sha256(current.bytes());
                    default -> throw new AssertionError(column);
                };
                case "getLong" -> {
                    assertThat(column).isEqualTo("revision");
                    yield current.revision();
                }
                case "getBytes" -> {
                    assertThat(column).isEqualTo("fact_bytes");
                    yield current.bytes();
                }
                default -> throw new AssertionError("Unexpected Event operation " + method);
            };
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
