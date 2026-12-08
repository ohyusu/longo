package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.core.interpreter.RunModelCallScope;
import io.github.ohyusu.longo.core.interpreter.RunStepAuthority;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetryModel;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * One Product task's fixed-model automatic-summary capability.
 *
 * The Host explicitly supplies source authority and binds the original Run once.
 * This object owns no budget, usage aggregate, executor, or model lifetime.
 */
public final class ProductCompactionModel implements AgentModel {
    private final AgentModel delegate;
    private final RunStepAuthority authority;
    private volatile RunModelCallScope scope;

    public ProductCompactionModel(AgentModel delegate, RunStepAuthority authority) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.authority = Objects.requireNonNull(authority, "authority");
    }

    /**
     * Binds the one original Run before its first Harness materialization.
     * A second bind is rejected, including a replay of the same scope.
     */
    public synchronized void bind(RunModelCallScope original) {
        Objects.requireNonNull(original, "original");
        if (scope != null) {
            throw new IllegalStateException("Automatic summary model is already bound to an original Run");
        }
        scope = original;
    }

    @Override
    public String id() {
        return delegate.id();
    }

    @Override
    public Optional<String> executionScope() {
        return delegate.executionScope();
    }

    @Override
    public ModelCapabilities capabilities() {
        return delegate.capabilities();
    }

    @Override
    public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(eventSink, "eventSink");
        RunModelCallScope original = scope;
        RunModelCallScope.Call call;
        try {
            if (original == null) {
                throw new IllegalStateException("Automatic summary model has no original Run binding");
            }
            if (!context.runId().equals(original.runId())
                    || !context.deadline().equals(original.deadline())
                    || context.runLimits() != original.limits()
                    || context.singlePhysicalAttempt()) {
                throw new IllegalArgumentException("Automatic summary invocation differs from its original Run");
            }
            if (!"conversation-compaction".equals(request.options().get(ProductProviderTelemetryModel.PURPOSE_OPTION))
                    || !request.tools().isEmpty() || request.outputSchema().isPresent()) {
                throw new IllegalArgumentException("Automatic summary capability only accepts tool-free summary requests");
            }
            context.cancellationToken().throwIfCancellationRequested();
            call = original.submit(context.turnId(), delegate, request, context.promptCacheScope(), authority, eventSink);
        } catch (RuntimeException rejected) {
            return CompletableFuture.failedFuture(rejected);
        }

        // Call.result() is deliberately detached. The Product owns only this call,
        // so cancelling its summary view must invoke Call.cancel, never revoke the Run.
        AtomicBoolean selected = new AtomicBoolean();
        CompletableFuture<ModelResponse> owned = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (!selected.compareAndSet(false, true)) {
                    return isCancelled();
                }
                try {
                    call.cancel("Product automatic summary was cancelled");
                } finally {
                    super.cancel(mayInterruptIfRunning);
                }
                return true;
            }
        };
        call.result().whenComplete((response, failure) -> {
            if (!selected.compareAndSet(false, true)) {
                return;
            }
            if (failure == null) {
                try {
                    call.requireAdoption();
                    owned.complete(response);
                } catch (RuntimeException rejected) {
                    owned.completeExceptionally(rejected);
                }
            } else {
                Throwable exact = failure;
                while (exact instanceof CompletionException && exact.getCause() != null) {
                    exact = exact.getCause();
                }
                owned.completeExceptionally(exact);
            }
        });
        return owned;
    }
}
