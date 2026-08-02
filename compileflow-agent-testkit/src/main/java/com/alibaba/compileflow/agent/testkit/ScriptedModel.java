package com.alibaba.compileflow.agent.testkit;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/** Deterministic provider with an explicit sequence of responses or failures. */
public final class ScriptedModel implements AgentModel {

    private final String id;
    private final ModelCapabilities capabilities;
    private final Queue<Step> steps = new ConcurrentLinkedQueue<>();
    private final List<ModelRequest> requests =
            java.util.Collections.synchronizedList(new ArrayList<>());

    public ScriptedModel(String id) {
        this(id, ModelCapabilities.toolCallingModel());
    }

    public ScriptedModel(String id, ModelCapabilities capabilities) {
        this.id = AgentApiValues.requireText(id, "id", 256);
        this.capabilities = Objects.requireNonNull(
                capabilities, "capabilities");
    }

    public ScriptedModel enqueue(ModelResponse response) {
        steps.add(Step.response(response, List.of()));
        return this;
    }

    public ScriptedModel enqueue(
            ModelResponse response, List<ModelStreamEvent> events) {
        steps.add(Step.response(response, events));
        return this;
    }

    public ScriptedModel enqueueFailure(RuntimeException failure) {
        steps.add(Step.failure(failure));
        return this;
    }

    public List<ModelRequest> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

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
    public CompletionStage<ModelResponse> generate(
            ModelRequest request,
            ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(eventSink, "eventSink");
        requests.add(request);
        Step step = steps.poll();
        if (step == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException(
                            "ScriptedModel has no response for turn "
                                    + context.turnId()));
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

        private Step(
                ModelResponse response,
                List<ModelStreamEvent> events,
                RuntimeException failure) {
            this.response = response;
            this.events = events;
            this.failure = failure;
        }

        private static Step response(
                ModelResponse response, List<ModelStreamEvent> events) {
            return new Step(
                    Objects.requireNonNull(response, "response"),
                    List.copyOf(events),
                    null);
        }

        private static Step failure(RuntimeException failure) {
            return new Step(null, List.of(),
                    Objects.requireNonNull(failure, "failure"));
        }
    }
}
