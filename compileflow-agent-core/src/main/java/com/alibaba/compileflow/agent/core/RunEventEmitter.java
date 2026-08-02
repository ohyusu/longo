package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.event.EventCode;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/** Serializes event identities and sequence assignment across callback threads. */
final class RunEventEmitter {

    private static final long MIN_REPLAY_CHARACTERS = 65_536;
    private static final long TERMINAL_RESERVE_CHARACTERS = 4_096;
    private static final long EVENT_ENVELOPE_CHARACTERS = 1_024;

    private final RunId runId;
    private final Clock clock;
    private final AgentIdGenerator ids;
    private final ReplayEventPublisher<AgentEvent> publisher;
    private final int maxEvents;
    private final long maxReplayCharacters;
    private final AtomicLong sequence = new AtomicLong();
    private long replayCharacters;

    RunEventEmitter(
            RunId runId,
            Clock clock,
            AgentIdGenerator ids,
            ReplayEventPublisher<AgentEvent> publisher,
            int maxEvents,
            long maxOutputCharacters) {
        this.runId = Objects.requireNonNull(runId, "runId");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        if (maxEvents < 8) {
            throw new IllegalArgumentException("maxEvents must be at least 8");
        }
        this.maxEvents = maxEvents;
        if (maxOutputCharacters < 1) {
            throw new IllegalArgumentException(
                    "maxOutputCharacters must be positive");
        }
        this.maxReplayCharacters = Math.max(
                MIN_REPLAY_CHARACTERS, maxOutputCharacters);
    }

    synchronized AgentEvent emit(
            EventCode code,
            TurnId turnId,
            ToolCallId callId,
            Map<String, String> attributes) {
        if (sequence.get() >= maxEvents - 1L) {
            throw new RunStop(
                    com.alibaba.compileflow.agent.api.runtime.RunTermination.BUDGET_EXHAUSTED,
                    "budget.events",
                    "Run event budget was exhausted");
        }
        reserveReplayCharacters(attributes, true);
        return append(code, turnId, callId, attributes);
    }

    synchronized AgentEvent emitTerminal(
            EventCode code, Map<String, String> attributes) {
        if (sequence.get() >= maxEvents) {
            throw new IllegalStateException(
                    "Terminal event slot was already consumed");
        }
        reserveReplayCharacters(attributes, false);
        return append(code, null, null, attributes);
    }

    private void reserveReplayCharacters(
            Map<String, String> attributes, boolean reserveTerminal) {
        long eventCharacters = EVENT_ENVELOPE_CHARACTERS;
        try {
            for (Map.Entry<String, String> entry : attributes.entrySet()) {
                eventCharacters = Math.addExact(
                        eventCharacters,
                        Math.addExact(
                                entry.getKey().length(),
                                entry.getValue().length()));
            }
            long projected = Math.addExact(
                    replayCharacters, eventCharacters);
            long limit = reserveTerminal
                    ? maxReplayCharacters - TERMINAL_RESERVE_CHARACTERS
                    : maxReplayCharacters;
            if (projected > limit) {
                if (!reserveTerminal) {
                    throw new IllegalStateException(
                            "Reserved terminal event exceeded its replay budget");
                }
                throw new RunStop(
                        com.alibaba.compileflow.agent.api.runtime.RunTermination.BUDGET_EXHAUSTED,
                        "budget.events",
                        "Run event replay budget was exhausted");
            }
            replayCharacters = projected;
        } catch (ArithmeticException overflow) {
            if (!reserveTerminal) {
                throw new IllegalStateException(
                        "Terminal event replay accounting overflowed", overflow);
            }
            throw new RunStop(
                    com.alibaba.compileflow.agent.api.runtime.RunTermination.BUDGET_EXHAUSTED,
                    "budget.events",
                    "Run event replay budget was exhausted");
        }
    }

    private AgentEvent append(
            EventCode code,
            TurnId turnId,
            ToolCallId callId,
            Map<String, String> attributes) {
        AgentEvent event = new AgentEvent(
                ids.newEventId(),
                runId,
                sequence.incrementAndGet(),
                clock.instant(),
                code,
                Optional.ofNullable(turnId),
                Optional.ofNullable(callId),
                attributes);
        publisher.submit(event);
        return event;
    }

    AgentEvent emit(EventCode code, Map<String, String> attributes) {
        return emit(code, null, null, attributes);
    }
}
