package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.event.EventCode;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import java.time.Instant;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe live handle for one Agent loop run.
 *
 * <p>Control acceptance and terminal closure are linearized causal facts. The
 * two FIFO queues, their priority and the points where the interpreter drains
 * them are current mechanism/policy, not constitutional scheduling law.</p>
 */
final class AgentLoopRunHandle implements AgentRunHandle {
    private static final int CONTROL_PREVIEW_CODE_POINTS = 1_024;
    private static final String CONTROL_DISPLAY_PREVIEW_METADATA = "compileflow.runtime.control.display-preview";
    private final RunId id;
    private final ReplayEventPublisher<AgentEvent> publisher;
    private final RunEventEmitter events;
    private final RunControlInbox controlInbox;
    private final AtomicReference<AgentRunState> state = new AtomicReference<>(AgentRunState.CREATED);
    private final CompletableFuture<AgentResult> result = new CompletableFuture<>();
    private final CompletionStage<AgentResult> resultView = result.minimalCompletionStage();
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final CompletableFuture<Void> cancellationSignal = new CompletableFuture<>();
    private final AtomicReference<String> cancellationReason = new AtomicReference<>("Agent run was cancelled");
    private final Object controlLock = new Object();
    private boolean acceptingControls = true;
    private volatile RunModelCallScope modelCalls;

    void bindModelCalls(RunModelCallScope scope) {
        synchronized (controlLock) {
            if (modelCalls != null) throw new IllegalStateException("Run model scope already bound");
            modelCalls = Objects.requireNonNull(scope, "scope");
        }
    }

    RunModelCallScope modelCalls() { return Objects.requireNonNull(modelCalls, "Run model scope is not bound"); }

    AgentLoopRunHandle(RunId id, ReplayEventPublisher<AgentEvent> publisher, RunEventEmitter events,
            RunControlInbox controlInbox) {
        this.id = Objects.requireNonNull(id, "id");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.events = Objects.requireNonNull(events, "events");
        this.controlInbox = Objects.requireNonNull(controlInbox, "controlInbox");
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
        return enqueue(message, RunControlInbox.Placement.STEERING, AgentEventCodes.STEERING_ACCEPTED,
                "Steering input queued for the next safe turn boundary");
    }

    @Override
    public CompletionStage<ControlResult> followUp(AgentMessage message) {
        return enqueue(message, RunControlInbox.Placement.FOLLOW_UP, AgentEventCodes.FOLLOW_UP_ACCEPTED,
                "Follow-up input queued after the current answer");
    }

    private CompletionStage<ControlResult> enqueue(AgentMessage message, RunControlInbox.Placement placement,
            EventCode eventCode, String reason) {
        Objects.requireNonNull(message, "message");
        if (message.role() != MessageRole.USER) {
            return CompletableFuture.completedFuture(ControlResult.rejected("Control messages must have USER role"));
        }
        Map<String, String> attributes = controlAttributes(message);
        synchronized (controlLock) {
            if (!acceptingControls || state.get().terminal() || cancellationRequested.get()) {
                return CompletableFuture.completedFuture(ControlResult.rejected("Agent run is already terminating"));
            }
            try {
                controlInbox.offer(placement, message);
            } catch (RuntimeException rejected) {
                return CompletableFuture.completedFuture(ControlResult.rejected(
                        "Control inbox could not retain the input"));
            }
            // The event and offer remain inside the final-answer gate. A
            // durable Harness inbox may already retain the item here; it
            // cannot be claimed by this interpreter until this lock releases.
            events.emit(eventCode, attributes);
        }
        return CompletableFuture.completedFuture(ControlResult.accepted(reason));
    }

    @Override
    public CompletionStage<ControlResult> cancel(String reason) {
        String normalized = ApiValues.requireText(reason, "reason", 512);
        synchronized (controlLock) {
            if (!acceptingControls || state.get().terminal()) {
                return CompletableFuture.completedFuture(ControlResult.rejected("Agent run is already terminal"));
            }
            if (cancellationRequested.get()) {
                return CompletableFuture.completedFuture(ControlResult.accepted("Cancellation was already requested"));
            }
            cancellationReason.set(normalized);
            // The acknowledgement must precede the cancellation wake-up;
            // otherwise the worker can seal the publisher first.
            events.emit(AgentEventCodes.CANCEL_ACCEPTED, Map.of("requested", "true"));
            cancellationRequested.set(true);
            cancellationSignal.complete(null);
            controlInbox.wakeOrdinary();
        }
        RunModelCallScope scope = modelCalls;
        if (scope != null) scope.revoke(normalized);
        return CompletableFuture.completedFuture(ControlResult.accepted("Cancellation accepted"));
    }

