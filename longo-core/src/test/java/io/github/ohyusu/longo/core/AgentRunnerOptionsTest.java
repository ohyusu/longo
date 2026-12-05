package io.github.ohyusu.longo.core;

import java.util.Set;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.admission.FinalizationGate;
import io.github.ohyusu.longo.api.admission.ToolAdmissionGate;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentRunnerOptionsTest {
    @Test
    void copiedOptionsPreserveBindingsAndCanReplaceOneValue() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-02T00:00:00Z"), ZoneOffset.UTC);
        Executor executor = Runnable::run;
        ToolAdmissionGate toolGate = context -> CompletableFuture.completedFuture(AdmissionDecision.accept());
        FinalizationGate finalGate = context -> CompletableFuture.completedFuture(FinalizationDecision.accept());
        AgentRunnerOptions original = AgentRunnerOptions
            .builder()
            .clock(clock)
            .executor(executor)
            .maxConcurrentRuns(7)
            .maxToolConcurrency(2)
            .parallelReadOnlyTools(Set.of("readOne", "readTwo"))
            .toolAdmissionGate(toolGate)
            .finalizationGate(finalGate)
            .build();

        AgentRunnerOptions copy = original.toBuilder().maxToolConcurrency(3).build();

        assertThat(copy.clock()).isSameAs(clock);
        assertThat(copy.executor()).containsSame(executor);
        assertThat(copy.idGenerator()).isSameAs(original.idGenerator());
        assertThat(copy.toolAdmissionGate()).containsSame(toolGate);
        assertThat(copy.finalizationGate()).containsSame(finalGate);
        assertThat(copy.maxConcurrentRuns()).isEqualTo(7);
        assertThat(original.maxToolConcurrency()).isEqualTo(2);
        assertThat(copy.maxToolConcurrency()).isEqualTo(3);
        assertThat(copy.parallelReadOnlyTools()).containsExactlyInAnyOrder("readOne", "readTwo");
    }

    @Test
    void concurrencyLimitsRejectUnsafeConfiguration() {
        assertThatThrownBy(() -> AgentRunnerOptions.builder().maxConcurrentRuns(0).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("maxConcurrentRuns must be in [1, 4096]");
        assertThatThrownBy(() -> AgentRunnerOptions.builder().maxConcurrentRuns(4_097).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("maxConcurrentRuns must be in [1, 4096]");
        assertThatThrownBy(() -> AgentRunnerOptions.builder().maxToolConcurrency(1_025).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("maxToolConcurrency must be in [1, 1024]");
    }
}
