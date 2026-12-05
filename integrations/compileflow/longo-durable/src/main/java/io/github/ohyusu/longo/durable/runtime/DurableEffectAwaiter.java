package io.github.ohyusu.longo.durable.runtime;

import java.util.Optional;
import java.util.concurrent.CompletionStage;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Waits for the original Durable Effect result and preserves each boundary's failure classification.
 * Waiting does not cancel, redispatch, or reconcile an operation whose outcome is unknown.
 */
final class DurableEffectAwaiter {
    private final Clock clock;

    DurableEffectAwaiter(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    HarnessStepSnapshot awaitMaterialization(CompletionStage<HarnessStepSnapshot> stage,
            Instant deadline) {
        try {
            return awaitRaw(stage, deadline);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("Harness materialization timed out with an unknown outcome", timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Harness materialization was interrupted with an unknown outcome",
                    interrupted);
        } catch (ExecutionException failed) {
            Throwable cause = unwrap(failed.getCause());
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Harness materialization failed with an unknown outcome", cause);
        }
    }

    ModelResponse awaitProvider(CompletionStage<ModelResponse> stage, Instant deadline) {
        try {
            return awaitRaw(stage, deadline);
        } catch (TimeoutException timeout) {
            throw new ModelExecutionException(ModelFailureKind.UNKNOWN, "DURABLE_PROVIDER_TIMEOUT_OUTCOME_UNKNOWN",
                    "Provider deadline elapsed with an unknown outcome", timeout, Optional.empty());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ModelExecutionException(ModelFailureKind.UNKNOWN, "DURABLE_PROVIDER_INTERRUPTED_OUTCOME_UNKNOWN",
                    "Provider wait was interrupted with an unknown outcome", interrupted, Optional.empty());
        } catch (ExecutionException failed) {
            Throwable cause = unwrap(failed.getCause());
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Provider failed", cause);
        }
    }

    FinalizationDecision awaitFinalization(CompletionStage<FinalizationDecision> stage,
            Instant deadline) {
        try {
            return awaitRaw(stage, deadline);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("Finalization Effect exceeded the Run deadline; its outcome is unknown",
                    timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Finalization Effect wait was interrupted; its outcome is unknown",
                    interrupted);
        } catch (ExecutionException failed) {
            Throwable cause = unwrap(failed.getCause());
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Finalization Effect failed; its outcome is unknown", cause);
        }
    }

    DurableToolAdmissionDecision awaitAdmission(
            CompletionStage<DurableToolAdmissionDecision> stage, Instant deadline) {
        try {
            return awaitRaw(stage, deadline);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("Tool-admission gate exceeded the Run deadline", timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Tool-admission wait was interrupted", interrupted);
        } catch (ExecutionException failed) {
            Throwable cause = unwrap(failed.getCause());
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Tool-admission gate failed", cause);
        }
    }

    private <T> T awaitRaw(CompletionStage<T> stage, Instant deadline)
            throws TimeoutException, InterruptedException, ExecutionException {
        Objects.requireNonNull(stage, "operation returned a null stage");
        if (deadline.equals(Instant.MAX)) {
            return Objects.requireNonNull(stage.toCompletableFuture().get(), "operation returned a null value");
        }
        long millis;
        try {
            millis = Math.max(1L, Duration.between(clock.instant(), deadline).toMillis());
        } catch (ArithmeticException overflow) {
            millis = Long.MAX_VALUE;
        }
        return Objects.requireNonNull(stage.toCompletableFuture().get(millis, TimeUnit.MILLISECONDS),
                "operation returned a null value");
    }

    static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

}
