package io.github.ohyusu.longo.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ReadPublicationRecoveryTest {
    private static final Duration DELAY = Duration.ofMillis(10), WINDOW = Duration.ofSeconds(10);

    @Test
    void oneDeclaredReadAttemptUsesManualWithoutInventingAutomaticRetry() {
        assertThatCode(() -> PublishedRelease.validateReadRecovery(declared("1"), EffectRecoveryPlan.manual()))
            .doesNotThrowAnyException();
    }

    @Test
    void boundedReadRetriesMatchTheDeclaredCount() {
        assertThatCode(() -> PublishedRelease.validateReadRecovery(declared("3"),
                EffectRecoveryPlan.retry(3, DELAY, WINDOW)))
            .doesNotThrowAnyException();
        assertThatThrownBy(() -> PublishedRelease.validateReadRecovery(declared("3"),
                EffectRecoveryPlan.retry(4, DELAY, WINDOW)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PublishedRelease.validateReadRecovery(declared("3"), EffectRecoveryPlan.manual()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readReconciliationCannotBeAdvertisedAsANewReadObservation() {
        assertThatThrownBy(() -> PublishedRelease.validateReadRecovery(declared("1"),
                EffectRecoveryPlan.reconcile(1, 2, DELAY, WINDOW)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oversizedDeclaredAttemptCountCannotNarrowIntoAnExecutableCount() {
        assertThatThrownBy(() -> PublishedRelease.validateReadRecovery(declared("4294967297"),
                EffectRecoveryPlan.manual()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static JsonNode declared(String attempts) {
        return JsonMapper
            .builder()
            .build()
            .valueToTree(Map.of("kind", "RETRY_READ_OBSERVATION", "maxAttempts", attempts, "replaySemantics",
                    "NEW_OBSERVATION_RETAIN_ADOPTED_BYTES"));
    }
}
