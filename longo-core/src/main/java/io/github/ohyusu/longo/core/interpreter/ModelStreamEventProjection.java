package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Projects bounded Provider progress and serializes its admission with closure.
 * Each Provider call owns one projection; the final response remains authoritative.
 */
final class ModelStreamEventProjection implements Consumer<ModelStreamEvent>, AutoCloseable {
    private static final int MAX_EVENT_TEXT_CHARACTERS = 8_192;
    private final AgentLoopRunHandle handle;
    private final TurnId turnId;
    private final RunLimits budget;
    private final State state;
    private boolean open = true;

    ModelStreamEventProjection(AgentLoopRunHandle handle, TurnId turnId, RunLimits budget, State state) {
        this.handle = Objects.requireNonNull(handle, "handle");
        this.turnId = Objects.requireNonNull(turnId, "turnId");
        this.budget = Objects.requireNonNull(budget, "budget");
        this.state = Objects.requireNonNull(state, "state");
    }

    @Override
    public synchronized void accept(ModelStreamEvent event) {
        if (!open) {
            return;
        }
        if (event instanceof ModelStreamEvent.OutputTextDelta delta) {
            if (state.budgetExceeded.get() || !reserve(delta.text().length(), budget, state)) {
                return;
            }
            state.recordOutputText(delta.text());
            handle.eventEmitter().emit(AgentEventCodes.MODEL_DELTA, turnId, null, Map.of("text", delta.text()));
        } else if (event instanceof ModelStreamEvent.ToolCallDelta delta) {
            if (state.budgetExceeded.get() || !reserve(delta.argumentsDelta().length(), budget, state)) {
                return;
            }
            handle
                .eventEmitter()
                .emit(AgentEventCodes.MODEL_TOOL_CALL_DELTA, turnId, null,
                        Map.of("index", Integer.toString(delta.index()), "callId", delta.callId(), "toolName",
                                delta.toolName(), "argumentsDelta", delta.argumentsDelta(), "complete",
                                Boolean.toString(delta.complete())));
        } else if (event instanceof ModelStreamEvent.ProviderEvent provider) {
            Map<String, String> attributes = new LinkedHashMap<>(provider.attributes());
            attributes.put("providerCode", provider.code());
            handle.eventEmitter().emit(AgentEventCodes.MODEL_PROVIDER_EVENT, turnId, null, attributes);
        }
    }

    @Override
    public synchronized void close() {
        open = false;
    }

    static void emitCanonicalToolCommentary(AgentMessage message, State state, TurnId turnId, AgentLoopRunHandle handle) {
        if (message.toolCalls().isEmpty()) {
            return;
        }
        String text;
        try {
            text = message.requireTextOnly();
        } catch (IllegalStateException nonTextContent) {
            return;
        }
        String streamed = state.outputText();
        if (!text.startsWith(streamed)) {
            return;
        }
        for (int start = streamed.length(); start < text.length(); ) {
            int end = Math.min(text.length(), start + MAX_EVENT_TEXT_CHARACTERS);
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))
                    && Character.isLowSurrogate(text.charAt(end))) {
                end--;
            }
            handle.eventEmitter().emit(AgentEventCodes.MODEL_DELTA, turnId, null,
                    Map.of("text", text.substring(start, end)));
            start = end;
        }
    }

    private static boolean reserve(int characters, RunLimits budget, State state) {
        long streamed;
        try {
            streamed = state.streamedCharacters.updateAndGet(current -> Math.addExact(current, characters));
        } catch (ArithmeticException overflow) {
            state.budgetExceeded.set(true);
            return false;
        }
        if (streamed > budget.maxOutputCharacters()) {
            state.budgetExceeded.set(true);
            return false;
        }
        return true;
    }

    static final class State {
        private final AtomicLong streamedCharacters = new AtomicLong();
        private final AtomicBoolean budgetExceeded = new AtomicBoolean();
        private final StringBuilder outputText = new StringBuilder();

        synchronized void beginTurn() {
            outputText.setLength(0);
        }

        synchronized void recordOutputText(String delta) {
            outputText.append(delta);
        }

        synchronized String outputText() {
            return outputText.toString();
        }

        boolean budgetExceeded() {
            return budgetExceeded.get();
        }
    }
}
