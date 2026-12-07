package io.github.ohyusu.longo.code.execution;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CommandSettlementInterruptionsTest {
    @Test
    void completedPublicationStillRetainsAndRestoresAnExistingInterrupt() throws Exception {
        try {
            try (var interruptions = new CommandSettlementInterruptions()) {
                Thread.currentThread().interrupt();
                assertThat(interruptions.get(CompletableFuture.completedFuture("published"), 1, TimeUnit.SECONDS))
                    .isEqualTo("published");
                assertThat(interruptions.wasInterrupted()).isTrue();
                assertThat(Thread.currentThread().isInterrupted()).isFalse();
            }
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}
