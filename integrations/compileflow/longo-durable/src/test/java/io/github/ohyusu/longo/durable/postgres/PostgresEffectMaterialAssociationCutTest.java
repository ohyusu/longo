package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.session.ReadCut;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Actual first-party effects-page -> material relationship over controlled already-adopted JDBC rows.
 * The caller owns the connection. This is not native admission, a public Application assembly or a
 * PostgreSQL qualification; no synchronizer, source proof, transaction owner or target is replaced.
 */
class PostgresEffectMaterialAssociationCutTest {
    @Test void laterTurnCanReadTheEvidenceRefItsEffectPageJustReturned() throws Exception {
        var f = new Fixture(true);
        String ref = f.publish();
        assertEquals(7L, f.materialRevision);
        assertEquals(8L, f.linkedRevision);
        assertEquals(ref, f.views.material(f.connection, f.owner, f.turn.sessionRef().scope(), ref).contentRef());
        assertTrue(f.disclosed.contains(f.turn));
        assertTrue(f.disclosed.contains(f.original.source().turnRef()));
    }

    @Test void originalTurnReadsTheSameVerifiedEvidence() throws Exception {
        var f = new Fixture(false);
        String ref = f.publish();
        MaterialView material = f.views.material(f.connection, f.owner, f.turn.sessionRef().scope(), ref);
        assertEquals(EffectEvidence.SCHEMA, material.schema());
        assertEquals(ref, "sha256:" + EvidenceDigests.sha256(material.bytes()));
    }

    @Test void currentDisclosureRevocationStillHidesTheRetainedEvidence() throws Exception {
        var f = new Fixture(false);
        String ref = f.publish();
        f.permitted = false;
        var failure = assertThrows(SessionAuthorityException.class,
                () -> f.views.material(f.connection, f.owner, f.turn.sessionRef().scope(), ref));
        assertEquals(SessionAuthorityException.Reason.NOT_FOUND, failure.reason());
    }

    private static final class Fixture {
        final String domain = "effect-material-cut";
        final String namespace = "effect-materials";
        final Instant now = Instant.parse("2026-10-26T00:00:00Z");
        final PreparedCall original = PreparedCall.read(resource("prepared"));
        final CommandTrust trust = CommandTrust.read(resource("trustA"));
        final PreparedCall proposal;
        final TurnRef turn;
        final long linkedRevision;
        final String operation = PostgresSessionEffects.writeId(original);
        final List<String> sources = List.of("sha256:" + "b".repeat(64));
        final MaterialProtection protection;
        final TrustedOwner owner = new TrustedOwner(new CommandIntentInput.IntentActor("users", "A",
                CommandIntentInput.ActorKind.HUMAN), "sha256:" + "c".repeat(64), action -> true);
        final Map<String, Map<String, Object>> contents = new HashMap<>();
        final Set<TurnRef> disclosed = new HashSet<>();
        final SessionContractSettings settings;
        final PostgresSessionObservations views;
        final Connection connection;
        boolean permitted = true;
        String publicRef;
        long materialRevision;

