package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.EffectObservation.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Real codec and projection over controlled protected JDBC rows; not PostgreSQL or Provider qualification. */
class PostgresBusinessEffectReceiptTest {
    private static final String SOURCE = "c".repeat(64);

    @Test void explicitTargetKnowledgeSurvivesValidOutputAdmissionIncludingRejection() throws Exception {
        var f = new Fixture();
        for (var knowledge : BusinessReceipt.Knowledge.values()) {
            var receipt = f.receipt(knowledge, ToolResult.successJson("{\"targetResult\":\"fixed\"}"));
            f.retain(receipt);
            ToolResult original = BusinessReceiptResults.referenced(receipt);
            for (ToolResult observed : List.of(original, ToolResult.accepted(original),
                    ToolResult.rejected(original, "schema.rejected", "Output does not satisfy the declared schema"))) {
                var candidate = f.project(observed);
                assertEquals(EffectKnowledge.valueOf(knowledge.name()), candidate.knowledge());
                assertEquals(DispatchKnowledge.ACKNOWLEDGED, candidate.dispatch());
                assertEquals(EffectEvidence.Basis.TARGET_RECEIPT, candidate.basis());
                assertTrue(candidate.sources().contains(receipt.digest()));
                assertEquals(candidate.knowledge(), candidate.observation(3).evidence("scope").effectKnowledge());
                assertEquals(receipt.digest(), observed.metadata().get(BusinessReceipt.REFERENCE_METADATA_KEY));
            }
        }
        var failedHandler = f.receipt(BusinessReceipt.Knowledge.APPLIED, ToolResult.terminalFailure("after_commit", "Handler failed after its committed business outcome"));
        f.retain(failedHandler);
        assertEquals(EffectKnowledge.APPLIED, f.project(BusinessReceiptResults.referenced(failedHandler)).knowledge());
    }

