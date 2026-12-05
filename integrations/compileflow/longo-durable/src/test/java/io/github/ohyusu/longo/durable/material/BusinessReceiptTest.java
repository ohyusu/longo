package io.github.ohyusu.longo.durable.material;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Exact evidence codec tests; no target execution, Provider call or business-effect qualification. */
class BusinessReceiptTest {
    private static final TargetResource TARGET = new TargetResource("target", "tenant", "app", "account", "campaigns", "CAMPAIGN", "campaign-1");
    private static final BusinessOperation OPERATION = new BusinessOperation("campaign-publish", "campaign-1", "request-1", "a".repeat(64));

    @Test void fullResultAndStableReceiptRoundTripWithoutAttemptOrActorFacts() {
        var payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text("原始结果"),
                new ToolResultPayload.Resource(ResourceDescriptor.embedded("application/octet-stream",
                        new byte[] {1, 2, 3}, Optional.of("evidence.bin")))), Optional.of("{\"status\":\"accepted\"}"));
        var result = ToolResult.of(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, payload, "", Map.of("businessRevision", "7"));
        var receipt = new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.APPLIED, result);
        var decoded = BusinessReceipt.read(receipt.bytes(), receipt.digest());
        assertArrayEquals(receipt.bytes(), decoded.bytes());
        assertArrayEquals(receipt.resultBytes(), decoded.resultBytes());
        assertEquals(receipt.resultDigest(), decoded.resultDigest());
        assertEquals(AgentObservationCodec.encodeToolResult(result), AgentObservationCodec.encodeToolResult(decoded.result()));
        assertEquals(receipt.digest(), BusinessReceipt.read(receipt.bytes()).digest());
        assertEquals(List.of(), MaterialClosure.blobs(receipt));
        assertFalse(receipt.toString().contains("campaign-1"));
        byte[] copy = decoded.resultBytes(); copy[0] = ' ';
        assertArrayEquals(receipt.resultBytes(), decoded.resultBytes());
    }

    @Test void targetKnowledgeIsIndependentOfHandlerSuccess() {
        var success = ToolResult.successJson("{\"status\":\"REJECTED\"}");
        var applied = new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.APPLIED, success);
        var rejected = new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.NOT_APPLIED, success);
        var unknown = new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.UNKNOWN, success);
        assertEquals(3, Set.of(applied.digest(), rejected.digest(), unknown.digest()).size());
        assertEquals(applied.resultDigest(), rejected.resultDigest());
        assertDoesNotThrow(() -> new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.APPLIED,
                ToolResult.terminalFailure("after_commit", "A separate handler step failed")));
        assertEquals(BusinessReceipt.Knowledge.NOT_APPLIED, BusinessProof.result(rejected).receipt().orElseThrow().knowledge());
        assertTrue(BusinessProof.result(OPERATION, success).receipt().isEmpty());
    }

    @Test void preAdmissionResultIsBoundedAndCannotInjectManagedReference() {
        assertThrows(IllegalArgumentException.class, () -> new BusinessReceipt(TARGET, OPERATION,
                BusinessReceipt.Knowledge.UNKNOWN, ToolResult.unknown("unknown", "No durable proof")));
        assertThrows(IllegalArgumentException.class, () -> new BusinessReceipt(TARGET, OPERATION,
                BusinessReceipt.Knowledge.APPLIED, ToolResult.accepted(ToolResult.success("done"))));
        var forged = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, "done", "",
                Map.of(BusinessReceipt.REFERENCE_METADATA_KEY, "sha256:" + "b".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.APPLIED, forged));
        assertThrows(IllegalArgumentException.class, () -> new BusinessReceipt(TARGET, OPERATION,
                BusinessReceipt.Knowledge.APPLIED, ToolResult.success("x".repeat(BusinessReceipt.MAX_RESULT_BYTES))));
        var other = new BusinessOperation(OPERATION.scope(), "another-resource", OPERATION.businessKey(), OPERATION.intentDigest());
        assertThrows(IllegalArgumentException.class, () -> new BusinessReceipt(TARGET, other, BusinessReceipt.Knowledge.APPLIED, ToolResult.success("done")));
    }

    @Test void codecRejectsNoncanonicalUnknownDuplicateAndTamperedFields() {
        var receipt = new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.APPLIED, ToolResult.success("done"));
        String raw = new String(receipt.bytes(), StandardCharsets.UTF_8);
        List<String> invalid = List.of(" " + raw, raw + "\n", "{\"extra\":\"x\"," + raw.substring(1),
                "{\"schema\":\"" + BusinessReceipt.SCHEMA + "\"," + raw.substring(1),
                raw.replace(receipt.resultDigest(), "sha256:" + "b".repeat(64)),
                raw.replace("\"knowledge\":\"APPLIED\"", "\"knowledge\":null"));
        for (String value : invalid)
            assertThrows(IllegalArgumentException.class, () -> BusinessReceipt.read(value.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> BusinessReceipt.read(receipt.bytes(), "sha256:" + "b".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> BusinessReceipt.read(
                raw.replace("\"knowledge\":\"APPLIED\"", "\"knowledge\":\"NOT_APPLIED\"").getBytes(StandardCharsets.UTF_8), receipt.digest()));
    }

    @Test void proofCannotSubstituteOperationOrOriginalResult() {
        var receipt = new BusinessReceipt(TARGET, OPERATION, BusinessReceipt.Knowledge.APPLIED, ToolResult.success("done"));
        var proof = BusinessProof.result(receipt);
        assertEquals(OPERATION, proof.operation());
        assertSame(receipt.result(), proof.result().orElseThrow());
        var other = new BusinessOperation(OPERATION.scope(), OPERATION.resourceKey(), "other-request", OPERATION.intentDigest());
        assertThrows(IllegalArgumentException.class, () -> new BusinessProof(other, BusinessProof.Kind.OPERATION_RESULT,
                Optional.of(receipt.result()), Optional.of(receipt)));
        assertThrows(IllegalArgumentException.class, () -> new BusinessProof(OPERATION, BusinessProof.Kind.OPERATION_RESULT,
                Optional.of(ToolResult.success("substituted")), Optional.of(receipt)));
        assertThrows(IllegalArgumentException.class, () -> new BusinessProof(OPERATION, BusinessProof.Kind.UNKNOWN,
                Optional.empty(), Optional.of(receipt)));
    }
}
