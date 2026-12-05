package io.github.ohyusu.longo.durable.effect;

import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.concurrent.CompletionStage;

/**
 * Exact asynchronous adapter used by the Durable Agent Provider Effect.
 */
@FunctionalInterface
public interface DurableModelExecutor {
    /**
     * Executes one Provider attempt. Retry-capable implementations must pass
     * the stable Effect identity from {@code attempt} to the external Provider
     * as its idempotency key.
     *
     * @param request exact frozen Provider request
     * @param context Agent call identity, deadline and cancellation facts
     * @param attempt stable Effect attempt identity and deadline
     * @return asynchronous authoritative Provider response
     */
    CompletionStage<ModelResponse> execute(ModelRequest request, ModelCallContext context, DurableEffectContext attempt);
    /**
     * Executes with an optional observation capability. A three-argument
     * implementation explicitly supports authoritative responses only; it need
     * not synthesize a stream. Streaming adapters override this overload.
     * The Runtime supplies a bounded, failure-isolated sink and closes it when
     * its await scope ends. No delta grants dispatch or recovery authority.
     *
     * @param request exact frozen Provider request
     * @param context original logical Model context
     * @param attempt original Effect identity and deadline
     * @param progress transient observations, never executable results
     * @return the same authoritative completion contract as the response-only adapter
     */
    default CompletionStage<ModelResponse> execute(ModelRequest request, ModelCallContext context,
            DurableEffectContext attempt, Consumer<ModelStreamEvent> progress) {
        Objects.requireNonNull(progress, "progress");
        return execute(request, context, attempt);
    }

    /**
     * Preserves the pinned AgentModel's existing streaming capability.
     *
     * @param model exact executable model
     * @return adapter forwarding the original request, context and observations
     */
    static DurableModelExecutor fromModel(AgentModel model) {
        AgentModel exact = Objects.requireNonNull(model, "model");
        return new DurableModelExecutor() {
            @Override public CompletionStage<ModelResponse> execute(ModelRequest request, ModelCallContext context,
                    DurableEffectContext attempt) {
                return execute(request, context, attempt, ignored -> {});
            }

            @Override public CompletionStage<ModelResponse> execute(ModelRequest request, ModelCallContext context,
                    DurableEffectContext attempt, Consumer<ModelStreamEvent> progress) {
                Objects.requireNonNull(attempt, "attempt");
                return exact.generate(request, context, Objects.requireNonNull(progress, "progress"));
            }
        };
    }

}
