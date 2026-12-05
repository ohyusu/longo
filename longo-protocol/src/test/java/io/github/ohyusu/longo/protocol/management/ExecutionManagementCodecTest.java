package io.github.ohyusu.longo.protocol.management;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.management.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ExecutionManagementCodecTest {
    private static final String R = "sha256:" + "1".repeat(64), SUBJECT = "sha256:" + "2".repeat(64);
    private static final IntentActor ACTOR = new IntentActor("issuer", "operator", ActorKind.HUMAN);
    private static final Instant TIME = Instant.parse("2026-10-27T01:02:03.123456Z");
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
    private static ReleaseExecutionRevocationReceipt receipt() {
        var request = new ReleaseExecutionRevocationRequest(0, R);
        var result = new ReleaseExecutionRevocationReceipt.Result(R, 1, SUBJECT);
        return new ReleaseExecutionRevocationReceipt("domain", "command-id", "key", ACTOR,
                ManagementCodec.revocationIntent("domain", ACTOR, request).digest(), TIME,
                ManagementCodec.revocationResult(result).digest(), result);
    }
    @Test void requestHasIndependentVersionAndZeroBasedExecutionRevision() {
        var request = new ReleaseExecutionRevocationRequest(0, R);
        String golden = "{\"expectedExecutionRevision\":\"0\",\"releaseRef\":\"" + R
                + "\",\"schema\":\"compileflow-agent.release-execution-revocation-request/v1\"}";
        assertArrayEquals(bytes(golden), ManagementCodec.revocationRequest(request).bytes());
        assertEquals(request, ManagementCodec.readRevocationRequest(bytes(golden)));
        assertEquals(request, ManagementCodec.readRevocationRequest(StrictJsonReader.read(bytes(golden), ManagementCodec.MAX_BYTES)));
        for (String bad : List.of(golden.replace("\"0\"", "0"), golden.replace("\"0\"", "\"-1\""),
                golden.replace("\"0\"", "\"00\""), golden.replace("/v1", "/v2"),
                golden.replace("{", "{\"body\":\"untrusted\","), golden.replace("\"0\"", "null"))) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readRevocationRequest(bytes(bad)));
        }
        assertThrows(IllegalArgumentException.class, () -> new ReleaseExecutionRevocationRequest(-1, R));
        var material = ManagementCodec.revocationIntent("domain", ACTOR, request);
        assertEquals(request, ManagementCodec.readRevocationIntent(material.bytes(), material.digest()).request());
        assertNotEquals(material.digest(), ManagementCodec.revocationIntent("other", ACTOR, request).digest());
        assertNotEquals(material.digest(), ManagementCodec.revocationIntent("domain", ACTOR,
                new ReleaseExecutionRevocationRequest(1, R)).digest());
    }
    @Test void revocationReceiptBindsClosedResultAndOriginalIntentAndPolicyReaderRefusesIt() {
        var receipt = receipt(); var wire = ManagementCodec.receipt((ManagementReceipt) receipt);
        assertEquals(receipt, ManagementCodec.readCommandReceipt(wire.bytes(), wire.digest()));
        assertThrows(ManagementCodec.UnsupportedReceiptSchemaException.class, () -> ManagementCodec.readReceipt(wire.bytes()));
        String value = text(wire.bytes());
        for (String bad : List.of(value.replace("RELEASE_EXECUTION_REVOKED", "POLICY_REPLACED"),
                value.replace(receipt.resultRef(), R), value.replace(SUBJECT, R),
                value.replace(receipt.intentDigest(), R), value.replace("\"executionRevision\":\"1\"", "\"executionRevision\":\"2\""),
                value.replace("\"domain\"", "\"other\""), value.replace("\"operator\"", "\"other\""),
                value.replace(ReleaseExecutionRevocationReceipt.SCHEMA, "compileflow-agent.management-command-receipt/v2"),
                value.replace("/v1", "/v99"), value + "\n")) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readCommandReceipt(bytes(bad)));
        }
        assertThrows(IllegalArgumentException.class, () -> new ReleaseExecutionRevocationReceipt.Result(R, 0, SUBJECT));
    }
    @Test void originalPolicyReceiptHasSameV1GoldenBytesThroughBothWriters() {
        var policy = new ReleaseAdmissionPolicy("domain", 2, R, List.of(R), TIME, ReleaseAdmissionPolicy.Origin.COMMAND, Optional.of(ACTOR));
        var intent = ManagementCodec.intent("domain", ACTOR, new ReleaseAdmissionPolicyUpdate(1, R, List.of(R)));
        String policyRef = ManagementCodec.policy(policy).digest();
        var original = new ManagementCommandReceipt("domain", "command-id", "key", ACTOR, intent.digest(), TIME, policyRef, policy);
        String actor = "{\"issuerId\":\"issuer\",\"kind\":\"HUMAN\",\"subjectId\":\"operator\"}";
        String policyGolden = "{\"actor\":" + actor + ",\"admittedReleaseRefs\":[\"" + R + "\"],\"defaultReleaseRef\":\"" + R
                + "\",\"domainRef\":\"domain\",\"origin\":\"COMMAND\",\"recordedAt\":\"2026-10-27T01:02:03.123456Z\",\"revision\":\"2\",\"schema\":\"compileflow-agent.release-admission-policy/v1\"}";
        String golden = "{\"acceptedAt\":\"2026-10-27T01:02:03.123456Z\",\"actor\":" + actor
                + ",\"commandId\":\"command-id\",\"commandKey\":\"key\",\"domainRef\":\"domain\",\"intentDigest\":\"" + intent.digest()
                + "\",\"policy\":" + policyGolden + ",\"policyRef\":\"" + policyRef
                + "\",\"schema\":\"compileflow-agent.management-command-receipt/v1\"}";
        assertArrayEquals(bytes(golden), ManagementCodec.receipt(original).bytes());
        assertArrayEquals(bytes(golden), ManagementCodec.receipt((ManagementReceipt) original).bytes());
        assertEquals(original, ManagementCodec.readReceipt(bytes(golden)));
        assertEquals(original, ManagementCodec.readCommandReceipt(bytes(golden)));
    }
    @Test void allErrorCodesUseOneClosedCurrentGrammar() {
        for (ManagementError.Code code : ManagementError.Code.values()) {
            var knowledge = code == ManagementError.Code.NOT_OBSERVED ? ManagementError.AdmissionKnowledge.NOT_OBSERVED
                    : code == ManagementError.Code.OUTCOME_UNKNOWN ? ManagementError.AdmissionKnowledge.UNKNOWN
                    : ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT;
            var error = new ManagementError(code, knowledge, Optional.of("key"));
            String golden = "{\"error\":{\"admissionKnowledge\":\"" + knowledge + "\",\"code\":\"" + code
                    + "\",\"commandKey\":\"key\"},\"schema\":\"compileflow-agent.management-error/v1\"}";
            assertEquals(ManagementError.SCHEMA, error.schema());
            assertArrayEquals(bytes(golden), ManagementCodec.error(error).bytes());
            assertEquals(error, ManagementCodec.readError(bytes(golden)));
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readError(bytes(golden.replace("/v1", "/v2"))));
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readError(bytes(golden.replace(code.name(), "FUTURE_CODE"))));
        }
    }
    @Test void notRevokedObservationNeverClaimsQualificationAndRevokedRequiresOriginalReceipt() {
        for (long revision : List.of(0L, 3L)) {
            var observation = new ReleaseExecutionEligibility("domain", R, revision, ReleaseExecutionEligibility.State.NOT_REVOKED, TIME, Optional.empty());
            assertEquals(observation, ManagementCodec.readEligibility(ManagementCodec.eligibility(observation).bytes()));
        }
        var revoked = new ReleaseExecutionEligibility("domain", R, 3, ReleaseExecutionEligibility.State.REVOKED, TIME,
                Optional.of(ManagementCodec.receipt((ManagementReceipt) receipt()).digest()));
        assertEquals(revoked, ManagementCodec.readEligibility(ManagementCodec.eligibility(revoked).bytes()));
        assertThrows(IllegalArgumentException.class, () -> new ReleaseExecutionEligibility("domain", R, 0, ReleaseExecutionEligibility.State.REVOKED, TIME, Optional.of(SUBJECT)));
        assertThrows(IllegalArgumentException.class, () -> new ReleaseExecutionEligibility("domain", R, 1, ReleaseExecutionEligibility.State.REVOKED, TIME, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new ReleaseExecutionEligibility("domain", R, 1, ReleaseExecutionEligibility.State.NOT_REVOKED, TIME, Optional.of(SUBJECT)));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readEligibility(bytes(text(ManagementCodec.eligibility(revoked).bytes()).replace("REVOKED", "ELIGIBLE"))));
    }
}
