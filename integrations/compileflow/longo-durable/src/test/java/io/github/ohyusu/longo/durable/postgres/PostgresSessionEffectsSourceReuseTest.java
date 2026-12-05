package io.github.ohyusu.longo.durable.postgres;

import java.sql.Array;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** At-cut source ownership and current authorization; controlled JDBC rows are not a PG qualification. */
class PostgresSessionEffectsSourceReuseTest {
    private static final SessionRef SESSION = SessionRef.of("source-scope", "source-session");
    private static final TurnRef TURN = TurnRef.of(SESSION, "source-turn");
    private static final String OPERATION = "op_" + "a".repeat(64);
    private static final List<String> SOURCES = List.of("sha256:" + "b".repeat(64));
    private static final Instant OBSERVED = Instant.parse("2026-10-26T00:00:00Z");
    private static final TrustedOwner OWNER = new TrustedOwner(
            new IntentActor("fixture-iam", "owner", ActorKind.HUMAN), "sha256:" + "c".repeat(64), action -> true);

    @Test
    void reconstructsOncePerReadAndRechecksPermissionAfterRevocation() throws Exception {
        Fixture f = new Fixture();
        assertThat(f.views.outputsDisclosable(rows(false), OWNER, SESSION)).isTrue();
        assertThat(f.sourceReads).hasValue(1);
        assertThat(f.permissionChecks).hasValue(1);
        f.allowed.set(false);
        assertThat(f.views.outputsDisclosable(rows(false), OWNER, SESSION)).isFalse();
        assertThat(f.sourceReads).hasValue(2);
        assertThat(f.permissionChecks).hasValue(2);
    }

    @Test
    void missingRetainedSourceStillDeniesWithoutCallingPermission() throws Exception {
        Fixture f = new Fixture();
        f.source = Optional.empty();
        assertThat(f.views.outputsDisclosable(rows(false), OWNER, SESSION)).isFalse();
        assertThat(f.sourceReads).hasValue(1);
        assertThat(f.permissionChecks).hasValue(0);
    }

    @Test
    void originalTurnAssociationIsVerifiedBeforeCallingPermission() throws Exception {
        Fixture f = new Fixture();
        f.source = Optional.of(f.grant(TurnRef.of(SESSION, "different-turn")));
        assertThatThrownBy(() -> f.views.outputsDisclosable(rows(false), OWNER, SESSION))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(f.sourceReads).hasValue(1);
        assertThat(f.permissionChecks).hasValue(0);
    }