    void state(AgentRunState next) {
        AgentRunState validated = Objects.requireNonNull(next, "next");
        if (validated.terminal()) {
            throw new IllegalArgumentException("Use beginTerminal for terminal state transitions");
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
            throw new IllegalArgumentException("Terminal transition requires a terminal state");
        }
        synchronized (controlLock) {
            acceptingControls = false;
            state.set(validated);
        }
        RunModelCallScope scope = modelCalls;
        if (scope != null) {
            if (validated != AgentRunState.COMPLETED) scope.revoke("run-terminated");
            scope.freeze();
        }
    }

    RunControlInbox.OrdinaryPermit acquireOrdinary(Instant deadline) throws InterruptedException {
        return controlInbox.acquireOrdinary(deadline, cancellationRequested::get);
    }

    boolean cancellationRequested() {
        return cancellationRequested.get();
    }

    CompletionStage<Void> cancellationSignal() {
        return cancellationSignal;
    }

    String cancellationReason() {
        return cancellationReason.get();
    }

    List<AgentMessage> drainSteering() {
        synchronized (controlLock) {
            return controlInbox.claim(RunControlInbox.Placement.STEERING);
        }
    }

    static Map<String, String> controlAttributes(AgentMessage message) {
        String text = message.metadata().get(CONTROL_DISPLAY_PREVIEW_METADATA);
        if (text == null) {
            StringBuilder preview = new StringBuilder();
            for (MessageContent part : message.content()) {
                String value = part instanceof MessageContent.Text item ? item.value() : "[resource]";
                // Retain one extra code point so truncation remains truthful without
                // concatenating every potentially large content part.
                int remaining = CONTROL_PREVIEW_CODE_POINTS + 1 - preview.codePointCount(0, preview.length());
                if (remaining <= 0) {
                    break;
                }
                int end = value.offsetByCodePoints(0, Math.min(remaining, value.codePointCount(0, value.length())));
                preview.append(value, 0, end);
            }
            text = preview.toString();
        }
        int codePoints = text.codePointCount(0, text.length());
        int end = codePoints <= CONTROL_PREVIEW_CODE_POINTS
                ? text.length()
                : text.offsetByCodePoints(0, CONTROL_PREVIEW_CODE_POINTS);
        return Map.of("messageId", message.id().value(), "preview", text.substring(0, end), "truncated",
                Boolean.toString(end < text.length()));
    }

    /**
     * Atomically selects steering, then follow-up, or closes the command gate.
     * Once an empty list is returned no later control command can be accepted.
     */
    DrainedControls drainCompletionInputs() {
        synchronized (controlLock) {
            if (cancellationRequested.get()) {
                throw new AgentCancellationException(cancellationReason.get());
            }
            List<AgentMessage> boundarySteering = controlInbox.claim(RunControlInbox.Placement.STEERING);
            if (!boundarySteering.isEmpty()) {
                return new DrainedControls(ControlPlacement.STEERING, boundarySteering);
            }
            List<AgentMessage> boundaryFollowUps = controlInbox.claim(RunControlInbox.Placement.FOLLOW_UP);
            if (!boundaryFollowUps.isEmpty()) {
                return new DrainedControls(ControlPlacement.FOLLOW_UP, boundaryFollowUps);
            }
            acceptingControls = false;
            return DrainedControls.empty();
        }
    }

    enum ControlPlacement {
        STEERING,
        FOLLOW_UP
    }

    record DrainedControls(ControlPlacement placement, List<AgentMessage> messages) {
        DrainedControls {
            placement = Objects.requireNonNull(placement, "placement");
            messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        }

        static DrainedControls empty() {
            return new DrainedControls(ControlPlacement.FOLLOW_UP, List.of());
        }

        boolean isEmpty() {
            return messages.isEmpty();
        }
    }

    void controlsConsumed(List<AgentMessage> messages) {
        controlInbox.markConsumed(messages);
    }

    void controlsTerminal(RunTermination termination) {
        controlInbox.settleRun(termination);
    }

    RunEventEmitter eventEmitter() {
        return events;
    }

    void finish(AgentResult terminalResult) {
        if (!state.get().terminal()) {
            throw new IllegalStateException("A run result requires a terminal state");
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
        return resultView;
    }
}
