package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Narrow original-material and disclosure checks; JDBC row fixtures do not establish PG qualification. */
class PostgresMemoryMaterialsTest {
    private static final MemoryScopeRef SCOPE = new MemoryScopeRef("memory-scope");
    private static final SessionRef SESSION = SessionRef.of("session-scope", "member-session");
    private static final String REF = "sha256:" + "a".repeat(64);
    private static final Instant AT = Instant.parse("2026-10-28T10:00:00Z");
    private static final IntentActor ACTOR = new IntentActor("issuer", "subject", ActorKind.SERVICE);

    @Test void evidenceAccountingChargesEachCommandRootOnce() {
        var sources = List.of("first", "second").stream().map(command ->
                new PostgresMemorySource(new MemorySourceRef.SubmissionSource(SESSION,
                        CommandRef.of(SESSION.scope(), command)), REF, "cfa.command-intent/1",
                        MemorySourceBinding.Origin.USER_INPUT, List.of(), List.of(),
                        List.of(new PostgresMemorySource.Material(REF, "cfa.command-intent/1")))).toList();
        var single = List.of(sources.get(0));
        assertEquals(List.of(PostgresMemorySource.encode(single).digest()),
                PostgresSessionMemory.sourceEvidence(single).stream().map(CanonicalMaterial::digest).toList());
        assertEquals(List.of(PostgresMemorySource.encode(sources).digest(), PostgresMemorySource.encode(single).digest(),
                        PostgresMemorySource.encode(List.of(sources.get(1))).digest()),
                PostgresSessionMemory.sourceEvidence(sources).stream().map(CanonicalMaterial::digest).toList());
    }

    @Test void historicalClaimReadsExactOldVersionAfterCorrectionAndSourceRevocation() {
        var state = new PostgresMemoryState(SCOPE);
        var original = claim(SCOPE, 1, "original");
        var corrected = claim(SCOPE, 2, "corrected");
        state.claims.put(original.version(), new PostgresMemoryState.Claim(original, 1, null));
        state.claims.put(corrected.version(), new PostgresMemoryState.Claim(corrected, 2, null));
        state.latest.put(original.version().claim(), corrected.version());
        var binding = original.sources().get(0);
        var source = new PostgresMemorySource(binding.source(), binding.materialRef(), "cfa.command-intent/1",
                binding.origin(), List.of(), List.of(), List.of(new PostgresMemorySource.Material(REF, "cfa.command-intent/1")));
        state.sources.put(binding.source(), new PostgresMemoryState.Source(binding, 2, 3,
                CommandRef.of(SESSION.scope(), "revoke"), source));
        assertThrows(PostgresSessionMemory.Refused.class, () -> state.requireCurrent(List.of(original.version()), AT));
        assertThrows(PostgresSessionMemory.Refused.class, () -> state.requireCurrent(List.of(corrected.version()), AT));
        var actual = PostgresMemoryMaterials.claim(state, original.version().materialRef());
        assertEquals(original.version().materialRef(), actual.digest());
        assertArrayEquals(material(original).bytes(), actual.bytes());
        assertFalse(new String(actual.bytes(), java.nio.charset.StandardCharsets.UTF_8).contains("corrected"));
    }

    @Test void retainedSourceAndUnrelatedScopeDoNotBecomePublicClaimMaterials() {
        var state = new PostgresMemoryState(SCOPE);
        var original = claim(SCOPE, 1, "original");
        state.claims.put(original.version(), new PostgresMemoryState.Claim(original, 1, null));
        rejected(Reason.INTEGRITY_FAILURE, () -> PostgresMemoryMaterials.claim(state, REF));
        var other = claim(new MemoryScopeRef("another-owner-memory"), 1, "private");
        state.claims.put(other.version(), new PostgresMemoryState.Claim(other, 2, null));
        rejected(Reason.INTEGRITY_FAILURE, () -> PostgresMemoryMaterials.claim(state, other.version().materialRef()));
    }

