package com.alibaba.compileflow.agent.api.tool;

import java.time.Duration;
import java.util.Optional;

/** Safe, opinionated presets for common tool-effect semantics. */
public final class Effects {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private Effects() {
    }

    /** @return a recomputable local pure-effect descriptor */
    public static EffectDescriptor pure() {
        return new EffectDescriptor(
                EffectKind.PURE,
                ResultPolicy.RECOMPUTE,
                IdempotencyMode.NONE,
                Optional.empty(),
                RecoveryStrategy.RETRY,
                Optional.empty(),
                Optional.empty(),
                RiskLevel.LOW,
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT);
    }

    /** @return an external read whose result must be recorded for replay */
    public static EffectDescriptor recordedRead() {
        return new EffectDescriptor(
                EffectKind.OBSERVE,
                ResultPolicy.RECORD,
                IdempotencyMode.NONE,
                Optional.empty(),
                RecoveryStrategy.RETRY,
                Optional.empty(),
                Optional.empty(),
                RiskLevel.LOW,
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT);
    }

    /**
     * Describes a write eligible for durable retry because an external
     * idempotency key protects it. The local runner still dispatches it once.
     *
     * @param keyField argument field carrying the idempotency key
     * @return keyed write descriptor
     */
    public static EffectDescriptor idempotentWrite(String keyField) {
        return new EffectDescriptor(
                EffectKind.WRITE,
                ResultPolicy.RECORD,
                IdempotencyMode.KEYED,
                Optional.of(keyField),
                RecoveryStrategy.RETRY,
                Optional.empty(),
                Optional.empty(),
                RiskLevel.MEDIUM,
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT);
    }

    /**
     * Describes a keyed write whose uncertain outcome a durable host can
     * reconcile. The local runner reports the unknown outcome and stops.
     *
     * @param keyField argument field carrying the idempotency key
     * @param reconcileTool read tool used to determine the external outcome
     * @return reconcilable write descriptor
     */
    public static EffectDescriptor reconcilableWrite(
            String keyField, String reconcileTool) {
        return new EffectDescriptor(
                EffectKind.WRITE,
                ResultPolicy.RECORD,
                IdempotencyMode.KEYED,
                Optional.of(keyField),
                RecoveryStrategy.RECONCILE,
                Optional.of(reconcileTool),
                Optional.empty(),
                RiskLevel.HIGH,
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT);
    }
}
