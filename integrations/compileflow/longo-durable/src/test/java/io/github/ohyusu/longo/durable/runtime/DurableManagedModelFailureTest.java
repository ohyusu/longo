package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DurableManagedModelFailureTest {
    @Test void aLegacyProviderCannotGrantItsErrorCodeBudgetAuthority() {
        for (String code : Set.of("budget.cost", "budget.usage-unreported", "model.call-cancelled", "provider.failed")) {
            assertEquals(RunTermination.MODEL_FAILURE, DurableAgentActionBridge.knownModelTermination(false, code));
        }
    }

    @Test void originalManagedBudgetAndUsageFailuresKeepTheirPublicStopSemantics() {
        for (String code : Set.of("budget.provider-turns", "budget.duration", "budget.cost", "budget.input-tokens",
                "budget.output-tokens", "budget.output-characters", "budget.usage-overflow", "budget.physical-attempts")) {
            assertEquals(RunTermination.LIMIT_REACHED, DurableAgentActionBridge.knownModelTermination(true, code));
        }
        for (String code : Set.of("budget.usage-unreported", "budget.tokens-unreported")) {
            assertEquals(RunTermination.LIMIT_UNVERIFIABLE, DurableAgentActionBridge.knownModelTermination(true, code));
        }
        assertEquals(RunTermination.MODEL_FAILURE, DurableAgentActionBridge.knownModelTermination(true, "provider.failed"));
        assertEquals(RunTermination.MODEL_FAILURE, DurableAgentActionBridge.knownModelTermination(true, "budget.unrecognized"));
    }
}
