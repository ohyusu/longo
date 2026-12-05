package io.github.ohyusu.longo.durable.postgres;

import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.util.function.Supplier;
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

/** Real history/at-cut projection with controlled JDBC and verified-source port; not a PG qualification. */
class PostgresSessionReadEvidenceReuseTest {
    private static final SessionRef SESSION = SessionRef.of("reuse-scope", "reuse-session");
    private static final Instant NOW = Instant.parse("2026-10-26T00:00:00Z");
    private static final TrustedOwner OWNER = new TrustedOwner(
            new IntentActor("fixture-iam", "owner", ActorKind.HUMAN), "sha256:" + "c".repeat(64), action -> true);

    @Test
    void twentyTurnsShareFortyProofsButEveryHistoryReadChecksFortyPermissions() throws Exception {
        Fixture f = new Fixture();
        var view = f.views();
        assertThat(view.outputsDisclosable(f.connection, OWNER, SESSION)).isTrue();
        assertThat(f.sourceReads).hasValue(40);
        assertThat(f.permissionChecks).hasValue(40);
        assertThat(view.outputsDisclosable(f.connection, OWNER, SESSION)).isTrue();
        assertThat(f.sourceReads).hasValue(40);
        assertThat(f.permissionChecks).hasValue(80);
        assertThat(f.cachedHeadChecks.get()).isGreaterThanOrEqualTo(40);
        assertThat(f.views().outputsDisclosable(f.connection, OWNER, SESSION)).isTrue();
        assertThat(f.sourceReads).hasValue(80); // An independent API owner reloads every proof.
    }

    @Test
    void sameViewRevocationAndPermissionExceptionAreObservedAfterWarmProofs() throws Exception {
        Fixture f = new Fixture(); var view = f.views();
        assertThat(view.outputsDisclosable(f.connection, OWNER, SESSION)).isTrue();
        f.allowed.set(false);
        assertThat(view.outputsDisclosable(f.connection, OWNER, SESSION)).isFalse();
        assertThat(f.permissionChecks).hasValue(42);
        f.permissionFailure = new SessionAuthorityException(SessionAuthorityException.Reason.UNAUTHORIZED);
        assertThatThrownBy(() -> view.outputsDisclosable(f.connection, OWNER, SESSION))
                .isSameAs(f.permissionFailure);
        assertThat(f.sourceReads).hasValue(40);
    }

    @Test
    void headIdentityChangeIsRejectedEvenWhenProofIsWarm() throws Exception {
        Fixture f = new Fixture(); var view = f.views();
        assertThat(view.outputsDisclosable(f.connection, OWNER, SESSION)).isTrue();
        f.head.put("definition_digest", "changed");
        assertThatThrownBy(() -> view.outputsDisclosable(f.connection, OWNER, SESSION))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(f.permissionChecks).hasValue(40);
    }

