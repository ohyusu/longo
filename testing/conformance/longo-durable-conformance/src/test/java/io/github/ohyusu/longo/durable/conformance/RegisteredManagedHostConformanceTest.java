package io.github.ohyusu.longo.durable.conformance;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Real PostgreSQL/HTTP first-party Host assembly. The qualification registry is explicitly test-only.
 */
@Execution(ExecutionMode.SAME_THREAD)
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_REGISTERED_TEST_URL", matches = ".+")
class RegisteredManagedHostConformanceTest {
    @Test
    void registeredHostCreatesReadsApprovesAndCommitsOneOriginalRefund() throws Exception {
        new ManagedV2ConsumerConformanceTest().runRegisteredHostScenario(false);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_REGISTERED_CONFIGURED_TEST_URL", matches = ".+")
    void configuredRegisteredHostRetainsItsOriginalConfigurationInTheSameGrammar() throws Exception {
        new ManagedV2ConsumerConformanceTest().runRegisteredHostScenario(true);
    }
}
