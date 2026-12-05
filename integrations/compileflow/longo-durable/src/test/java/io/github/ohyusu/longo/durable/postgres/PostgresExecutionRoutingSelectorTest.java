package io.github.ohyusu.longo.durable.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.durable.spi.store.ExecutionRequirementRef;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Current native selector contract; untagged admission never widens into registered work. */
class PostgresExecutionRoutingSelectorTest {
    private static final ExecutionRequirementRef REGISTERED = new ExecutionRequirementRef("a".repeat(64));

    @Test
    void untaggedRoutingMatchesOnlyWorkWithoutAnOriginalRequirement() {
        var selector = PostgresExecutionRouting.untagged().selector();
        assertThat(selector.matches(Optional.empty())).isTrue();
        assertThat(selector.matches(Optional.of(REGISTERED))).isFalse();
        assertThat(selector.isNone()).isFalse();
    }

    @Test
    void assemblyOwnsClaimSelectionWithoutDiscardingCustomizedWorkerSettings() {
        DurableStore store = (DurableStore) Proxy.newProxyInstance(DurableStore.class.getClassLoader(),
                new Class<?>[] {DurableStore.class}, (proxy, method, args) -> {
                    throw new AssertionError("Configuring a worker must not access its Store");
                });
        var customized = new DurableProcessEngineConfig.Worker(false, "custom-worker", Duration.ofSeconds(37),
                Duration.ofMillis(125), Duration.ofSeconds(3), 317, 13, 2, 3, 4);
        var builder = DurableProcessEngineConfig.builder(store).worker(customized);
        var routing = PostgresExecutionRouting.registered(Map.of());
        routing.configureWorker(builder);
        var configured = builder.build().getWorker();
        assertThat(configured.claimSelector().isNone()).isTrue();
        assertThat(configured.withClaimSelector(customized.claimSelector())).isEqualTo(customized);
        assertThat(configured.claimSelector().matches(Optional.empty())).isFalse();
    }

    @Test
    void anEmptyRegistrationCannotFallBackToUntaggedWork() {
        var selector = PostgresExecutionRouting.registered(Map.of()).selector();
        assertThat(selector.isNone()).isTrue();
        assertThat(selector.matches(Optional.empty())).isFalse();
        assertThat(selector.matches(Optional.of(REGISTERED))).isFalse();
    }
}