    @Test void ordinaryMaterialMissDoesNotLockMemoryOrChangeItsAuthorization() throws Exception {
        var queries = new Queries((sql, parameters) -> {
            assertTrue(sql.startsWith("SELECT m.memory_scope_ref"));
            assertEquals(Map.of(1, SESSION.scope(), 2, SESSION.sessionId(), 3, REF.substring(7)), parameters);
            return List.of();
        });
        MemoryAuthorization noMemoryRead = (actor, owner, access) -> { fail("ordinary material must retain its existing authorization path"); return false; };
        assertTrue(PostgresMemoryMaterials.material(queries.connection(), null, null, noMemoryRead,
                owner(true), SESSION, REF).isEmpty());
        assertEquals(1, queries.count.get());
    }

    @Test void liveReadDenialsStopBeforeAnyProtectedMaterialOrMemoryLock() throws Exception {
        var queries = new Queries((sql, parameters) -> List.of(Map.of("memory_scope_ref", SCOPE.value())));
        rejected(Reason.UNAUTHORIZED, () -> PostgresMemoryMaterials.material(queries.connection(), null, null,
                MemoryAuthorization.DENY, owner(false), SESSION, REF));
        assertEquals(0, queries.count.get());
        rejected(Reason.UNAUTHORIZED, () -> PostgresMemoryMaterials.material(queries.connection(), null, null,
                MemoryAuthorization.DENY, owner(true), SESSION, REF));
        assertEquals(1, queries.count.get(), "Memory READ denial must precede membership replay or content reads");
    }

    @Test void memberScopeRequiresOriginalActorDigestAndFullBytes() throws Exception {
        for (boolean sameDigest : List.of(false, true)) {
            var actor = InternalMaterialCodec.encode(Map.of("issuerId", ACTOR.issuerId(), "subjectId", ACTOR.subjectId(), "kind", ACTOR.kind().name()), 16384);
            var queries = new Queries((sql, parameters) -> {
                if (sql.startsWith("SELECT m.memory_scope_ref")) return List.of(Map.of("memory_scope_ref", SCOPE.value()));
                if (sql.startsWith("SELECT * FROM cfa_durable_session_head")) return List.of(Map.of("owner_binding_ref", REF.substring(7)));
                if (sql.startsWith("SELECT m.* FROM cfa_durable_memory_session")) return List.of(Map.of(
                        "memory_scope_ref", SCOPE.value(), "owner_binding_ref", REF.substring(7),
                        "actor_ref", sameDigest ? actor.digest().substring(7) : "b".repeat(64),
                        "actor_bytes", sameDigest ? new byte[] {1} : actor.bytes()));
                throw new AssertionError("No protected content or Memory lock is allowed after a membership mismatch: " + sql);
            });
            var settings = settings();
            rejected(Reason.NOT_FOUND, () -> PostgresMemoryMaterials.material(queries.connection(), settings,
                    new PostgresSessionMemory("execution", settings), (actorValue, owner, access) -> true,
                    owner(true), SESSION, REF));
            assertEquals(3, queries.count.get());
        }
    }

    @Test void ambiguousProjectionIsIntegrityFailureAndSqlFailureIsNotKnownRefusal() {
        var ambiguous = new Queries((sql, parameters) -> List.of(Map.of("memory_scope_ref", SCOPE.value()), Map.of("memory_scope_ref", SCOPE.value())));
        rejected(Reason.INTEGRITY_FAILURE, () -> PostgresMemoryMaterials.material(ambiguous.connection(), null, null,
                MemoryAuthorization.DENY, owner(true), SESSION, REF));
        var failure = new SQLException("original database read failure", "08006");
        var broken = new Queries((sql, parameters) -> { throw failure; });
        assertSame(failure, assertThrows(SQLException.class, () -> PostgresMemoryMaterials.material(broken.connection(),
                null, null, MemoryAuthorization.DENY, owner(true), SESSION, REF)));
    }

