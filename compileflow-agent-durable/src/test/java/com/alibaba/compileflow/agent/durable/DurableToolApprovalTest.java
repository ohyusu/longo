package com.alibaba.compileflow.agent.durable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalRequest;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DurableToolApprovalTest {

    private static final Instant EXPIRES =
            Instant.parse("2026-08-02T12:10:00Z");

    @Test
    void verifiesAnApprovalBoundToTheExactCallAndContract() {
        ApprovalRequest request = request("{\"requestId\":\"key-1\"}");
        ApprovalDecision approved = decision(
                ApprovalDecision.Outcome.APPROVED,
                Instant.parse("2026-08-02T12:01:00Z"));

        ApprovalDecision verified = DurableToolApproval.verify(
                DurableToolApproval.payload(request, approved),
                request,
                Instant.parse("2026-08-02T12:02:00Z"));

        assertThat(verified).isEqualTo(approved);
        assertThat(DurableToolApproval.requestDigest(request)).hasSize(64);
    }

    @Test
    void rejectsAStaleApprovalAfterToolArgumentsChange() {
        ApprovalRequest original = request("{\"requestId\":\"key-1\"}");
        ApprovalRequest changed = request("{\"requestId\":\"key-2\"}");
        Map<String, Object> payload = DurableToolApproval.payload(
                original,
                decision(
                        ApprovalDecision.Outcome.APPROVED,
                        Instant.parse("2026-08-02T12:01:00Z")));

        assertThatThrownBy(() -> DurableToolApproval.verify(
                        payload,
                        changed,
                        Instant.parse("2026-08-02T12:02:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact Tool call contract");
    }

    @Test
    void lateResumeCannotTurnAnOldApprovalIntoWriteAuthority() {
        ApprovalRequest request = request("{}");
        ApprovalDecision verified = DurableToolApproval.verify(
                DurableToolApproval.payload(
                        request,
                        decision(
                                ApprovalDecision.Outcome.APPROVED,
                                Instant.parse("2026-08-02T12:01:00Z"))),
                request,
                EXPIRES);

        assertThat(verified.outcome())
                .isEqualTo(ApprovalDecision.Outcome.EXPIRED);
    }

    @Test
    void futureDatedDecisionIsInvalidEvidence() {
        ApprovalRequest request = request("{}");
        Map<String, Object> payload = DurableToolApproval.payload(
                request,
                decision(
                        ApprovalDecision.Outcome.APPROVED,
                        Instant.parse("2026-08-02T12:03:00Z")));

        assertThatThrownBy(() -> DurableToolApproval.verify(
                        payload,
                        request,
                        Instant.parse("2026-08-02T12:02:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("authoritative resume time");
    }

    @Test
    void payloadCodecFailsClosedForUnknownFields() {
        ApprovalRequest request = request("{}");
        Map<String, Object> payload = new LinkedHashMap<>(
                DurableToolApproval.payload(
                        request,
                        decision(
                                ApprovalDecision.Outcome.REJECTED,
                                Instant.parse("2026-08-02T12:01:00Z"))));
        payload.put("bypass", true);

        assertThatThrownBy(() -> DurableToolApproval.verify(
                        payload,
                        request,
                        Instant.parse("2026-08-02T12:02:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly");
    }

    @Test
    void requestDigestIsIndependentOfMetadataInsertionOrder() {
        ApprovalRequest first = request(
                callMetadata("provider.index", "0", "trace", "t-1"),
                tool("owner", "orders", "region", "test"));
        ApprovalRequest second = request(
                callMetadata("trace", "t-1", "provider.index", "0"),
                tool("region", "test", "owner", "orders"));

        assertThat(DurableToolApproval.requestDigest(first))
                .isEqualTo(DurableToolApproval.requestDigest(second));
    }

    private static ApprovalRequest request(String argumentsJson) {
        return request(
                new ToolCall(
                        ToolCallId.of("call-1"),
                        "order.create",
                        argumentsJson),
                tool());
    }

    private static ApprovalRequest request(ToolCall call, Tool tool) {
        return new ApprovalRequest(
                "approval-1",
                RunId.of("run-1"),
                TurnId.of("turn-1"),
                call,
                tool.spec(),
                "four-eyes",
                EXPIRES);
    }

    private static ToolCall callMetadata(String... metadata) {
        return new ToolCall(
                ToolCallId.of("call-1"),
                "order.create",
                "{}",
                pairs(metadata));
    }

    private static Tool tool(String... metadata) {
        Tool.Builder builder = Tool.builder("order.create")
                .description("Creates one order")
                .inputSchema("{\"type\":\"object\"}")
                .outputSchema("{\"type\":\"object\"}")
                .effect(Effects.idempotentWrite("requestId")
                        .requiringApproval("four-eyes"))
                .synchronous((invocation, context) -> ToolResult.success("unused"));
        Map<String, String> values = pairs(metadata);
        values.forEach(builder::metadata);
        return builder.build();
    }

    private static Map<String, String> pairs(String... values) {
        if (values.length % 2 != 0) {
            throw new IllegalArgumentException("metadata must be key/value pairs");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            result.put(values[index], values[index + 1]);
        }
        return result;
    }

    private static ApprovalDecision decision(
            ApprovalDecision.Outcome outcome, Instant decidedAt) {
        return new ApprovalDecision(
                outcome,
                "operator-7",
                "Reviewed exact order request",
                decidedAt);
    }
}
