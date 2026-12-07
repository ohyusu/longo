package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import com.openai.core.JsonString;
import com.openai.models.responses.ResponseCustomToolCall;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseStreamEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

final class OpenAiStreamProjector {
    private static final int MAX_DELTA_CHARACTERS = 8_192;
    private static final int MAX_TOOL_CALLS = 4_096;
    private final Consumer<ModelStreamEvent> sink;
    private final Map<Integer, ToolIdentity> tools = new HashMap<>();
    private int nextToolIndex;

    OpenAiStreamProjector(Consumer<ModelStreamEvent> sink) {
        this.sink = sink;
    }

    void accept(ResponseStreamEvent event) {
        if (event.isOutputTextDelta()) {
            emitText(event.asOutputTextDelta().delta());
            return;
        }
        if (event.isRefusalDelta()) {
            emitText(event.asRefusalDelta().delta());
            return;
        }
        if (event.isOutputItemAdded()) {
            var added = event.asOutputItemAdded();
            if (!added.item().isFunctionCall() && !added.item().isCustomToolCall()) {
                return;
            }
            int outputIndex = outputIndex(added.outputIndex());
            ToolIdentity identity;
            if (added.item().isFunctionCall()) {
                ResponseFunctionToolCall call = added.item().asFunctionCall();
                String streamedName = call
                    ._name()
                    .asKnown()
                    .filter(value -> !value.isBlank())
                    .orElse("");
                identity = new ToolIdentity(nextToolIndex, requireText(call.callId(), "Tool call ID"), streamedName,
                        false, false);
            } else {
                ResponseCustomToolCall call = added.item().asCustomToolCall();
                identity = new ToolIdentity(nextToolIndex, requireText(call.callId(), "Tool call ID"),
                        requireText(call.name(), "Tool name"), true, false);
            }
            ToolIdentity previous = tools.putIfAbsent(outputIndex, identity);
            if (previous != null
                    && (!previous.callId().equals(identity.callId()) || previous.freeForm() != identity.freeForm()
                    || (!previous.name().isEmpty() && !identity.name().isEmpty()
                    && !previous.name().equals(identity.name())))) {
                throw new IllegalArgumentException(
                        "OpenAI changed streamed Tool identity at output index " + outputIndex);
            }
            if (previous == null) {
                if (++nextToolIndex > MAX_TOOL_CALLS) {
                    throw new IllegalArgumentException("OpenAI streamed more than 4096 Tool calls");
                }
            }
            return;
        }
        if (event.isFunctionCallArgumentsDelta()) {
            var delta = event.asFunctionCallArgumentsDelta();
            int outputIndex = outputIndex(delta.outputIndex());
            ToolIdentity identity = tools.get(outputIndex);
            if (identity == null || identity.freeForm()) {
                throw new IllegalArgumentException("OpenAI streamed Tool arguments before stable identity");
            }
            // Some Responses-compatible gateways omit the function name from
            // output_item.added and supply it only on arguments.done. Deltas
            // are observational, so defer them until the complete named
            // argument value is available instead of failing the whole Run.
            if (identity.name().isEmpty()) {
                return;
            }
            emitToolFragments(identity.streamIndex(), identity.callId(), identity.name(), delta.delta());
            tools.put(outputIndex, identity.withArguments());
            return;
        }
        if (event.isFunctionCallArgumentsDone()) {
            var done = event.asFunctionCallArgumentsDone();
            int outputIndex = outputIndex(done.outputIndex());
            ToolIdentity identity = tools.get(outputIndex);
            if (identity == null || identity.freeForm()) {
                throw new IllegalArgumentException("OpenAI completed Tool arguments before stable identity");
            }
            // Compatible gateways may still supply the name as an extension
            // even though the current SDK no longer models it as a field.
            var nameValue = done._allProperties().get("name");
            String name = nameValue instanceof JsonString text && !text.value().isBlank()
                    ? text.value() : identity.name();
            name = requireText(name, "Tool name");
            if (!identity.name().isEmpty() && !identity.name().equals(name)) {
                throw new IllegalArgumentException("OpenAI changed streamed Tool name at completion");
            }
            if (!identity.argumentsObserved()) {
                emitToolFragments(identity.streamIndex(), identity.callId(), name, done.arguments());
            }
            sink.accept(new ModelStreamEvent.ToolCallDelta(identity.streamIndex(), identity.callId(), name, "", true));
            return;
        }
        if (event.isCustomToolCallInputDelta()) {
            var delta = event.asCustomToolCallInputDelta();
            int outputIndex = outputIndex(delta.outputIndex());
            ToolIdentity identity = requireCustomIdentity(outputIndex);
            emitToolFragments(identity.streamIndex(), identity.callId(), identity.name(), delta.delta());
            tools.put(outputIndex, identity.withArguments());
            return;
        }
        if (event.isCustomToolCallInputDone()) {
            var done = event.asCustomToolCallInputDone();
            ToolIdentity identity = requireCustomIdentity(outputIndex(done.outputIndex()));
            if (!identity.argumentsObserved()) {
                emitToolFragments(identity.streamIndex(), identity.callId(), identity.name(), done.input());
            }
            sink.accept(
                    new ModelStreamEvent.ToolCallDelta(identity.streamIndex(), identity.callId(), identity.name(), "",
                            true));
        }
    }

    private ToolIdentity requireCustomIdentity(int outputIndex) {
        ToolIdentity identity = tools.get(outputIndex);
        if (identity == null || !identity.freeForm()) {
            throw new IllegalArgumentException("OpenAI streamed custom Tool input before stable identity");
        }
        return identity;
    }

    private void emitText(String value) {
        emitChunks(value, chunk -> sink.accept(new ModelStreamEvent.OutputTextDelta(chunk)));
    }

    private void emitToolFragments(int index, String callId, String name, String value) {
        emitChunks(value, chunk -> sink.accept(new ModelStreamEvent.ToolCallDelta(index, callId, name, chunk, false)));
    }

    private static void emitChunks(String value, Consumer<String> consumer) {
        if (value == null || value.isEmpty()) {
            return;
        }
        int start = 0;
        while (start < value.length()) {
            int end = Math.min(value.length(), start + MAX_DELTA_CHARACTERS);
            if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) {
                end--;
            }
            consumer.accept(value.substring(start, end));
            start = end;
        }
    }

    private static int outputIndex(long value) {
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("OpenAI output index is outside the supported range");
        }
        return Math.toIntExact(value);
    }

    private static String requireText(String value, String description) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("OpenAI streamed no stable " + description);
        }
        return value;
    }

    private record ToolIdentity(int streamIndex, String callId, String name, boolean freeForm,
            boolean argumentsObserved) {
        ToolIdentity withArguments() {
            return argumentsObserved ? this : new ToolIdentity(streamIndex, callId, name, freeForm, true);
        }
    }
}
