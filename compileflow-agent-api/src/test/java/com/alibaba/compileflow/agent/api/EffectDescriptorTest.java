package com.alibaba.compileflow.agent.api;

import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import com.alibaba.compileflow.agent.api.tool.EffectKind;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.IdempotencyMode;
import com.alibaba.compileflow.agent.api.tool.RecoveryStrategy;
import com.alibaba.compileflow.agent.api.tool.ResultPolicy;
import com.alibaba.compileflow.agent.api.tool.RiskLevel;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EffectDescriptorTest {

    @Test
    void permitsManualRecoveryForANonIdempotentWrite() {
        EffectDescriptor effect = effect(
                EffectKind.WRITE,
                IdempotencyMode.NONE,
                RecoveryStrategy.MANUAL);

        assertThat(effect.resultPolicy()).isEqualTo(ResultPolicy.RECORD);
        assertThat(effect.recovery()).isEqualTo(RecoveryStrategy.MANUAL);
    }

    @Test
    void retryableWritesRequireAnIdempotencyGuarantee() {
        assertThatThrownBy(() -> effect(
                EffectKind.WRITE,
                IdempotencyMode.NONE,
                RecoveryStrategy.RETRY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require natural or keyed idempotency");
    }

    @Test
    void nonWriteEffectsCannotClaimWriteOnlySemantics() {
        assertThatThrownBy(() -> new EffectDescriptor(
                EffectKind.OBSERVE,
                ResultPolicy.RECORD,
                IdempotencyMode.NATURAL,
                Optional.empty(),
                RecoveryStrategy.RETRY,
                Optional.empty(),
                Optional.empty(),
                RiskLevel.LOW,
                Optional.empty(),
                Optional.empty(),
                Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Only WRITE effects");

        assertThatThrownBy(() -> Effects.pure()
                .withCompensation("undoWrite"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("compensation");
    }

    @Test
    void referencedOperationsMustBeValidToolNames() {
        assertThatThrownBy(() -> Effects.reconcilableWrite(
                "requestId", "not a tool"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reconcileTool");
    }

    private static EffectDescriptor effect(
            EffectKind kind,
            IdempotencyMode idempotency,
            RecoveryStrategy recovery) {
        return new EffectDescriptor(
                kind,
                kind == EffectKind.PURE
                        ? ResultPolicy.RECOMPUTE
                        : ResultPolicy.RECORD,
                idempotency,
                Optional.empty(),
                recovery,
                Optional.empty(),
                Optional.empty(),
                RiskLevel.MEDIUM,
                Optional.empty(),
                Optional.empty(),
                Duration.ofSeconds(30));
    }
}