        Fixture(boolean laterTurn) {
            linkedRevision = laterTurn ? 8 : 7;
            var source = original.source();
            turn = laterTurn ? TurnRef.of(source.turnRef().sessionRef(), "later-turn") : source.turnRef();
            var later = new PreparedOperationSource(turn, CommandRef.of(turn.sessionRef().scope(), "later-submit"),
                    new OccurrenceRef(new RunRef(source.occurrenceRef().runRef().transactionDomainRef(),
                            "00000000-0000-0000-0000-000000000002"), "later-preparation"),
                    "sha256:" + "1".repeat(64), "sha256:" + "2".repeat(64), source.sessionBindingRef(), source.releaseRef(),
                    source.sourceToolCallId(), source.toolBindingId(), source.sourceInput(), source.resourceBindingId(),
                    source.approvalPolicyRef(), source.preparedAt(), source.expiresAt(), source.sourceVisibilityRevision());
            proposal = laterTurn ? new PreparedCall(later, original.finalParameters(), original.resource(),
                    original.operation(), original.sqlTemplateRef()) : original;
            assertEquals(operation, PostgresSessionEffects.writeId(proposal));
            var key = new MaterialEnvelope.KeyMaterial("keys", "1", new SecretKeySpec(new byte[32], "AES"));
            protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(namespace, trust.scopeContext()),
                    key, MaterialEnvelope.KeyRing.of(key));
            retain(original); retain(proposal);
            var profile = ProfileReaderV1.readEffective(resource("profile"), 1_048_576);
            EffectDisclosure disclosure = new EffectDisclosure() {
                public String viewRef(TrustedOwner viewer) { return "sha256:" + "d".repeat(64); }
                public boolean permits(TrustedOwner viewer, TurnRef exact, PreparedCall value) {
                    assertSame(owner, viewer);
                    viewer.require(TrustedOwner.Action.READ);
                    assertEquals(exact, value.source().turnRef());
                    assertEquals(original.operation(), value.operation());
                    disclosed.add(exact);
                    return permitted;
                }
            };
            settings = new SessionContractSettings(profile, source.releaseRef(), namespace, 1, 1, 1,
                    ref -> Optional.empty(), (actor, binding, action) -> false, InteractionAuthorization.DENY,
                    InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection), disclosure,
                    SessionBindingResolver.UNAVAILABLE);
            views = new PostgresSessionObservations(domain, settings,
                    new PostgresSessionEffects(domain, settings, binding -> Optional.empty()));
            connection = proxy(Connection.class, (instance, method, arguments) -> {
                if (!method.getName().equals("prepareStatement")) throw new AssertionError(method);
                return statement((String) arguments[0]);
            });
        }

        void retain(Material value) {
            contents.put(value.digest().substring(7), row("content", MaterialEnvelope.seal(value.bytes(), value.schema(),
                    protection.identity(), protection.writeKey()), "storage_format", PostgresMaterialStorage.ENVELOPE,
                    "plaintext_schema", value.schema()));
        }

        String publish() throws SQLException {
            var page = views.effects(connection, owner, turn,
                    new ReadCut(turn.sessionRef().scope(), linkedRevision, "view_" + "d".repeat(64), now),
                    Optional.empty());
            assertEquals(1, page.items().size());
            var item = (Map<?, ?>) page.items().get(0);
            String ref = (String) ((List<?>) item.get("evidenceRefs")).get(0);
            assertEquals(ref, publicRef);
            return ref;
        }

        PreparedStatement statement(String sql) {
            Map<Integer, Object> p = new HashMap<>();
            return proxy(PreparedStatement.class, (instance, method, args) -> switch (method.getName()) {
                case "setString", "setLong", "setInt", "setObject", "setBytes" -> {
                    p.put((Integer) args[0], args[1]); yield null;
                }
                case "close", "setQueryTimeout" -> null;
                case "executeQuery" -> query(sql, p);
                case "executeUpdate" -> update(sql, p);
                default -> throw new AssertionError(method);
            });
        }

        int update(String sql, Map<Integer, Object> p) {
            if (sql.startsWith("INSERT INTO cfa_material_storage_namespace")) return 0;
            if (sql.startsWith("INSERT INTO cfa_durable_content")) {
                contents.putIfAbsent((String) p.get(2), row("content", p.get(3), "storage_format", p.get(4),
                        "plaintext_schema", p.get(5)));
                return 1;
            }
            if (sql.startsWith("INSERT INTO cfa_durable_material_root")) return 1;
            if (sql.startsWith("INSERT INTO cfa_session_public_material")) {
                publicRef = "sha256:" + p.get(4); return 1;
            }
            if (sql.startsWith("INSERT INTO cfa_session_effect_material")) {
                assertEquals(turn.turnId(), p.get(5)); assertEquals(operation, p.get(6));
                materialRevision = (long) p.get(7); return 1;
            }
            throw new AssertionError("No source, relationship or command mutation: " + sql);
        }

        ResultSet query(String sql, Map<Integer, Object> p) {
            if (sql.startsWith("SELECT observation_key")) return result(row("observation_key", new byte[32]));
            if (sql.startsWith("SELECT t.run_id,a.projected_seq")) return result(row("run_id",
                    UUID.fromString(proposal.source().occurrenceRef().runRef().runId()), "projected_seq", 0L));
            if (sql.startsWith("SELECT DISTINCT ON (e.operation_id)")) {
                assertEquals(turn.turnId(), p.get(3));
                assertTrue(sql.contains("t.linked_revision<=?") && sql.contains("e.revision<=?"));
                long associationCut = (long) p.get(4), effectCut = (long) p.get(5);
                if (linkedRevision > associationCut || 7 > effectCut) return result(null);
                var fact = Map.of("operationId", operation, "kind", "WRITE", "knowledge", "APPLIED",
                        "dispatch", "ACKNOWLEDGED", "basis", "TARGET_RECEIPT", "sources", sources,
                        "observedAt", now.toString(), "preparedRef", original.digest());
                return result(row("operation_id", operation, "revision", 7L, "effect_kind", "WRITE",
                        "effect_knowledge", "APPLIED", "dispatch_knowledge", "ACKNOWLEDGED", "basis", "TARGET_RECEIPT",
                        "source_refs", sources.toArray(String[]::new), "observed_at", Timestamp.from(now),
                        "prepared_ref", original.digest().substring(7), "relationship_prepared_ref", proposal.digest().substring(7),
                        "fact_digest", EvidenceDigests.sha256(PostgresSessionMaterials.canonical(fact))));
            }
            if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) return result(contents.get(p.get(2)));
            if (sql.startsWith("SELECT storage_format,authority_id,tenant_id,application_id"))
                return result(row("storage_format", PostgresMaterialStorage.ENVELOPE, "authority_id", trust.scopeContext().authorityId(),
                        "tenant_id", trust.scopeContext().tenantId(), "application_id", trust.scopeContext().applicationId()));
            if (sql.startsWith("SELECT m.schema_id,m.tenant")) {
                assertEquals(owner.ownerBindingRef().substring(7), p.get(2));
                return result(publicRef != null && publicRef.equals("sha256:" + p.get(3))
                        ? row("schema_id", EffectEvidence.SCHEMA, "tenant", namespace) : null);
            }
            if (sql.contains("FROM cfa_session_effect_material")) {
                assertEquals(publicRef, "sha256:" + p.get(2));
                var mapping = row("session_id", turn.sessionRef().sessionId(), "turn_id", turn.turnId(),
                        "operation_id", operation, "revision", materialRevision);
                if (sql.contains("cfa_durable_session_turn_effect") && sql.contains("GREATEST("))
                    mapping.put("read_cut_revision", Math.max(materialRevision, linkedRevision));
                return result(mapping);
            }
            throw new AssertionError(sql);
        }
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) row.put((String) values[i], values[i + 1]);
        return row;
    }

    private static ResultSet result(Map<String, Object> row) {
        boolean[] first = {row != null};
        var keys = row == null ? List.<String>of() : List.copyOf(row.keySet());
        return proxy(ResultSet.class, (instance, method, args) -> {
            if (method.getName().equals("next")) { boolean value = first[0]; first[0] = false; return value; }
            if (method.getName().equals("close")) return null;
            if (method.getName().equals("wasNull")) return false;
            Object value = row.get(args[0] instanceof Integer index ? keys.get(index - 1) : args[0]);
            if (method.getName().equals("getArray"))
                return proxy(java.sql.Array.class, (array, op, ignored) -> {
                    if (op.getName().equals("getArray")) return value;
                    throw new AssertionError(op);
                });
            if (Set.of("getObject", "getString", "getBytes", "getTimestamp", "getLong", "getInt").contains(method.getName())) return value;
            throw new AssertionError(method);
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
    private static byte[] resource(String name) {
        try (var in = PostgresEffectMaterialAssociationCutTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(in).readAllBytes();
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }
}
