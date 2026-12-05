package io.github.ohyusu.longo.testkit;

import java.util.Collections;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * Deterministic provider with an explicit sequence of responses or failures.
 */
public final class ScriptedModel implements AgentModel {
    private final String id;
    private final ModelCapabilities capabilities;
    private final Queue<Step> steps = new ConcurrentLinkedQueue<>();
    private final List<ModelRequest> requests = Collections.synchronizedList(new ArrayList<>());

    /**
     * Creates a tool-capable deterministic model.
     *
     * @param id stable test model identity
     */
    public ScriptedModel(String id) {
        this(id, ModelCapabilities.toolCallingModel());
    }

    /**
     * @param id stable test model identity
     * @param capabilities exact capabilities exposed to the runtime
     */
    public ScriptedModel(String id, ModelCapabilities capabilities) {
        this.id = ApiValues.requireText(id, "id", 256);
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
    }

    /**
     * @param response terminal response for the next call
     * @return this scripted model
     */
    public ScriptedModel enqueue(ModelResponse response) {
        steps.add(Step.response(response, List.of()));
        return this;
    }

    /**
     * @param response terminal response for the next call
     * @param events observations emitted before that response completes
     * @return this scripted model
     */
    public ScriptedModel enqueue(ModelResponse response, List<ModelStreamEvent> events) {
        steps.add(Step.response(response, events));
        return this;
    }

    /**
     * @param failure failure returned by the next call
     * @return this scripted model
     */
    public ScriptedModel enqueueFailure(RuntimeException failure) {
        steps.add(Step.failure(failure));
        return this;
    }

    /**
     * @return immutable snapshot of requests received in call order
     */
    public List<ModelRequest> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    /**
     * @return number of scripted outcomes not yet consumed
     */
    public int remainingSteps() {
        return steps.size();
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public ModelCapabilities capabilities() {
        return capabilities;
    }

    @Override
    public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(eventSink, "eventSink");
        requests.add(request);
        Step step = steps.poll();
        if (step == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("ScriptedModel has no response for turn " + context.turnId()));
        }
        if (step.failure != null) {
            return CompletableFuture.failedFuture(step.failure);
        }
        step.events.forEach(eventSink);
        return CompletableFuture.completedFuture(step.response);
    }

    private static final class Step {
        private final ModelResponse response;
        private final List<ModelStreamEvent> events;
        private final RuntimeException failure;

        private Step(ModelResponse response, List<ModelStreamEvent> events, RuntimeException failure) {
            this.response = response;
            this.events = events;
            this.failure = failure;
        }

        private static Step response(ModelResponse response, List<ModelStreamEvent> events) {
            return new Step(Objects.requireNonNull(response, "response"), List.copyOf(events), null);
        }

        private static Step failure(RuntimeException failure) {
            return new Step(null, List.of(), Objects.requireNonNull(failure, "failure"));
        }
    }
}