    @Test
    void differentConnectionAndSessionCannotUseWarmProofs() throws Exception {
        Fixture f = new Fixture(); var effects = f.effects();
        assertThat(effects.atCut(f.connection, turn(0), 7)).hasSize(2);
        Fixture other = new Fixture();
        assertThatThrownBy(() -> effects.atCut(other.connection, turn(0), 7))
                .isInstanceOf(SessionAuthorityException.class);
        assertThatThrownBy(() -> effects.atCut(f.connection,
                TurnRef.of(SessionRef.of(SESSION.scope(), "other-session"), "t0"), 7))
                .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void newObservationRevisionReloadsAndMissingProofNeverBecomesGrant() throws Exception {
        Fixture f = new Fixture(); var effects = f.effects();
        assertThat(effects.atCut(f.connection, turn(0), 7)).hasSize(2);
        f.revision = 8;
        assertThat(effects.atCut(f.connection, turn(0), 8)).hasSize(2);
        assertThat(f.sourceReads).hasValue(4);
        Fixture missing = new Fixture(); missing.absent = true;
        var view = missing.views();
        assertThat(view.outputsDisclosable(missing.connection, OWNER, SESSION)).isFalse();
        assertThat(missing.permissionChecks).hasValue(0);
        missing.absent = false;
        assertThat(view.outputsDisclosable(missing.connection, OWNER, SESSION)).isTrue();
        assertThat(missing.sourceReads).hasValue(42);
    }

    @Test
    void laterCorruptFactStillThrowsAfterWarmCacheAndFirstPermissionDenial() throws Exception {
        Fixture f = new Fixture(); var view = f.views();
        assertThat(view.outputsDisclosable(f.connection, OWNER, SESSION)).isTrue();
        f.allowed.set(false); f.corruptOperation = 1;
        assertThatThrownBy(() -> view.outputsDisclosable(f.connection, OWNER, SESSION))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(f.permissionChecks).hasValue(41);
    }

    @Test
    void wrongTurnAndLaterSourceFailureDoNotReturnPartialProjection() throws Exception {
        Fixture f = new Fixture(); f.wrongTurn = true;
        assertThatThrownBy(() -> f.effects().atCut(f.connection, turn(0), 7))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(f.permissionChecks).hasValue(0);
        Fixture later = new Fixture(); var effects = later.effects();
        later.sourceFailureAt = 1;
        assertThatThrownBy(() -> effects.projectAtCut(later.connection, turn(0), 7,
                (value, binding) -> value.operationId())).isInstanceOf(SessionAuthorityException.class);
        assertThat(later.sourceReads).hasValue(2);
    }

    @Test
    void verifiedRawMaterialsAreFetchedOnceAndNeverExposeMutableCachedBytes() throws Exception {
        Fixture f = new Fixture();
        byte[] original = "{\"kind\":\"value\",\"value\":42}".getBytes(StandardCharsets.UTF_8);
        String bare = EvidenceDigests.sha256(original); f.rawContent.put(bare, original.clone());
        var source = new PostgresReadDisclosures.SourceSession(f.connection, turn(0), () -> { throw new AssertionError(); });
        byte[] first = source.material(f.connection, turn(0), f.settings, "sha256:" + bare, "cfa.runtime-evidence-block/1");
        first[0] ^= 1;
        assertThat(source.material(f.connection, turn(0), f.settings, "sha256:" + bare, "cfa.runtime-evidence-block/1"))
                .containsExactly(original);
        assertThat(f.materialFetches).hasValue(1);
        source.material(f.connection, turn(0), f.settings, "sha256:" + bare, "another-schema/1");
        assertThat(f.materialFetches).hasValue(2);
        f.rawContent.get(bare)[0] ^= 1;
        var next = new PostgresReadDisclosures.SourceSession(f.connection, turn(0), () -> { throw new AssertionError(); });
        assertThatThrownBy(() -> next.material(f.connection, turn(0), f.settings, "sha256:" + bare, "cfa.runtime-evidence-block/1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(f.materialFetches).hasValue(3);
        assertThatThrownBy(() -> source.material(new Fixture().connection, turn(0), f.settings, "sha256:" + bare,
                "cfa.runtime-evidence-block/1")).isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void actualPublicationLoaderParsesOnceAndNextReadReloadsOriginalBytes() throws Exception {
        Fixture f = new Fixture(); String ref = f.release.digest(); f.rawContent.put(ref.substring(7), f.release.bytes());
        var baseReader = new PostgresReadDisclosures("domain", f.settings, binding -> Optional.empty());
        var closure = baseReader.sessionClosure(f.connection, SESSION);
        var child = new PostgresReadDisclosures.SourceSession(f.connection, turn(0), closure);
        child.observe(f.connection, turn(0), f.head);
        var reader = new PostgresReadDisclosures("domain", f.settings, binding -> Optional.empty(), closure);
        var loader = PostgresReadDisclosures.class.getDeclaredMethod("publication", Connection.class, TurnRef.class, String.class);
        loader.setAccessible(true);
        ReleaseManifest first = (ReleaseManifest) loader.invoke(reader, f.connection, turn(0), ref);
        assertThat(first).isEqualTo(f.release).isNotSameAs(f.release);
        assertThat(loader.invoke(reader, f.connection, turn(0), ref)).isSameAs(first);
        assertThat(f.materialFetches).hasValue(1);
        var nextClosure = baseReader.sessionClosure(f.connection, SESSION);
        new PostgresReadDisclosures.SourceSession(f.connection, turn(0), nextClosure).observe(f.connection, turn(0), f.head);
        var next = new PostgresReadDisclosures("domain", f.settings, binding -> Optional.empty(), nextClosure);
        assertThat(loader.invoke(next, f.connection, turn(0), ref)).isEqualTo(first).isNotSameAs(first);
        assertThat(f.materialFetches).hasValue(2);
    }

    @Test
    void independentlyDecodedPublicationUsesEqualityWithoutEncodingAndCurrentReadStillRuns() throws Exception {
        Fixture f = new Fixture(); var parsed = ReleaseManifest.read(f.release.bytes(), f.release.digest());
        assertThat(parsed).isNotSameAs(f.release).isEqualTo(f.release);
        var grant = new EffectDisclosure.OwnerReadGrant(f.release, "lookup", "orders",
                f.write.businessSemantics().content().digest(), "payment");
        var same = EffectDisclosure.OwnerReadGrant.class.getDeclaredMethod("samePublication", ReleaseManifest.class,
                String.class, Supplier.class); same.setAccessible(true);
        AtomicInteger encodes = new AtomicInteger();
        Supplier<String> fallback = () -> { encodes.incrementAndGet(); return parsed.digest(); };
        assertThat(same.invoke(grant, parsed, f.release.digest(), fallback)).isEqualTo(true);
        assertThat(same.invoke(grant, f.release, f.release.digest(), fallback)).isEqualTo(true);
        assertThat(encodes).hasValue(0);
        assertThat(same.invoke(grant, f.base, f.release.digest(), (Supplier<String>) () -> {
            encodes.incrementAndGet(); return f.base.digest(); })).isEqualTo(false);
        assertThat(encodes).hasValue(1);
        AtomicInteger readChecks = new AtomicInteger(); AtomicBoolean allowed = new AtomicBoolean(true);
        TrustedOwner current = new TrustedOwner(OWNER.actor(), OWNER.ownerBindingRef(), action -> {
            readChecks.incrementAndGet(); return allowed.get();
        });
        EffectDisclosure policy = EffectDisclosure.ownerAuthorizedReads(Set.of(grant));
        ReadDisclosureBinding binding = new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, turn(0), parsed,
                "lookup", "orders", f.write.businessSemantics().content().digest(), "payment", Optional.empty(), Optional.empty(), Optional.empty());
        assertThat(policy.permitsRead(current, binding)).isTrue();
        allowed.set(false); assertThat(policy.permitsRead(current, binding)).isFalse();
        assertThat(readChecks).hasValue(2);
    }

    @Test
    void changedToolResourceOrCredentialPublicationNeverMatchesTheOriginalGrant() throws Exception {
        Fixture f = new Fixture();
        var policy = EffectDisclosure.ownerAuthorizedReads(Set.of(new EffectDisclosure.OwnerReadGrant(f.release,
                "lookup", "orders", f.write.businessSemantics().content().digest(), "payment")));
        for (String[] names : List.of(new String[] {"other-tool", "orders", "payment"},
                new String[] {"lookup", "other-resource", "payment"}, new String[] {"lookup", "orders", "other-credential"})) {
            var read = new ReadToolBinding(f.write.contract(), f.write.implementation(), f.write.prepareImplementation(),
                    f.write.inputSchema(), f.write.outputSchema(), names[1], names[2], f.write.businessSemantics(), new ReadRecovery(1));
            var changed = new ReleaseManifest(f.release.definition(), f.release.executionArtifacts(), f.release.modelBindings(),
                    Map.of(names[0], read), f.release.policies(), f.release.codecs(), f.release.runtimeContract(),
                    Map.of(names[1], new ReadResourceContract(f.write.implementation(), f.write.businessSemantics(), names[2])),
                    Map.of(names[2], f.release.credentialSlots().get("payment")));
            var parsed = ReleaseManifest.read(changed.bytes(), changed.digest());
            var binding = new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, turn(0), parsed, names[0],
                    names[1], f.write.businessSemantics().content().digest(), names[2], Optional.empty(), Optional.empty(), Optional.empty());
            assertThat(policy.permitsRead(OWNER, binding)).isFalse();
        }
    }

    private static TurnRef turn(int value) { return TurnRef.of(SESSION, "t" + value); }
    private static String operation(int value) { return "op_" + String.format("%064x", value + 1); }
    private static List<String> refs(int value) { return List.of("sha256:" + String.format("%064x", value + 100)); }

    private static final class Fixture {
        final AtomicInteger sourceReads = new AtomicInteger(), permissionChecks = new AtomicInteger(), cachedHeadChecks = new AtomicInteger();
        final AtomicBoolean allowed = new AtomicBoolean(true);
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
        final Map<String, Object> head = new LinkedHashMap<>();
        final Map<String, byte[]> rawContent = new HashMap<>();
        final AtomicInteger materialFetches = new AtomicInteger();
        final EffectDisclosure disclosure = new EffectDisclosure() {
            public String viewRef(TrustedOwner viewer) { return "sha256:" + "d".repeat(64); }
            public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall original) {
                throw new AssertionError("READ cannot use WRITE permission");
            }
            public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
                assertThat(viewer).isSameAs(OWNER);
                assertThat(original.release()).isSameAs(release);
                permissionChecks.incrementAndGet();
                if (permissionFailure != null) throw permissionFailure;
                return allowed.get();
            }
        };
        final SessionContractSettings settings = new SessionContractSettings(profile, release.digest(),
                "reuse-test", 1, 1, 1, ref -> Optional.empty(), (actor, owner, action) -> false, disclosure);
        final Connection connection = connection();
        SessionAuthorityException permissionFailure;
        int revision = 7, corruptOperation = -1, sourceFailureAt = -1;
        boolean absent, wrongTurn;

        Fixture() throws IOException {
            for (String field : PostgresReadDisclosures.SourceSession.IDENTITY_FIELDS) head.put(field, field);
            head.put("scope_id", "domain"); head.put("session_id", SESSION.sessionId());
            head.put("command_scope_ref", SESSION.scope()); head.put("release_ref", release.digest().substring(7));
            head.put("created_at", Timestamp.from(NOW));
        }
        PostgresSessionEffects effects() {
            return new PostgresSessionEffects("domain", settings, binding -> Optional.empty(), (c, operation, refs) -> {
                sourceReads.incrementAndGet();
                int index = Integer.parseInt(operation.substring(3), 16) - 1;
                assertThat(refs).isEqualTo(refs(index));
                if (index == sourceFailureAt) throw new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
                if (absent) return Optional.empty();
                return Optional.of(new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER,
                        wrongTurn ? turn(99) : turn(index / 2), release, "lookup", "orders",
                        write.businessSemantics().content().digest(), "payment", Optional.empty(), Optional.empty(), Optional.empty()));
            }).forRead(connection, SESSION);
        }
        PostgresSessionObservations views() { return new PostgresSessionObservations("domain", settings, effects()); }

