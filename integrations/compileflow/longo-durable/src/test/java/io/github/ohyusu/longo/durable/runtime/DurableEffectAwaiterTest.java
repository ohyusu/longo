package io.github.ohyusu.longo.durable.runtime;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class DurableEffectAwaiterTest {
    @ParameterizedTest
    @EnumSource(ModelFailureKind.class)
    void providerFailureRetainsItsEvidenceAcrossAsyncWrappers(ModelFailureKind kind) {
        var original = new ModelExecutionException(kind, "provider.observed", "Provider classified the outcome",
                null, Optional.of("response-1"), Optional.empty(), ModelUsage.tokens(7, 3));
        var awaiter = new DurableEffectAwaiter(Clock.systemUTC());
        List<Throwable> wrappers = List.of(original, new CompletionException(original),
                new ExecutionException(original),
                new CompletionException(new ExecutionException(new CompletionException(original))));
        for (Throwable failure : wrappers) {
            var stage = CompletableFuture.<ModelResponse>failedFuture(failure);
            assertSame(original, assertThrows(ModelExecutionException.class,
                    () -> awaiter.awaitProvider(stage, Instant.MAX)));
        }
    }
}
