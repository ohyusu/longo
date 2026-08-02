package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.core.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalAgentRunnerOptionsTest {

    @Test
    void copiedOptionsPreserveBindingsAndCanReplaceOneValue() {
        Clock clock = Clock.fixed(
                Instant.parse("2026-08-02T00:00:00Z"), ZoneOffset.UTC);
        Executor executor = Runnable::run;
        Executor toolExecutor = command -> new Thread(command).start();
        InMemorySessionStore sessions = new InMemorySessionStore();
        LocalAgentRunnerOptions original = LocalAgentRunnerOptions.builder()
                .clock(clock)
                .executor(executor)
                .toolExecutor(toolExecutor)
                .maxConcurrentRuns(7)
                .maxToolConcurrency(2)
                .sessionStore(sessions)
                .grantedCapabilities(Set.of("orders.read"))
                .build();

        LocalAgentRunnerOptions copy = original.toBuilder()
                .maxToolConcurrency(3)
                .build();

        assertThat(copy.clock()).isSameAs(clock);
        assertThat(copy.executor()).containsSame(executor);
        assertThat(copy.toolExecutor()).containsSame(toolExecutor);
        assertThat(copy.sessionStore()).containsSame(sessions);
        assertThat(copy.idGenerator()).isSameAs(original.idGenerator());
        assertThat(copy.toolPolicy()).isSameAs(original.toolPolicy());
        assertThat(copy.approvalProvider())
                .isSameAs(original.approvalProvider());
        assertThat(copy.grantedCapabilities()).containsExactly("orders.read");
        assertThat(copy.maxConcurrentRuns()).isEqualTo(7);
        assertThat(original.maxToolConcurrency()).isEqualTo(2);
        assertThat(copy.maxToolConcurrency()).isEqualTo(3);
    }

    @Test
    void concurrencyLimitsRejectUnsafeConfiguration() {
        assertThatThrownBy(() -> LocalAgentRunnerOptions.builder()
                .maxConcurrentRuns(0)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxConcurrentRuns must be in [1, 4096]");
        assertThatThrownBy(() -> LocalAgentRunnerOptions.builder()
                .maxConcurrentRuns(4_097)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxConcurrentRuns must be in [1, 4096]");
        assertThatThrownBy(() -> LocalAgentRunnerOptions.builder()
                .maxToolConcurrency(1_025)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxToolConcurrency must be in [1, 1024]");
    }

    @Test
    void capabilityGrantsHaveAHardCollectionLimit() {
        Set<String> capabilities = IntStream.range(0, 4_097)
                .mapToObj(index -> "capability." + index)
                .collect(Collectors.toSet());

        assertThatThrownBy(() -> LocalAgentRunnerOptions.builder()
                .grantedCapabilities(capabilities)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("grantedCapabilities");
    }
}
