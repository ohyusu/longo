package com.alibaba.compileflow.agent.api.tool;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Orthogonal semantics of a tool's interaction with external state. Presets in
 * {@link Effects} provide the common developer-facing forms. Recovery fields
 * describe what a durable host may safely do; they do not enable automatic
 * recovery in the local runner.
 */
public record EffectDescriptor(
        EffectKind kind,
        ResultPolicy resultPolicy,
        IdempotencyMode idempotency,
        Optional<String> idempotencyField,
        RecoveryStrategy recovery,
        Optional<String> reconcileTool,
        Optional<String> compensationTool,
        RiskLevel risk,
        Optional<String> approvalPolicy,
        Optional<String> concurrencyKeyField,
        Duration timeout) {

    /**
     * Validates cross-field effect, replay and recovery invariants.
     *
     * @param kind relation to external state
     * @param resultPolicy replay result policy
     * @param idempotency external de-duplication guarantee
     * @param idempotencyField optional keyed-idempotency argument
     * @param recovery uncertain-outcome recovery strategy
     * @param reconcileTool optional reconciliation tool
     * @param compensationTool optional business compensation tool
     * @param risk business/security risk
     * @param approvalPolicy optional approval policy
     * @param concurrencyKeyField optional conflicting-resource argument
     * @param timeout per-call timeout
     */
    public EffectDescriptor {
        kind = Objects.requireNonNull(kind, "kind");
        resultPolicy = Objects.requireNonNull(resultPolicy, "resultPolicy");
        idempotency = Objects.requireNonNull(idempotency, "idempotency");
        idempotencyField = normalize(idempotencyField, "idempotencyField");
        recovery = Objects.requireNonNull(recovery, "recovery");
        reconcileTool = normalize(reconcileTool, "reconcileTool");
        compensationTool = normalize(compensationTool, "compensationTool");
        risk = Objects.requireNonNull(risk, "risk");
        approvalPolicy = normalize(approvalPolicy, "approvalPolicy");
        concurrencyKeyField = normalize(
                concurrencyKeyField, "concurrencyKeyField");
        timeout = Objects.requireNonNull(timeout, "timeout");
        validate(kind, resultPolicy, idempotency, idempotencyField,
                recovery, reconcileTool, compensationTool, timeout);
    }

    private static Optional<String> normalize(
            Optional<String> value, String name) {
        Objects.requireNonNull(value, name);
        return value.map(text -> AgentApiValues.requireText(text, name, 256));
    }

    private static void validate(
            EffectKind kind,
            ResultPolicy resultPolicy,
            IdempotencyMode idempotency,
            Optional<String> idempotencyField,
            RecoveryStrategy recovery,
            Optional<String> reconcileTool,
            Optional<String> compensationTool,
            Duration timeout) {
        if (timeout.isZero() || timeout.isNegative()
                || timeout.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException(
                    "timeout must be in the interval (PT0S, PT1H]");
        }
        if (kind == EffectKind.PURE
                && resultPolicy != ResultPolicy.RECOMPUTE) {
            throw new IllegalArgumentException(
                    "PURE effects must use RECOMPUTE result policy");
        }
        if (kind == EffectKind.WRITE
                && resultPolicy != ResultPolicy.RECORD) {
            throw new IllegalArgumentException(
                    "WRITE effects must use RECORD result policy");
        }
        if (kind != EffectKind.WRITE
                && idempotency != IdempotencyMode.NONE) {
            throw new IllegalArgumentException(
                    "Only WRITE effects may declare external idempotency");
        }
        if (kind != EffectKind.WRITE
                && recovery != RecoveryStrategy.RETRY) {
            throw new IllegalArgumentException(
                    "PURE and OBSERVE effects use retry recovery");
        }
        if (idempotency == IdempotencyMode.KEYED
                && idempotencyField.isEmpty()) {
            throw new IllegalArgumentException(
                    "KEYED idempotency requires idempotencyField");
        }
        if (idempotency != IdempotencyMode.KEYED
                && idempotencyField.isPresent()) {
            throw new IllegalArgumentException(
                    "idempotencyField is only valid for KEYED idempotency");
        }
        if (recovery == RecoveryStrategy.RECONCILE
                && (idempotency != IdempotencyMode.KEYED
                || reconcileTool.isEmpty())) {
            throw new IllegalArgumentException(
                    "RECONCILE requires KEYED idempotency and reconcileTool");
        }
        if (recovery != RecoveryStrategy.RECONCILE
                && reconcileTool.isPresent()) {
            throw new IllegalArgumentException(
                    "reconcileTool is only valid for RECONCILE recovery");
        }
        if (kind == EffectKind.WRITE
                && recovery == RecoveryStrategy.RETRY
                && idempotency == IdempotencyMode.NONE) {
            throw new IllegalArgumentException(
                    "Retryable WRITE effects require natural or keyed idempotency");
        }
        if (kind != EffectKind.WRITE && compensationTool.isPresent()) {
            throw new IllegalArgumentException(
                    "Only WRITE effects may declare compensation");
        }
        reconcileTool.ifPresent(tool -> requireToolName(
                tool, "reconcileTool"));
        compensationTool.ifPresent(tool -> requireToolName(
                tool, "compensationTool"));
    }

    private static void requireToolName(String value, String name) {
        if (!value.matches("[A-Za-z][A-Za-z0-9_.-]*")) {
            throw new IllegalArgumentException(
                    name + " must be a valid tool name: " + value);
        }
    }

    /**
     * Copies this descriptor with a required approval policy.
     *
     * @param policy approval policy identity
     * @return updated descriptor
     */
    public EffectDescriptor requiringApproval(String policy) {
        return new EffectDescriptor(
                kind, resultPolicy, idempotency, idempotencyField,
                recovery, reconcileTool, compensationTool, risk,
                Optional.of(policy), concurrencyKeyField, timeout);
    }

    /**
     * Copies this write descriptor with a compensation tool.
     *
     * @param toolName compensation tool name
     * @return updated descriptor
     */
    public EffectDescriptor withCompensation(String toolName) {
        return new EffectDescriptor(
                kind, resultPolicy, idempotency, idempotencyField,
                recovery, reconcileTool, Optional.of(toolName), risk,
                approvalPolicy, concurrencyKeyField, timeout);
    }

    /**
     * Copies this descriptor with a conflicting-resource key field.
     *
     * @param field argument field
     * @return updated descriptor
     */
    public EffectDescriptor withConcurrencyKey(String field) {
        return new EffectDescriptor(
                kind, resultPolicy, idempotency, idempotencyField,
                recovery, reconcileTool, compensationTool, risk,
                approvalPolicy, Optional.of(field), timeout);
    }

    /**
     * Copies this descriptor with a per-call timeout.
     *
     * @param value positive timeout up to one hour
     * @return updated descriptor
     */
    public EffectDescriptor withTimeout(Duration value) {
        return new EffectDescriptor(
                kind, resultPolicy, idempotency, idempotencyField,
                recovery, reconcileTool, compensationTool, risk,
                approvalPolicy, concurrencyKeyField, value);
    }
}
