package io.github.ohyusu.longo.harness.session;

import java.time.Instant;
import java.util.function.BooleanSupplier;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.interpreter.RunControlInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import java.util.List;
import java.util.Objects;

/**
 * Exact adapter from the reference interpreter mechanism to Harness truth.
 */
final class SessionRunControlInbox implements RunControlInbox {
    private final SessionId sessionId;
    private final RunId runId;
    private final SessionInputInbox inbox;
    private final SessionAgentRunner.LocalObserver observer;

    /**
     * Binds one Core run to one exact Harness Session inbox.
     */
    SessionRunControlInbox(SessionId sessionId, RunId runId, SessionInputInbox inbox) {
        this(sessionId, runId, inbox, new SessionAgentRunner.LocalObserver() {});
    }
    SessionRunControlInbox(SessionId sessionId, RunId runId, SessionInputInbox inbox, SessionAgentRunner.LocalObserver observer) {
        this.observer = Objects.requireNonNull(observer, "observer");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.runId = Objects.requireNonNull(runId, "runId");
        this.inbox = Objects.requireNonNull(inbox, "inbox");
    }

    @Override public OrdinaryPermit acquireOrdinary(Instant deadline, BooleanSupplier cancelled)
            throws InterruptedException { return observer.acquireOrdinary(deadline,cancelled); }
    @Override public void wakeOrdinary() { observer.wakeOrdinary(); }

    @Override
    public void offer(Placement placement, AgentMessage message) {
        inbox.offer(sessionId, runId, placement(placement), message);
    }

    @Override
    public List<AgentMessage> claim(Placement placement) {
        return inbox.claim(sessionId, runId, placement(placement));
    }

    @Override
    public void markConsumed(List<AgentMessage> messages) {
        inbox.markConsumed(sessionId, runId, messages);
    }

    @Override
    public void settleRun(RunTermination termination) {
        inbox.settleRun(sessionId, runId, termination);
    }

    private static SessionInputPlacement placement(Placement placement) {
        return switch (Objects.requireNonNull(placement, "placement")) {
            case STEERING -> SessionInputPlacement.STEERING;
            case FOLLOW_UP -> SessionInputPlacement.FOLLOW_UP;
        };
    }
}
