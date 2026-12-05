package io.github.ohyusu.longo.durable.postgres;

import java.sql.Statement;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.function.Executable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.session.EventPage;
import io.github.ohyusu.longo.api.session.IntentFingerprint;
import io.github.ohyusu.longo.api.session.SessionEvent;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.ReadCut;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Original producer fact bytes through the public event decoder; no PostgreSQL execution. */
class PostgresSessionViewEventKindsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DOMAIN = "event-domain", SNAPSHOT = "snap-1", VIEW = "view-test";
    private static final byte[] SECRET = new byte[32];
    private static final SessionRef SESSION = SessionRef.of("scope-1", "session-1");
    private static final TurnRef TURN = TurnRef.of(SESSION, "turn-1");
    private static final UUID RUN = UUID.fromString("bc9ac686-dd5a-4f2d-b8e3-faccc4eefaf9");
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");
    private static final Instant EXPIRY = Instant.parse("2030-01-01T00:00:00Z");
    private static final String OWNER = "sha256:" + "a".repeat(64);

    @Test
    void publicationRetainsTheOriginalTurnAndAdvancesThePublicCursor() throws Exception {
        var row = new EventRow(1, "TURN_OBSERVED",
                PostgresSessionAuthority.facts("publication", RUN.toString(), "b".repeat(64)));
        EventPage page = page(List.of(row));
        assertThat(page.events()).hasSize(1);
        assertThat(page.events().get(0).kind()).isEqualTo(SessionEvent.Kind.TURN_OBSERVED);
        assertThat(page.events().get(0).subject().turnRef()).contains(TURN);
        assertThat(page.throughSequence()).isEqualTo(1);
        assertThat(page.nextCursor()).isEqualTo(cursor(1));
    }

    @Test
    void existingTurnObservedReaderAcceptsNativeReviewJsonAndRetainsFramedFacts() throws Exception {
        for (boolean blocked : List.of(true, false)) {
            byte[] source = JSON.writeValueAsBytes(Map.of("schema", PostgresSessionNativeReview.SCHEMA,
                    "runId", RUN.toString(), "turnId", TURN.turnId(), "reviewRequired", blocked));
            byte[] bytes = body(List.of(new EventRow(1, PostgresSessionNativeReview.KIND, source)));
            EventPage page = ObservationReader.events(bytes);
            assertThat(page.events()).hasSize(1);
            assertThat(page.events().get(0).kind()).isEqualTo(SessionEvent.Kind.TURN_OBSERVED);
            assertThat(page.events().get(0).subject().turnRef()).contains(TURN);
            assertThat(new String(bytes, StandardCharsets.UTF_8)).doesNotContain(
                    "reviewRequired", PostgresSessionNativeReview.SCHEMA, RUN.toString());
            // The production reader is byte-identical to the before source. Its original
            // framed TURN_OBSERVED branch remains readable alongside the new JSON subtype.
            EventPage mixed = page(List.of(
                    new EventRow(1, "TURN_OBSERVED", PostgresSessionAuthority.facts(
                            "binding", RUN.toString(), "b".repeat(64))),
                    new EventRow(2, PostgresSessionNativeReview.KIND, source)));
            assertThat(mixed.events()).hasSize(2);
            assertThat(mixed.events()).allSatisfy(event -> {
                assertThat(event.kind()).isEqualTo(SessionEvent.Kind.TURN_OBSERVED);
                assertThat(event.subject().turnRef()).contains(TURN);
            });
            assertThat(mixed.throughSequence()).isEqualTo(2);
        }
    }

    @Test
    void contextPreparationRetainsTheOriginalAcceptedCommand() throws Exception {
        assertContextCommand(false);
    }

    @Test
    void contextCancellationRetainsItsOwnCommandRatherThanThePreparation() throws Exception {
        assertContextCommand(true);
    }

    @Test
    void contextStateChangesAreCoarseSessionBoundariesWithNoPrivatePayload() throws Exception {
        List<EventRow> rows = List.of(
                new EventRow(1, "CONTEXT_RUNNING", PostgresSessionAuthority.facts("prepare-1", RUN.toString())),
                new EventRow(1, "CONTEXT_RECORDED", PostgresSessionAuthority.facts("prepare-1", RUN.toString(), "c".repeat(64))),
                new EventRow(1, "CONTEXT_EXPIRED", PostgresSessionAuthority.facts("prepare-1")),
                new EventRow(1, "CONTEXT_ADOPTED", JSON.writeValueAsBytes(Map.of(
                        "schema", "cfa.context-adopted/1", "turnId", TURN.turnId(), "preparation", "prepare-1",
                        "contextRevision", "1", "proofRef", "sha256:" + "d".repeat(64)))));
        assertAll(rows.stream().map(row -> (Executable) () -> {
            byte[] body = body(List.of(row));
            EventPage page = ObservationReader.events(body);
            assertThat(page.events()).hasSize(1);
            assertThat(page.events().get(0).kind()).isEqualTo(SessionEvent.Kind.SESSION_BOUNDARY);
            assertThat(page.events().get(0).subject().sessionRef()).contains(SESSION);
            assertThat(page.throughSequence()).isEqualTo(1);
            assertThat(page.nextCursor()).isEqualTo(cursor(1));
            assertThat(new String(body, StandardCharsets.UTF_8)).doesNotContain(
                    "prepare-1", "proofRef", "contextRevision", "CONTEXT_", "d".repeat(64));
        }));
    }

    @Test
    void aPublicationCannotInventATurnOutsideTheSelectedSession() {
        var row = new EventRow(1, "TURN_OBSERVED", PostgresSessionAuthority.facts("publication",
                "03eaaac0-a2a7-4b3c-a7d5-67ef83e4eb43", "b".repeat(64)));
        assertIntegrity(() -> page(List.of(row)));
    }

    @Test
    void anUnknownInternalKindRemainsAnIntegrityFailure() {
        var row = new EventRow(1, "CONTEXT_UNRECOGNIZED", PostgresSessionAuthority.facts("prepare-1"));
        assertIntegrity(() -> page(List.of(row)));
    }

    @Test
    void aContextReceiptCannotChangeTheSelectedScope() throws Exception {
        var other = SessionRef.of("another-scope", "session-1");
        var row = new EventRow(1, "CONTEXT_PREPARED", CommandReceiptCodec.encode(receipt(false, other)).bytes());
        assertIntegrity(() -> page(List.of(row)));
    }

    @Test
    void childAdmissionAndSettlementRetainTheirOriginalCommandIdentities() throws Exception {
        var profile = EffectiveProfile.withManagedChildSessions(profile(), 1, 2);
        var accepted = CommandRef.of(SESSION.scope(), "child-work");
        for (boolean settle : List.of(false, true)) {
            var command = settle ? CommandRef.of(SESSION.scope(), "child-settlement") : accepted;
            CommandReceipt.Result result = settle ? new CommandReceipt.ChildWorkTargeted(TURN, 1)
                    : new CommandReceipt.ChildWorkAccepted(TURN, accepted, 1);
            var receipt = CommandReceipt.of(command, settle ? CommandReceipt.Kind.SETTLE_CHILD_WORK
                    : CommandReceipt.Kind.SUBMIT_CHILD,
                    IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, "sha256:" + "f".repeat(64)),
                    1, NOW, profile, result);
            EventPage page = page(List.of(new EventRow(1, settle ? "CHILD_WORK_SETTLED" : "CHILD_WORK_ACCEPTED",
                    CommandReceiptCodec.encode(receipt).bytes())));
            assertThat(page.events()).hasSize(1);
            assertThat(page.events().get(0).kind()).isEqualTo(SessionEvent.Kind.COMMAND_ADMITTED);
            assertThat(page.events().get(0).subject().commandRef()).contains(command);
            assertThat(page.throughSequence()).isEqualTo(1);
            assertThat(page.nextCursor()).isEqualTo(cursor(1));
        }
    }

    @Test
    void childStateChangesAdvanceTheCursorWithoutDisclosingPrivateWork() throws Exception {
        byte[] privateFact = JSON.writeValueAsBytes(Map.of("childSessionId", "private-child",
                "delivery", "private-output", "proofRef", "sha256:" + "d".repeat(64)));
        for (String kind : List.of("CHILD_DISPATCHED", "CHILD_DELIVERED", "CHILD_ADOPTED",
                "CHILD_NOT_DISPATCHED", "CHILD_CANCEL_REQUESTED", "CHILD_TERMINAL_OBSERVED")) {
            byte[] bytes = body(List.of(new EventRow(1, kind, privateFact)));
            EventPage page = ObservationReader.events(bytes);
            assertThat(page.events()).hasSize(1);
            assertThat(page.events().get(0).kind()).isEqualTo(SessionEvent.Kind.SESSION_BOUNDARY);
            assertThat(page.events().get(0).subject().sessionRef()).contains(SESSION);
            assertThat(page.throughSequence()).isEqualTo(1);
            assertThat(page.nextCursor()).isEqualTo(cursor(1));
            assertThat(new String(bytes, StandardCharsets.UTF_8)).doesNotContain(
                    "private-child", "private-output", "proofRef", kind, "d".repeat(64));
        }
    }

    @Test
    void preparationFailureRetainsTheOriginalTurnWithoutDisclosingItsDiagnostic() throws Exception {
        byte[] bytes = body(List.of(new EventRow(1, "TURN_OBSERVED", PostgresSessionAuthority.facts(
                "preparationFailed", TURN.turnId(), "private preparation diagnostic", "b".repeat(64)))));
        EventPage page = ObservationReader.events(bytes);
        assertThat(page.events()).hasSize(1);
        assertThat(page.events().get(0).kind()).isEqualTo(SessionEvent.Kind.TURN_OBSERVED);
        assertThat(page.events().get(0).subject().turnRef()).contains(TURN);
        assertThat(page.throughSequence()).isEqualTo(1);
        assertThat(page.nextCursor()).isEqualTo(cursor(1));
        assertThat(new String(bytes, StandardCharsets.UTF_8)).doesNotContain(
                "preparationFailed", "private preparation diagnostic", "b".repeat(64));
    }

    @Test
    void preparationFailureRequiresBothOriginalTurnAndBarrier() {
        assertIntegrity(() -> page(List.of(new EventRow(1, "TURN_OBSERVED", PostgresSessionAuthority.facts(
                "preparationFailed", "another-turn", "diagnostic", "b".repeat(64))))));
        assertIntegrity(() -> page(List.of(new EventRow(1, "TURN_OBSERVED", PostgresSessionAuthority.facts(
                "preparationFailed", TURN.turnId(), "diagnostic", "c".repeat(64))))));
        assertIntegrity(() -> page(List.of(new EventRow(1, "TURN_OBSERVED", PostgresSessionAuthority.facts(
                "preparationFailed", TURN.turnId(), "diagnostic")))));
    }

    private static void assertContextCommand(boolean cancel) throws Exception {
        CommandReceipt original = receipt(cancel, SESSION);
        EventPage page = page(List.of(new EventRow(1, cancel ? "CONTEXT_CANCELLED" : "CONTEXT_PREPARED",
                CommandReceiptCodec.encode(original).bytes())));
        assertThat(page.events()).hasSize(1);
        assertThat(page.events().get(0).kind()).isEqualTo(SessionEvent.Kind.COMMAND_ADMITTED);
        assertThat(page.events().get(0).subject().commandRef()).contains(original.commandRef());
        assertThat(page.throughSequence()).isEqualTo(1);
        assertThat(page.nextCursor()).isEqualTo(cursor(1));
    }

    private static CommandReceipt receipt(boolean cancel, SessionRef session) throws IOException {
        CommandRef preparation = CommandRef.of(session.scope(), "prepare-1");
        CommandReceipt.Result result = cancel ? new CommandReceipt.ContextWorkTargeted(session, preparation)
                : new CommandReceipt.ContextWorkAccepted(ContextPreparationRequest.Kind.RETRIEVAL,
                        TurnRef.of(session, TURN.turnId()), RunId.of(RUN.toString()), Optional.empty(), 0, 0);
        return CommandReceipt.of(cancel ? CommandRef.of(session.scope(), "cancel-1") : preparation,
                cancel ? CommandReceipt.Kind.CANCEL_CONTEXT_WORK : CommandReceipt.Kind.PREPARE_CONTEXT,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, "sha256:" + "f".repeat(64)),
                1, NOW, profile(), result);
    }

    private static EffectiveProfile profile() throws IOException {
        byte[] bytes;
        try (var input = PostgresSessionViewEventKindsTest.class.getResourceAsStream("/material-v2/readonly-profile.json")) {
            if (input == null) throw new IOException("Exact profile fixture missing");
            bytes = input.readAllBytes();
        }
        var original = ProfileReaderV1.readEffective(bytes, 1_048_576);
        var updates = EffectiveProfile.withSessionUpdates(original, 1);
        var pauses = EffectiveProfile.withTurnPauseControls(updates, 1);
        return EffectiveProfile.withManagedRetrieval(EffectiveProfile.withTurnPublication(pauses),
                EffectiveProfile.ContextLimits.standard(), List.of("fixture-source"));
    }

    private static EventPage page(List<EventRow> rows) throws Exception {
        return ObservationReader.events(body(rows));
    }

    private static byte[] body(List<EventRow> rows) throws Exception {
        var settings = new SessionContractSettings(profile(), "sha256:" + "b".repeat(64), "event-test-materials",
                1, 1, 1, ref -> Optional.empty(), (actor, owner, action) -> false);
        var views = new PostgresSessionViews(DOMAIN, settings);
        var owner = new TrustedOwner(new IntentActor("fixture-iam", "owner", ActorKind.HUMAN), OWNER, action -> true);
        return views.events(database(rows), owner, SESSION, new ReadCut(SESSION.scope(), rows.stream().mapToLong(EventRow::revision).max().orElse(1), VIEW, NOW), cursor(0),
                connection -> { throw new AssertionError("Context/publication cannot grant effect disclosure"); }).bytes();
    }

    private static void assertIntegrity(ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(SessionAuthorityException.class,
                failure -> assertThat(failure.reason()).isEqualTo(SessionAuthorityException.Reason.INTEGRITY_FAILURE));
    }

    private static String cursor(long after) throws Exception {
        String value = SNAPSHOT + "." + after;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET, "HmacSHA256"));
        return value + "." + HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.US_ASCII)));
    }

    private record EventRow(long revision, String kind, byte[] bytes) {}

    private static Connection database(List<EventRow> events) {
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
                                yield Timestamp.from(NOW.plusSeconds(1));
                            }
                            case "close" -> null;
                            default -> throw new AssertionError("Unexpected clock operation " + read);
                        });
                    }
                    default -> throw new AssertionError("Unexpected clock statement " + action);
                });
            }
            if (!method.getName().equals("prepareStatement")) throw new AssertionError("Unexpected Connection operation " + method);
            String sql = (String) args[0];
            if (sql.equals("SELECT * FROM cfa_session_view_snapshot WHERE snapshot_ref=?")) {
                return statement(bound -> {
                    assertThat(bound).containsExactlyEntriesOf(Map.of(1, SNAPSHOT));
                    return snapshotResult();
                });
            }
            if (sql.contains("FROM cfa_durable_session_revision_fact")) {
                assertThat(sql).contains("scope_id=? AND session_id=? AND revision>?");
                return statement(bound -> {
                    assertThat(bound).containsExactlyInAnyOrderEntriesOf(Map.of(1, DOMAIN, 2, SESSION.sessionId(), 3, 0L, 4, 100));
                    return eventsResult(events);
                });
            }
            if (sql.equals("SELECT turn_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id=?")
                    || sql.equals("SELECT turn_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?")
                    || sql.equals("SELECT turn_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND barrier_evidence_ref=?")) {
                return statement(bound -> {
                    assertThat(bound).hasSize(3).containsEntry(1, DOMAIN).containsEntry(2, SESSION.sessionId());
                    Object expected = sql.endsWith("run_id=?") ? RUN
                            : sql.endsWith("turn_id=?") ? TURN.turnId() : "b".repeat(64);
                    AtomicInteger position = new AtomicInteger();
                    return proxy(ResultSet.class, (result, read, values) -> switch (read.getName()) {
                        case "next" -> expected.equals(bound.get(3)) && position.getAndIncrement() == 0;
                        case "getString" -> { assertThat(values[0]).isEqualTo(1); yield TURN.turnId(); }
                        case "close" -> null;
                        default -> throw new AssertionError("Unexpected Turn operation " + read);
                    });
                });
            }
            throw new AssertionError("Unexpected query " + sql);
        });
    }

    @FunctionalInterface
    private interface QueryResult { ResultSet get(Map<Integer, Object> bound) throws Exception; }

    private static PreparedStatement statement(QueryResult result) {
        Map<Integer, Object> bound = new HashMap<>();
        return proxy(PreparedStatement.class, (ignored, method, args) -> switch (method.getName()) {
            case "setObject", "setTimestamp" -> { bound.put((Integer) args[0], args[1]); yield null; }
            case "close" -> null;
            case "executeQuery" -> result.get(bound);
            default -> throw new AssertionError("Unexpected Statement operation " + method);
        });
    }

    private static ResultSet snapshotResult() {
        AtomicInteger pos = new AtomicInteger();
        return proxy(ResultSet.class, (ignored, method, args) -> {
            String name = method.getName();
            if (name.equals("next")) return pos.getAndIncrement() == 0;
            if (name.equals("close")) return null;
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
                case "getLong" -> { assertThat(column).isEqualTo("tail_sequence"); yield 0L; }
                case "getTimestamp" -> { assertThat(column).isEqualTo("cursor_expires_at"); yield Timestamp.from(EXPIRY); }
                case "getBytes" -> { assertThat(column).isEqualTo("cursor_key"); yield SECRET.clone(); }
                default -> throw new AssertionError("Unexpected Snapshot operation " + method);
            };
        });
    }

    private static ResultSet eventsResult(List<EventRow> events) {
        AtomicInteger pos = new AtomicInteger(-1);
        return proxy(ResultSet.class, (ignored, method, args) -> {
            String name = method.getName();
            if (name.equals("next")) return pos.incrementAndGet() < events.size();
            if (name.equals("close")) return null;
            EventRow current = events.get(pos.get());
            String column = (String) args[0];
            return switch (name) {
                case "getString" -> switch (column) {
                    case "kind" -> current.kind();
                    case "fact_digest" -> EvidenceDigests.sha256(current.bytes());
                    default -> throw new AssertionError(column);
                };
                case "getLong" -> { assertThat(column).isEqualTo("revision"); yield current.revision(); }
                case "getBytes" -> { assertThat(column).isEqualTo("fact_bytes"); yield current.bytes(); }
                default -> throw new AssertionError("Unexpected Event operation " + method);
            };
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
