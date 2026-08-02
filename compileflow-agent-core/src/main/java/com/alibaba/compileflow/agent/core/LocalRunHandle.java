package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.event.AgentEventCodes;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.api.runtime.AgentRunHandle;
import com.alibaba.compileflow.agent.api.runtime.AgentRunState;
import com.alibaba.compileflow.agent.api.runtime.ControlResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Thread-safe local run handle and persistent-command analogue. */
final class LocalRunHandle implements AgentRunHandle {

    private final RunId id;
    private final ReplayEventPublisher<AgentEvent> publisher;
    private final RunEventEmitter events;
    private final AtomicReference<AgentRunState> state =
            new AtomicReference<>(AgentRunState.CREATED);
    private final CompletableFuture<AgentResult> result =
            new CompletableFuture<>();
    private final ConcurrentLinkedQueue<AgentMessage> steering =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<AgentMessage> followUps =
            new ConcurrentLinkedQueue<>();
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final CompletableFuture<Void> cancellationSignal =
            new CompletableFuture<>();
    private final AtomicReference<String> abortReason =
            new AtomicReference<>("Agent run was aborted");
    private final Object controlLock = new Object();
    private boolean acceptingControls = true;

    LocalRunHandle(
            RunId id,
            ReplayEventPublisher<AgentEvent> publisher,
            RunEventEmitter events) {
        this.id = Objects.requireNonNull(id, "id");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.events = Objects.requireNonNull(events, "events");
    }

    @Override
    public RunId id() {
        return id;
    }

    @Override
    public AgentRunState state() {
        return state.get();
    }

    @Override
    public Flow.Publisher<AgentEvent> events() {
        return publisher;
    }

    @Override
    public CompletionStage<ControlResult> steer(AgentMessage message) {
        return enqueue(
                message,
                steering,
                AgentEventCodes.STEERING_ACCEPTED,
                "Steering input queued for the next safe turn boundary");
    }

    @Override
    public CompletionStage<ControlResult> followUp(AgentMessage message) {
        return enqueue(
                message,
                followUps,
                AgentEventCodes.FOLLOW_UP_ACCEPTED,
                "Follow-up input queued after the current answer");
    }

    private CompletionStage<ControlResult> enqueue(
            AgentMessage message,
            ConcurrentLinkedQueue<AgentMessage> queue,
            com.alibaba.compileflow.agent.api.event.EventCode eventCode,
            String reason) {
        Objects.requireNonNull(message, "message");
        if (message.role() != MessageRole.USER) {
            return CompletableFuture.completedFuture(
                    ControlResult.rejected(
                            "Control messages must have USER role"));
        }
        synchronized (controlLock) {
            if (!acceptingControls || state.get().terminal()
                    || cancellationRequested.get()) {
                return CompletableFuture.completedFuture(
                        ControlResult.rejected(
                                "Agent run is already terminating"));
            }
            // Publish the acknowledgement before making the command visible
            // to the loop. This makes accepted commands linearizable with the
            // final-answer gate and prevents an accepted-but-stranded input.
            try {
                events.emit(
                        eventCode,
                        Map.of("messageId", message.id().value()));
            } catch (RunStop eventBudgetExhausted) {
                return CompletableFuture.completedFuture(
                        ControlResult.rejected(
                                "Control event budget is exhausted"));
            }
            queue.add(message);
        }
        return CompletableFuture.completedFuture(ControlResult.accepted(reason));
    }

    @Override
    public CompletionStage<ControlResult> abort(String reason) {
        String normalized = AgentApiValues.requireText(reason, "reason", 512);
        synchronized (controlLock) {
            if (!acceptingControls || state.get().terminal()) {
                return CompletableFuture.completedFuture(
                        ControlResult.rejected(
                                "Agent run is already terminal"));
            }
            if (cancellationRequested.get()) {
                return CompletableFuture.completedFuture(
                        ControlResult.accepted(
                                "Abort was already requested"));
            }
            abortReason.set(normalized);
            // The acknowledgement must precede the cancellation wake-up;
            // otherwise the worker can seal the publisher first.
            try {
                events.emit(
                        AgentEventCodes.ABORT_ACCEPTED,
                        Map.of("requested", "true"));
            } catch (RunStop eventBudgetExhausted) {
                // Cancellation is a safety control and must remain available
                // even when observability has consumed its bounded allowance.
                // The terminal cancellation event remains the authoritative
                // visible fact because RunEventEmitter reserves that slot.
            }
            cancellationRequested.set(true);
            cancellationSignal.complete(null);
        }
        return CompletableFuture.completedFuture(
                ControlResult.accepted("Abort accepted"));
    }

    void state(AgentRunState next) {
        AgentRunState validated = Objects.requireNonNull(next, "next");
        if (validated.terminal()) {
            throw new IllegalArgumentException(
                    "Use beginTerminal for terminal state transitions");
        }
        synchronized (controlLock) {
            if (!acceptingControls || state.get().terminal()) {
                return;
            }
            state.set(validated);
        }
    }

    void beginTerminal(AgentRunState next) {
        AgentRunState validated = Objects.requireNonNull(next, "next");
        if (!validated.terminal()) {
            throw new IllegalArgumentException(
                    "Terminal transition requires a terminal state");
        }
        synchronized (controlLock) {
            acceptingControls = false;
            state.set(validated);
        }
    }

    boolean cancellationRequested() {
        return cancellationRequested.get();
    }

    CompletionStage<Void> cancellationSignal() {
        return cancellationSignal;
    }

    String abortReason() {
        return abortReason.get();
    }

    List<AgentMessage> drainSteering() {
        synchronized (controlLock) {
            return drain(steering);
        }
    }

    /**
     * Atomically selects steering, then follow-up, or closes the command gate.
     * Once an empty list is returned no later control command can be accepted.
     */
    List<AgentMessage> drainCompletionInputs() {
        synchronized (controlLock) {
            if (cancellationRequested.get()) {
                throw new com.alibaba.compileflow.agent.api.runtime.AgentCancellationException(
                        abortReason.get());
            }
            List<AgentMessage> boundarySteering = drain(steering);
            if (!boundarySteering.isEmpty()) {
                return boundarySteering;
            }
            List<AgentMessage> boundaryFollowUps = drain(followUps);
            if (!boundaryFollowUps.isEmpty()) {
                return boundaryFollowUps;
            }
            acceptingControls = false;
            return List.of();
        }
    }

    private static List<AgentMessage> drain(
            ConcurrentLinkedQueue<AgentMessage> queue) {
        List<AgentMessage> drained = new ArrayList<>();
        AgentMessage message;
        while ((message = queue.poll()) != null) {
            drained.add(message);
        }
        return drained;
    }

    RunEventEmitter eventEmitter() {
        return events;
    }

    void finish(AgentResult terminalResult) {
        if (!state.get().terminal()) {
            throw new IllegalStateException(
                    "A run result requires a terminal state");
        }
        publisher.complete();
        result.complete(terminalResult);
    }

    void failPublisher(Throwable failure) {
        result.completeExceptionally(failure);
        publisher.fail(failure);
    }

    @Override
    public CompletionStage<AgentResult> result() {
        return result;
    }
}
