package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalRequest;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Exact-call binding for approval Wait payloads. */
public final class DurableToolApproval {

    private static final long SCHEMA_VERSION = 1L;
    private static final Set<String> PAYLOAD_FIELDS = Set.of(
            "schemaVersion",
            "approvalId",
            "requestDigest",
            "outcome",
            "actor",
            "reason",
            "decidedAt");

    private DurableToolApproval() {
    }

    /**
     * Creates the authenticated payload submitted to one active approval Wait.
     * Authentication, authorization and the Durable Trigger audit actor belong
     * to the host facade; this method binds that decision to one exact request.
     */
    public static Map<String, Object> payload(
            ApprovalRequest request, ApprovalDecision decision) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(decision, "decision");
        return Map.of(
                "schemaVersion", SCHEMA_VERSION,
                "approvalId", request.approvalId(),
                "requestDigest", requestDigest(request),
                "outcome", decision.outcome().name(),
                "actor", decision.actor(),
                "reason", decision.reason(),
                "decidedAt", decision.decidedAt().toString());
    }

    /**
     * Verifies an approval payload before its bound Tool Effect is admitted.
     * A decision or resume at/after expiry is deterministically downgraded to
     * EXPIRED; a future-dated decision is rejected as invalid evidence.
     *
     * @param payload detached Durable Trigger payload
     * @param expected request persisted for the active Wait occurrence
     * @param resumedAt authoritative host time persisted with Trigger admission
     * @return verified decision, possibly downgraded to EXPIRED
     */
    public static ApprovalDecision verify(
            Map<String, Object> payload,
            ApprovalRequest expected,
            Instant resumedAt) {
        Objects.requireNonNull(expected, "expected");
        Instant observed = Objects.requireNonNull(resumedAt, "resumedAt");
        Map<String, Object> value = exactMap(payload, PAYLOAD_FIELDS, "approval payload");
        if (integer(value.get("schemaVersion"), "schemaVersion") != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported approval payload schemaVersion");
        }
        if (!expected.approvalId().equals(text(value, "approvalId"))) {
            throw new IllegalArgumentException(
                    "Approval payload does not match the active approval identity");
        }
        if (!requestDigest(expected).equals(text(value, "requestDigest"))) {
            throw new IllegalArgumentException(
                    "Approval payload does not match the exact Tool call contract");
        }
        Instant decidedAt = instant(value, "decidedAt");
        if (decidedAt.isAfter(observed)) {
            throw new IllegalArgumentException(
                    "Approval decision must not be later than its authoritative resume time");
        }
        ApprovalDecision decision = new ApprovalDecision(
                outcome(value),
                text(value, "actor"),
                text(value, "reason"),
                decidedAt);
        if (!decidedAt.isBefore(expected.expiresAt())
                || !observed.isBefore(expected.expiresAt())) {
            return new ApprovalDecision(
                    ApprovalDecision.Outcome.EXPIRED,
                    decision.actor(),
                    decision.reason(),
                    decision.decidedAt());
        }
        return decision;
    }

    /** Returns the canonical identity of one exact approval request. */
    public static String requestDigest(ApprovalRequest request) {
        Objects.requireNonNull(request, "request");
        ToolCall call = request.call();
        ToolSpec tool = request.tool();
        if (!call.toolName().equals(tool.name())) {
            throw new IllegalArgumentException(
                    "Approval ToolCall name does not match its Tool contract");
        }
        StringBuilder canonical = new StringBuilder(
                "compileflow-agent-durable/approval-request/v1\n");
        DurableAgentContracts.append(canonical, "approvalId", request.approvalId());
        DurableAgentContracts.append(canonical, "runId", request.runId().value());
        DurableAgentContracts.append(canonical, "turnId", request.turnId().value());
        DurableAgentContracts.append(canonical, "call.id", call.id().value());
        DurableAgentContracts.append(canonical, "call.toolName", call.toolName());
        DurableAgentContracts.append(
                canonical, "call.argumentsJson", call.argumentsJson());
        appendSorted(canonical, "call.metadata", call.metadata());
        DurableAgentContracts.append(canonical, "tool.name", tool.name());
        DurableAgentContracts.append(
                canonical, "tool.description", tool.description());
        DurableAgentContracts.append(
                canonical, "tool.inputSchema", tool.inputJsonSchema());
        DurableAgentContracts.append(
                canonical, "tool.schemaDialect", tool.schemaDialect().uri());
        DurableAgentContracts.append(
                canonical,
                "tool.outputSchema",
                tool.outputJsonSchema().orElse(""));
        DurableAgentContracts.appendEffect(
                canonical, "tool.effect", tool.effect());
        tool.requiredCapabilities().forEach(capability ->
                DurableAgentContracts.append(
                        canonical, "tool.requiredCapability", capability));
        appendSorted(canonical, "tool.metadata", tool.metadata());
        DurableAgentContracts.append(canonical, "policy", request.policy());
        DurableAgentContracts.append(
                canonical, "expiresAt", request.expiresAt().toString());
        return DurableAgentContracts.digest(canonical.toString());
    }

    private static void appendSorted(
            StringBuilder canonical,
            String prefix,
            Map<String, String> values) {
        values.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> DurableAgentContracts.append(
                        canonical,
                        prefix + '.' + entry.getKey(),
                        entry.getValue()));
    }

    private static ApprovalDecision.Outcome outcome(Map<String, Object> value) {
        try {
            return ApprovalDecision.Outcome.valueOf(text(value, "outcome"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(
                    "Unsupported approval outcome", invalid);
        }
    }

    private static Instant instant(Map<String, Object> value, String field) {
        try {
            return Instant.parse(text(value, field));
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException(
                    field + " must be an ISO-8601 Instant", invalid);
        }
    }

    private static long integer(Object value, String field) {
        if (!(value instanceof Number number)
                || number instanceof Float
                || number instanceof Double) {
            throw new IllegalArgumentException(field + " must be an integer Number");
        }
        try {
            return new java.math.BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException(field + " is outside long range", invalid);
        }
    }

    private static Map<String, Object> exactMap(
            Object value, Set<String> fields, String name) {
        if (!(value instanceof Map<?, ?> source)) {
            throw new IllegalArgumentException(name + " must be a Map");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> {
            if (!(key instanceof String field)) {
                throw new IllegalArgumentException(name + " keys must be Strings");
            }
            result.put(field, item);
        });
        if (!result.keySet().equals(fields)) {
            throw new IllegalArgumentException(name + " must contain exactly " + fields);
        }
        return Map.copyOf(result);
    }

    private static String text(Map<String, Object> value, String field) {
        Object item = value.get(field);
        if (!(item instanceof String text)) {
            throw new IllegalArgumentException(field + " must be a String");
        }
        return text;
    }
}
