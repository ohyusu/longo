package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.core.ExecutionIdGenerator;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import java.util.List;
import io.github.ohyusu.longo.api.event.EventCode;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Serializes event identities and sequence assignment across callback threads.
 */
final class RunEventEmitter {
    private static final long MIN_REPLAY_CHARACTERS = 65_536;
    private static final long TERMINAL_RESERVE_CHARACTERS = 4_096;
    private static final long EVENT_ENVELOPE_CHARACTERS = 1_024;
    private final RunId runId;
    private final Clock clock;
    private final ExecutionIdGenerator ids;
    private final ReplayEventPublisher<AgentEvent> publisher;
    private final int maxReplayEvents;
    private final long maxReplayCharacters;
    private final int maxVolatileEvents;
    private final long maxVolatileCharacters;
    private final AtomicLong sequence = new AtomicLong();
    private long replayCharacters;
    private int volatileEvents;
    private long volatileCharacters;
    private boolean eventProjectionComplete = true;
    private boolean modelUsageEmitted;

    RunEventEmitter(RunId runId, Clock clock, ExecutionIdGenerator ids, ReplayEventPublisher<AgentEvent> publisher,
            int maxReplayEvents, long maxOutputCharacters) {
        this.runId = Objects.requireNonNull(runId, "runId");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        if (maxReplayEvents < 8) {
            throw new IllegalArgumentException("maxReplayEvents must be at least 8");
        }
        this.maxReplayEvents = maxReplayEvents;
        if (maxOutputCharacters < 1) {
            throw new IllegalArgumentException("maxOutputCharacters must be positive");
        }
        this.maxReplayCharacters = replayCharacterBudget(maxReplayEvents, maxOutputCharacters);
        this.maxVolatileEvents = maxReplayEvents / 4;
        this.maxVolatileCharacters = maxReplayCharacters / 4;
    }

    synchronized void emit(EventCode code, TurnId turnId, ToolCallId callId, Map<String, String> attributes) {
        if (sequence.get() >= maxReplayEvents - 1L || !reserveReplayCharacters(attributes, true)) {
            eventProjectionComplete = false;
            return;
        }
        append(code, turnId, callId, attributes);
    }

    /**
     * Emits disposable observation without allowing it to consume the budget
     * reserved for causal and settlement events. Dropping this event does not
     * make the authoritative projection incomplete.
     */
    synchronized void emitVolatile(EventCode code, TurnId turnId, ToolCallId callId, Map<String, String> attributes) {
        long characters = eventCharacters(attributes);
        if (characters < 0 || volatileEvents >= maxVolatileEvents
                || volatileCharacters + characters > maxVolatileCharacters || sequence.get() >= maxReplayEvents - 1L
                || !reserveReplayCharacters(characters, true)) {
            return;
        }
        volatileEvents++;
        volatileCharacters += characters;
        append(code, turnId, callId, attributes);
    }

    synchronized void emitModelUsage(List<RunModelCallScope.CallUsage> observations) {
        if (modelUsageEmitted) return;
        modelUsageEmitted = true;
        for (RunModelCallScope.CallUsage call : observations) {
            var usage = call.usage();
            emit(AgentEventCodes.MODEL_USAGE_OBSERVED, call.callId(), null,
                    Map.of("modelCallStarted", Boolean.toString(call.providerStarted()),
                            "inputTokens", Long.toString(usage.inputTokens()),
                            "outputTokens", Long.toString(usage.outputTokens()),
                            "inputTokensReported", Boolean.toString(usage.inputTokensReported()),
                            "outputTokensReported", Boolean.toString(usage.outputTokensReported()),
                            "costReported", Boolean.toString(usage.costReported()),
                            "usageComplete", Boolean.toString(usage.complete())));
        }
    }

    synchronized AgentEvent emitTerminal(EventCode code, Map<String, String> attributes) {
        if (sequence.get() >= maxReplayEvents) {
            throw new IllegalStateException("Terminal event slot was already consumed");
        }
        Map<String, String> terminal = new LinkedHashMap<>(attributes);
        terminal.put("eventProjectionComplete", Boolean.toString(eventProjectionComplete));
        if (!reserveReplayCharacters(terminal, false)) {
            throw new IllegalStateException("Reserved terminal event exceeded its replay budget");
        }
        return append(code, null, null, Map.copyOf(terminal));
    }

    private static long replayCharacterBudget(int maxReplayEvents, long maxOutputCharacters) {
        long envelopeCharacters = Math.multiplyExact((long) maxReplayEvents, EVENT_ENVELOPE_CHARACTERS);
        return Math.addExact(Math.max(MIN_REPLAY_CHARACTERS, maxOutputCharacters), envelopeCharacters);
    }

    private boolean reserveReplayCharacters(Map<String, String> attributes, boolean reserveTerminal) {
        return reserveReplayCharacters(eventCharacters(attributes), reserveTerminal);
    }

    private boolean reserveReplayCharacters(long eventCharacters, boolean reserveTerminal) {
        if (eventCharacters < 0) {
            return false;
        }
        try {
            long projected = Math.addExact(replayCharacters, eventCharacters);
            long limit = reserveTerminal ? maxReplayCharacters - TERMINAL_RESERVE_CHARACTERS : maxReplayCharacters;
            if (projected > limit) {
                return false;
            }
            replayCharacters = projected;
            return true;
        } catch (ArithmeticException overflow) {
            return false;
        }
    }

    private static long eventCharacters(Map<String, String> attributes) {
        long characters = EVENT_ENVELOPE_CHARACTERS;
        try {
            for (Map.Entry<String, String> entry : attributes.entrySet()) {
                characters = Math.addExact(characters, Math.addExact(entry.getKey().length(), entry
                            .getValue()
                            .length()));
            }
            return characters;
        } catch (ArithmeticException overflow) {
            return -1;
        }
    }

    private AgentEvent append(EventCode code, TurnId turnId, ToolCallId callId, Map<String, String> attributes) {
        AgentEvent event = new AgentEvent(ids.newEventId(), runId, sequence.incrementAndGet(), clock.instant(), code,
                Optional.ofNullable(turnId), Optional.ofNullable(callId), attributes);
        publisher.submit(event);
        return event;
    }

    void emit(EventCode code, Map<String, String> attributes) {
        emit(code, null, null, attributes);
    }
}