    @Test void targetReceiptReservesReferenceCapacityBeforeCommit() throws Exception {
        var f = new Fixture(); var metadata = new LinkedHashMap<String, String>();
        for (int i = 0; i < 127; i++) metadata.put("fact" + i, "v");
        var bounded = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, "done", "", metadata);
        var receipt = f.receipt(BusinessReceipt.Knowledge.APPLIED, bounded);
        assertEquals(128, BusinessReceiptResults.referenced(receipt).metadata().size());
        metadata.put("one-more", "v");
        var full = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, "done", "", metadata);
        assertEquals(128, full.metadata().size());
        assertThrows(IllegalArgumentException.class, () -> f.receipt(BusinessReceipt.Knowledge.APPLIED, full));
    }

    @Test void missingReceiptReferenceDoesNotUpgradeHandlerSuccessAndForgedReferenceFails() throws Exception {
        var f = new Fixture();
        assertEquals(EffectKnowledge.UNKNOWN, f.project(ToolResult.successJson("{\"status\":\"PUBLISHED\",\"effectKnowledge\":\"APPLIED\"}")).knowledge());
        var forged = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, "done", "",
                Map.of(BusinessReceipt.REFERENCE_METADATA_KEY, "sha256:" + "f".repeat(64)));
        assertThrows(RuntimeException.class, () -> f.project(forged));
        assertThrows(IllegalArgumentException.class, () -> BusinessReceiptResults.requireUnreferenced(forged));
    }

    @Test void fullTargetIntentAndStoredDigestMustMatchBeforeProjection() throws Exception {
        var f = new Fixture(); var p = f.prepared;
        var changed = new TargetResource("other-authority", p.resource().tenantId(), p.resource().applicationId(),
                p.resource().accountId(), p.resource().namespace(), p.resource().kind(), p.resource().resourceId());
        var wrongTarget = new BusinessReceipt(changed, p.operation(), BusinessReceipt.Knowledge.APPLIED, ToolResult.success("done"));
        f.retain(wrongTarget);
        assertThrows(IllegalArgumentException.class, () -> f.project(BusinessReceiptResults.referenced(wrongTarget)));
        var op = p.operation();
        var wrongIntent = new BusinessReceipt(p.resource(), new BusinessOperation(op.scope(), op.resourceKey(), op.businessKey(), "f".repeat(64)),
                BusinessReceipt.Knowledge.APPLIED, ToolResult.success("done"));
        f.retain(wrongIntent);
        assertThrows(IllegalArgumentException.class, () -> f.project(BusinessReceiptResults.referenced(wrongIntent)));
        var receipt = f.receipt(BusinessReceipt.Knowledge.APPLIED, ToolResult.success("done")); f.retain(receipt);
        f.bytes.put(receipt.digest(), wrongIntent.bytes());
        assertThrows(RuntimeException.class, () -> f.project(BusinessReceiptResults.referenced(receipt)));
    }

    @Test void onlyTheExactAdmissionTransformMayChangeOriginalResult() throws Exception {
        var f = new Fixture();
        var receipt = f.receipt(BusinessReceipt.Knowledge.APPLIED, ToolResult.successJson("{\"value\":\"original\"}"));
        f.retain(receipt);
        var attached = BusinessReceiptResults.referenced(receipt);
        var changed = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, "changed", "", attached.metadata());
        assertThrows(IllegalArgumentException.class, () -> f.project(changed));
        assertThrows(IllegalArgumentException.class, () -> f.project(ToolResult.accepted(changed)));
        var metadata = new LinkedHashMap<>(attached.metadata()); metadata.put("invented", "true");
        var added = ToolResult.restore(attached.outcome(), attached.admission(), attached.disposition(), attached.payload(), attached.errorCode(), attached.admissionCode(), metadata);
        assertThrows(IllegalArgumentException.class, () -> f.project(added));
        var rejected = ToolResult.rejected(attached, "schema.rejected", "Exact existing runtime rejection");
        assertDoesNotThrow(() -> f.project(rejected));
        var failed = f.receipt(BusinessReceipt.Knowledge.NOT_APPLIED, ToolResult.terminalFailure("rejected", "No mutation"));
        assertThrows(IllegalArgumentException.class, () -> BusinessReceiptResults.verifyObservation(failed, ToolResult.accepted(attached)));
    }

    @Test void appliedAndNotAppliedConflictInBothOrdersBeforeEvidenceRanking() throws Exception {
        var f = new Fixture();
        var applied = f.projectRetained(f.receipt(BusinessReceipt.Knowledge.APPLIED, ToolResult.success("same")));
        var rejected = f.projectRetained(f.receipt(BusinessReceipt.Knowledge.NOT_APPLIED, ToolResult.success("same")));
        assertThrows(RuntimeException.class, () -> f.effects.requireCompatibleClaims(null, applied.observation(1), rejected.observation(2)));
        assertThrows(RuntimeException.class, () -> f.effects.requireCompatibleClaims(null, rejected.observation(1), applied.observation(2)));
    }

    @Test void aPermanentReceiptCannotBeReplacedEvenWhenKnowledgeMatchesOrWasUnknown() throws Exception {
        var f = new Fixture();
        var one = f.projectRetained(f.receipt(BusinessReceipt.Knowledge.APPLIED, ToolResult.success("one")));
        var two = f.projectRetained(f.receipt(BusinessReceipt.Knowledge.APPLIED, ToolResult.success("two")));
        var unknown = f.projectRetained(f.receipt(BusinessReceipt.Knowledge.UNKNOWN, ToolResult.success("one")));
        assertDoesNotThrow(() -> f.effects.requireCompatibleClaims(f.connection(), one.observation(1), one.observation(2)));
        assertThrows(RuntimeException.class, () -> f.effects.requireCompatibleClaims(f.connection(), one.observation(1), two.observation(2)));
        assertThrows(RuntimeException.class, () -> f.effects.requireCompatibleClaims(f.connection(), unknown.observation(1), one.observation(2)));
        assertThrows(RuntimeException.class, () -> f.effects.requireCompatibleClaims(f.connection(), one.observation(1), unknown.observation(2)));
        var missing = f.project(ToolResult.success("No target evidence"));
        assertDoesNotThrow(() -> f.effects.requireCompatibleClaims(f.connection(), missing.observation(1), one.observation(2)));
    }

    private static final class Fixture {
        final PreparedBusinessOperation prepared;
        final Map<String, byte[]> bytes = new HashMap<>();
        final Map<String, String> schemas = new HashMap<>();
        final MaterialEnvelope.KeyMaterial key = new MaterialEnvelope.KeyMaterial("fixture-keys", "k1",
                new javax.crypto.spec.SecretKeySpec(new byte[32], "AES"));
        final MaterialProtection protection;
        final PostgresSessionEffects effects;
        Fixture() throws Exception {
            var pg = PreparedCall.read(resource("prepared"));
            var source = pg.source(); String input = "{\"campaign\":\"original\"}";
            byte[] raw = input.getBytes(StandardCharsets.UTF_8);
            var exactSource = new PreparedOperationSource(source.turnRef(), source.submitCommandRef(), source.occurrenceRef(),
                    source.stepMaterialRef(), source.commandTrustRef(), source.sessionBindingRef(), source.releaseRef(),
                    source.sourceToolCallId(), source.toolBindingId(),
                    new SchemaContent(PostgresManagedBusinessRuntime.INPUT_SCHEMA, 1, "business-input",
                            new Blob("sha256:" + EvidenceDigests.sha256(raw), raw.length, "application/json")),
                    source.resourceBindingId(), source.approvalPolicyRef(), source.preparedAt(), source.expiresAt(), source.sourceVisibilityRevision());
            var target = pg.resource();
            var operation = new BusinessOperation("campaign-publish", target.resourceId(), "request-1",
                    BusinessOperation.digest("campaign-publish", target.resourceId(), "request-1", source.toolBindingId(), "Json", input));
            prepared = new PreparedBusinessOperation(exactSource, target, operation, input);
            var trust = CommandTrust.read(resource("trustA"));
            protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("business-effects", trust.scopeContext()), key, MaterialEnvelope.KeyRing.of(key));
            var profile = EffectiveProfile.withBusinessOperations(ProfileReaderV1.readEffective(resource("readonly-profile"), 1_048_576), 2);
            assertTrue(profile.value().formats().materialReaders().contains(BusinessReceipt.SCHEMA));
            assertTrue(profile.value().formats().materialWriters().contains(BusinessReceipt.SCHEMA));
            var settings = new SessionContractSettings(profile, source.releaseRef(), "business-effects", 1, 1, 1,
                    ref -> Optional.empty(), (actor, owner, action) -> false, InteractionAuthorization.DENY,
                    InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection), EffectDisclosure.DENY);
            effects = new PostgresSessionEffects("domain", settings, ignored -> Optional.empty());
        }
        BusinessReceipt receipt(BusinessReceipt.Knowledge knowledge, ToolResult result) {
            return new BusinessReceipt(prepared.resource(), prepared.operation(), knowledge, result);
        }
        void retain(BusinessReceipt receipt) { bytes.put(receipt.digest(), receipt.bytes()); schemas.put(receipt.digest(), receipt.schema()); }
        PostgresSessionEffects.Candidate projectRetained(BusinessReceipt receipt) throws Exception {
            retain(receipt); return project(BusinessReceiptResults.referenced(receipt));
        }
        PostgresSessionEffects.Candidate project(ToolResult result) throws Exception {
            Instant at = prepared.source().preparedAt();
            var candidate = new PostgresSessionEffects.Candidate(PostgresSessionEffects.writeId(prepared), EffectKind.WRITE,
                    EffectKnowledge.UNKNOWN, DispatchKnowledge.NOT_DISPATCHED, EffectEvidence.Basis.NATIVE_DISPATCH,
                    List.of(prepared.digest()), at, prepared).acknowledged(result, SOURCE, at);
            return effects.businessTarget(connection(), candidate, result, SOURCE, at);
        }
        Connection connection() {
            return proxy(Connection.class, (object, method, args) -> {
                if (method.getName().equals("createArrayOf"))
                    return proxy(java.sql.Array.class, (array, call, values) -> switch (call.getName()) {
                        case "getArray" -> args[1];
                        case "free" -> null;
                        default -> throw new AssertionError(call);
                    });
                if (!method.getName().equals("prepareStatement")) throw new AssertionError(method);
                String sql = (String) args[0]; var parameters = new HashMap<Integer, Object>();
                return proxy(PreparedStatement.class, (statement, call, values) -> switch (call.getName()) {
                    case "setObject", "setString" -> { parameters.put((Integer) values[0], values[1]); yield null; }
                    case "close", "setQueryTimeout" -> null;
                    case "executeQuery" -> {
                        List<Map<Integer, Object>> rows = new ArrayList<>();
                        assertEquals("business-effects", parameters.get(1));
                        if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                            String ref = "sha256:" + parameters.get(2);
                            if (bytes.containsKey(ref)) rows.add(Map.of(1, MaterialEnvelope.seal(bytes.get(ref), schemas.get(ref), protection.identity(), key),
                                    2, PostgresMaterialStorage.ENVELOPE, 3, schemas.get(ref)));
                        } else if (sql.startsWith("SELECT digest,plaintext_schema")) {
                            assertEquals(TargetReceipt.SCHEMA, parameters.get(2)); assertEquals(BusinessReceipt.SCHEMA, parameters.get(3));
                            var digests = (String[]) ((java.sql.Array) parameters.get(4)).getArray();
                            for (String digest : digests) if (schemas.containsKey("sha256:" + digest))
                                rows.add(Map.of(1, digest, 2, schemas.get("sha256:" + digest)));
                        } else throw new AssertionError(sql);
                        AtomicInteger cursor = new AtomicInteger(-1);
                        yield proxy(ResultSet.class, (row, operation, columns) -> switch (operation.getName()) {
                            case "next" -> cursor.incrementAndGet() < rows.size();
                            case "close" -> null;
                            case "getBytes", "getString" -> rows.get(cursor.get()).get(columns[0]);
                            default -> throw new AssertionError(operation);
                        });
                    }
                    default -> throw new AssertionError(call);
                });
            });
        }
    }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
    private static byte[] resource(String name) throws Exception {
        try (var input = PostgresBusinessEffectReceiptTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input).readAllBytes();
        }
    }
}