    @Test
    void corruptPersistedFactFailsBeforeSourceOrPermissionIsUsed() throws Exception {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> f.views.outputsDisclosable(rows(true), OWNER, SESSION))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(f.sourceReads).hasValue(0);
        assertThat(f.permissionChecks).hasValue(0);
    }

    @Test
    void deniedFirstSourceDoesNotHideCorruptionInALaterSource() throws Exception {
        Fixture f = new Fixture();
        f.allowed.set(false);
        assertThatThrownBy(() -> f.views.outputsDisclosable(rows(true, 2), OWNER, SESSION))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(f.sourceReads).hasValue(1);
        assertThat(f.permissionChecks).hasValue(1);
    }

    @Test
    void projectionFailureReturnsNoPartialCollection() throws Exception {
        Fixture f = new Fixture();
        AtomicInteger projections = new AtomicInteger();
        assertThatThrownBy(() -> f.effects.projectAtCut(rows(true, 2), TURN, 7, (value, source) -> {
                    projections.incrementAndGet();
                    return true;
                }))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(projections).hasValue(1);
    }

    @Test
    void permissionExceptionIsPropagatedWithoutAFalseOrPartialResult() throws Exception {
        Fixture f = new Fixture();
        f.permissionFailure = new SessionAuthorityException(SessionAuthorityException.Reason.UNAUTHORIZED);
        assertThatThrownBy(() -> f.views.outputsDisclosable(rows(false), OWNER, SESSION))
                .isSameAs(f.permissionFailure);
        assertThat(f.sourceReads).hasValue(1);
        assertThat(f.permissionChecks).hasValue(1);
    }

    @Test
    void revisionOnlyReaderKeepsOriginalSourceVerification() throws Exception {
        Fixture f = new Fixture();
        assertThat(f.effects.atCut(rows(false), TURN, 7)).hasSize(1)
                .allSatisfy(value -> {
                    assertThat(value.operationId()).isEqualTo(OPERATION);
                    assertThat(value.revision()).isEqualTo(7);
                    assertThat(value.sourceRefs()).isEqualTo(SOURCES);
                });
        assertThat(f.sourceReads).hasValue(1);
        f.source = Optional.of(f.grant(TurnRef.of(SESSION, "different-turn")));
        assertThatThrownBy(() -> f.effects.atCut(rows(false), TURN, 7))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(f.sourceReads).hasValue(2);
    }

    private static final class Fixture {
        final AtomicInteger sourceReads = new AtomicInteger();
        final AtomicInteger permissionChecks = new AtomicInteger();
        final AtomicBoolean allowed = new AtomicBoolean(true);
        SessionAuthorityException permissionFailure;
        final EffectiveProfile profile = ProfileReaderV1.readEffective(resource("readonly-profile"), 1_048_576);
        final ReleaseManifest base = ReleaseManifest.read(resource("release"));
        final PgWriteToolBinding write = (PgWriteToolBinding) base.toolBindings().get("refund");
        final ReadToolBinding read = new ReadToolBinding(write.contract(), write.implementation(),
                write.prepareImplementation(), write.inputSchema(), write.outputSchema(), "orders", "payment",
                write.businessSemantics(), new ReadRecovery(1));
        final ReleaseManifest release = new ReleaseManifest(base.definition(), base.executionArtifacts(),
                base.modelBindings(), Map.of("lookup", read), base.policies(), base.codecs(), base.runtimeContract(),
                Map.of("orders", new ReadResourceContract(write.implementation(), write.businessSemantics(), "payment")),
                base.credentialSlots());
        Optional<ReadDisclosureBinding> source = Optional.of(grant(TURN));
        final EffectDisclosure disclosure = new EffectDisclosure() {
            public String viewRef(TrustedOwner viewer) { return "sha256:" + "d".repeat(64); }
            public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall original) {
                throw new AssertionError("READ cannot use the WRITE grant path");
            }
            public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
                assertThat(viewer).isSameAs(OWNER);
                assertThat(original).isSameAs(source.orElseThrow());
                permissionChecks.incrementAndGet();
                if (permissionFailure != null) throw permissionFailure;
                return allowed.get();
            }
        };
        final SessionContractSettings settings = new SessionContractSettings(profile, release.digest(),
                "source-test", 1, 1, 1, ref -> Optional.empty(), (actor, owner, action) -> false, disclosure);
        final PostgresSessionEffects effects = new PostgresSessionEffects("domain", settings,
                binding -> Optional.empty(), (connection, operation, refs) -> {
                    assertThat(operation).isEqualTo(OPERATION);
                    assertThat(refs).isEqualTo(SOURCES);
                    sourceReads.incrementAndGet();
                    return source;
                });
        final PostgresSessionObservations views = new PostgresSessionObservations("domain", settings, effects);

        Fixture() throws IOException {}

        ReadDisclosureBinding grant(TurnRef turn) {
            return new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, turn, release, "lookup",
                    "orders", write.businessSemantics().content().digest(), "payment", Optional.empty(),
                    Optional.empty(), Optional.empty());
        }
    }

    private static Connection rows(boolean corrupt) {
        return rows(corrupt, 1);
    }

    private static Connection rows(boolean corrupt, int effectRows) {
        Map<String, Object> fact = Map.of("operationId", OPERATION, "kind", "READ", "knowledge", "APPLIED",
                "dispatch", "ACKNOWLEDGED", "basis", "READ_RESULT", "sources", SOURCES,
                "observedAt", OBSERVED.toString(), "preparedRef", "");
        String digest = EvidenceDigests.sha256(PostgresSessionMaterials.canonical(fact));
        return proxy(Connection.class, (p, method, args) -> {
            if (!method.getName().equals("prepareStatement")) throw new AssertionError(method);
            String sql = (String) args[0];
            boolean genesis = sql.equals("SELECT * FROM cfa_durable_session_fact WHERE scope_id=? AND session_id=? AND position=1");
            boolean head = sql.startsWith("SELECT h.revision,t.turn_id FROM");
            if (!head && !genesis) assertThat(sql).contains("DISTINCT ON (e.operation_id)", "t.linked_revision<=?", "e.revision<=?");
            Map<Integer, Object> parameters = new HashMap<>();
            return proxy(PreparedStatement.class, (statement, operation, values) -> switch (operation.getName()) {
                case "setObject", "setString" -> { parameters.put((Integer) values[0], values[1]); yield null; }
                case "close" -> null;
                case "executeQuery" -> {
                    assertThat(parameters.get(1)).isEqualTo("domain");
                    assertThat(parameters.get(2)).isEqualTo(SESSION.sessionId());
                    if (head) assertThat(parameters.get(3)).isEqualTo(SESSION.scope());
                    else if (!genesis) {
                        assertThat(parameters.get(3)).isEqualTo(TURN.turnId());
                        assertThat(parameters.get(4)).isEqualTo(7L);
                        assertThat(parameters.get(5)).isEqualTo(7L);
                        assertThat(parameters.get(6)).isEqualTo(4097);
                    }
                    AtomicInteger cursor = new AtomicInteger();
                    yield proxy(ResultSet.class, (result, column, indexes) -> switch (column.getName()) {
                        case "next" -> cursor.getAndIncrement() < (genesis ? 0 : head ? 1 : effectRows);
                        case "close" -> null;
                        case "getLong" -> 7L;
                        case "getTimestamp" -> Timestamp.from(OBSERVED);
                        case "getArray" -> proxy(Array.class, (array, read, unused) -> {
                            if (!read.getName().equals("getArray")) throw new AssertionError(read);
                            return SOURCES.toArray(String[]::new);
                        });
                        case "getString" -> head ? TURN.turnId() : switch ((String) indexes[0]) {
                            case "operation_id" -> cursor.get() == 1 ? OPERATION : "op_" + "e".repeat(64);
                            case "effect_kind" -> "READ";
                            case "effect_knowledge" -> "APPLIED";
                            case "dispatch_knowledge" -> "ACKNOWLEDGED";
                            case "basis" -> "READ_RESULT";
                            case "fact_digest" -> corrupt && cursor.get() == effectRows ? "0".repeat(64) : digest;
                            case "prepared_ref", "relationship_prepared_ref" -> null;
                            default -> throw new AssertionError(indexes[0]);
                        };
                        default -> throw new AssertionError(column);
                    });
                }
                default -> throw new AssertionError(operation);
            });
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static byte[] resource(String name) throws IOException {
        try (var stream = PostgresSessionEffectsSourceReuseTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            if (stream == null) throw new IOException(name);
            return stream.readAllBytes();
        }
    }
}