        Connection connection() {
            return proxy(Connection.class, (p, method, args) -> {
                if (!method.getName().equals("prepareStatement")) throw new AssertionError(method);
                String sql = (String) args[0]; Map<Integer, Object> parameters = new HashMap<>();
                return proxy(PreparedStatement.class, (q, action, values) -> switch (action.getName()) {
                    case "setObject", "setString" -> { parameters.put((Integer) values[0], values[1]); yield null; }
                    case "close", "setQueryTimeout" -> null;
                    case "executeQuery" -> {
                        if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                            materialFetches.incrementAndGet();
                            byte[] bytes = rawContent.get((String) parameters.get(2));
                            if (bytes == null) yield result(List.of());
                            var row = new LinkedHashMap<String,Object>(); row.put("content", bytes);
                            row.put("storage_format", "PLAINTEXT"); row.put("plaintext_schema", null);
                            yield result(List.of(row));
                        }
                        if (sql.startsWith("SELECT schema_id FROM cfa_durable_material_root")) {
                            assertThat(parameters.get(1)).isEqualTo(SESSION.scope());
                            assertThat(parameters.get(2)).isEqualTo("TURN");
                            assertThat(parameters.get(3)).isEqualTo(turn(0).turnId());
                            assertThat(parameters.get(4)).isEqualTo(settings.storageNamespaceRef());
                            assertThat(parameters.get(5)).isEqualTo(release.digest().substring(7));
                            yield result(List.of(new LinkedHashMap<>(Map.of("schema_id", release.schema()))));
                        }
                        if (sql.startsWith("SELECT h.*,d.transaction_domain_ref")) {
                            cachedHeadChecks.incrementAndGet(); yield result(List.of(new LinkedHashMap<>(head)));
                        }
                        if (sql.startsWith("SELECT h.revision,t.turn_id")) {
                            List<Map<String, Object>> turns = new ArrayList<>();
                            for (int i = 0; i < 20; i++) turns.add(new LinkedHashMap<>(Map.of("revision", (long) revision, "turn_id", "t" + i)));
                            // Preserve SQL column order used by outputsDisclosable.
                            turns.replaceAll(row -> { var ordered = new LinkedHashMap<String,Object>(); ordered.put("revision", row.get("revision")); ordered.put("turn_id", row.get("turn_id")); return ordered; });
                            yield result(turns);
                        }
                        // The history fixture is scoped to effect disclosure.  It has no
                        // persisted fork genesis row; the production reader treats that
                        // as an empty optional history and continues with the effect view.
                        if (sql.startsWith("SELECT * FROM cfa_durable_session_fact")
                                && sql.contains("position=1")) {
                            yield result(List.of());
                        }
                        assertThat(sql).contains("DISTINCT ON (e.operation_id)", "e.revision<=?");
                        int number = Integer.parseInt(((String) parameters.get(3)).substring(1));
                        yield result(List.of(fact(number * 2), fact(number * 2 + 1)));
                    }
                    default -> throw new AssertionError(action);
                });
            });
        }
        Map<String, Object> fact(int index) {
            Map<String, Object> source = Map.of("operationId", operation(index), "kind", "READ", "knowledge", "APPLIED",
                    "dispatch", "ACKNOWLEDGED", "basis", "READ_RESULT", "sources", refs(index), "observedAt", NOW.toString(), "preparedRef", "");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("operation_id", operation(index)); row.put("revision", (long) revision); row.put("effect_kind", "READ");
            row.put("effect_knowledge", "APPLIED"); row.put("dispatch_knowledge", "ACKNOWLEDGED"); row.put("basis", "READ_RESULT");
            row.put("source_refs", refs(index).toArray(String[]::new)); row.put("observed_at", Timestamp.from(NOW));
            row.put("prepared_ref", null); row.put("relationship_prepared_ref", null);
            row.put("fact_digest", index == corruptOperation ? "0".repeat(64) : EvidenceDigests.sha256(PostgresSessionMaterials.canonical(source)));
            return row;
        }
    }

    private static ResultSet result(List<Map<String, Object>> rows) {
        AtomicInteger cursor = new AtomicInteger(-1);
        return proxy(ResultSet.class, (p, method, args) -> {
            if (method.getName().equals("next")) return cursor.incrementAndGet() < rows.size();
            if (method.getName().equals("close")) return null;
            Map<String,Object> row = rows.get(cursor.get()); var labels = new ArrayList<>(row.keySet());
            if (method.getName().equals("getMetaData")) return proxy(ResultSetMetaData.class, (m, call, values) -> switch (call.getName()) {
                case "getColumnCount" -> labels.size(); case "getColumnLabel" -> labels.get((Integer) values[0]-1);
                default -> throw new AssertionError(call);
            });
            Object value = row.get(args[0] instanceof Integer i ? labels.get(i-1) : args[0]);
            return switch (method.getName()) {
                case "getObject", "getString", "getTimestamp", "getBytes" -> value;
                case "getLong" -> ((Number) value).longValue();
                case "getArray" -> proxy(Array.class, (a, read, unused) -> {
                    if (!read.getName().equals("getArray")) throw new AssertionError(read); return value;
                });
                default -> throw new AssertionError(method);
            };
        });
    }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
    private static byte[] resource(String name) throws IOException {
        try (var stream = PostgresSessionReadEvidenceReuseTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            if (stream == null) throw new IOException(name); return stream.readAllBytes();
        }
    }
}