    private static TrustedOwner owner(boolean read) { return new TrustedOwner(ACTOR, REF, action -> read && action == TrustedOwner.Action.READ); }
    private static MemoryClaim claim(MemoryScopeRef scope, long revision, String text) {
        var ref = new MemoryClaimRef(scope, CommandRef.of(SESSION.scope(), "claim"));
        var command = CommandRef.of(SESSION.scope(), revision == 1 ? "claim" : "contribute-" + revision);
        var source = new MemorySourceBinding(new MemorySourceRef.SubmissionSource(SESSION, CommandRef.of(SESSION.scope(), "input")),
                REF, 1, MemorySourceBinding.Origin.USER_INPUT, List.of());
        var bytes = MemoryCodec.claimMaterial(ref, revision, MemoryWriteRequest.Kind.FACT_ASSERTION, text,
                Optional.empty(), Optional.empty(), AT, command, List.of(source));
        return new MemoryClaim(new MemoryClaimVersion(ref, revision, bytes.digest()), MemoryWriteRequest.Kind.FACT_ASSERTION,
                text, Optional.empty(), Optional.empty(), AT, command, List.of(source));
    }
    private static CanonicalMaterial material(MemoryClaim value) {
        return MemoryCodec.claimMaterial(value.version().claim(), value.version().revision(), value.kind(), value.text(),
                value.validFrom(), value.validUntil(), value.recordedAt(), value.contribution(), value.sources());
    }
    private static SessionContractSettings settings() throws Exception {
        try (var input = PostgresMemoryMaterialsTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            assertNotNull(input);
            var profile = EffectiveProfile.withManagedMemory(ProfileReaderV1.readEffective(input.readAllBytes(), 65536));
            return new SessionContractSettings(profile, REF, "memory-materials", 1, 4, 4, release -> Optional.empty(), (actor, owner, action) -> false);
        }
    }
    @FunctionalInterface private interface Work { void run() throws Exception; }
    private static void rejected(Reason reason, Work work) { assertEquals(reason, assertThrows(SessionAuthorityException.class, work::run).reason()); }
    @FunctionalInterface private interface Query { List<Map<String, Object>> rows(String sql, Map<Integer, Object> parameters) throws SQLException; }
    private static final class Queries {
        final Query query;
        final AtomicInteger count = new AtomicInteger();
        Queries(Query query) { this.query = query; }
        Connection connection() {
            return proxy(Connection.class, (object, call, args) -> {
                if (call.getName().equals("getAutoCommit")) return false;
                if (call.getName().equals("prepareStatement")) {
                    String sql = (String) args[0];
                    var parameters = new HashMap<Integer, Object>();
                    return proxy(PreparedStatement.class, (statement, method, values) -> {
                        if (method.getName().startsWith("set")) { parameters.put((Integer) values[0], values[1]); return null; }
                        if (method.getName().equals("close")) return null;
                        if (method.getName().equals("executeQuery")) { count.incrementAndGet(); return result(query.rows(sql, Map.copyOf(parameters))); }
                        throw new AssertionError(method.getName());
                    });
                }
                throw new AssertionError(call.getName());
            });
        }
    }
    private static ResultSet result(List<Map<String, Object>> rows) {
        var cursor = new AtomicInteger(-1);
        var columns = rows.isEmpty() ? List.<String>of() : new ArrayList<>(rows.get(0).keySet());
        return proxy(ResultSet.class, (object, call, args) -> {
            if (call.getName().equals("next")) return cursor.incrementAndGet() < rows.size();
            if (call.getName().equals("close")) return null;
            if (call.getName().equals("getObject")) return rows.get(cursor.get()).get(columns.get((Integer) args[0] - 1));
            if (call.getName().equals("getMetaData")) return proxy(ResultSetMetaData.class, (metadata, method, keys) -> {
                if (method.getName().equals("getColumnCount")) return columns.size();
                if (method.getName().equals("getColumnLabel")) return columns.get((Integer) keys[0] - 1);
                throw new AssertionError(method.getName());
            });
            throw new AssertionError(call.getName());
        });
    }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) { return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler)); }
}
