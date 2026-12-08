package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import com.openai.core.JsonString;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCustomToolCall;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseStreamEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

final class OpenAiStreamProjector {
    private static final int MAX_DELTA_CHARACTERS = 8_192;
    private static final int MAX_TOOL_CALLS = 4_096;
    private static final int MAX_TOOL_INPUT_CHARACTERS = 1_048_576;
    private static final int MAX_TOTAL_INPUT_CHARACTERS = 4_194_304;
    private final Consumer<ModelStreamEvent> sink;
    private final Map<Integer, ToolIdentity> tools = new HashMap<>();
    private int nextToolIndex;
    private int totalInputCharacters;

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
            int index = outputIndex(added.outputIndex());
            String callId;
            String name;
            String input;
            boolean freeForm = added.item().isCustomToolCall();
            if (freeForm) {
                ResponseCustomToolCall call = added.item().asCustomToolCall();
                callId = requireText(call.callId(), "Tool call ID");
                name = requireText(call.name(), "Tool name");
                input = call._input().asKnown().orElse("");
            } else {
                ResponseFunctionToolCall call = added.item().asFunctionCall();
                callId = requireText(call.callId(), "Tool call ID");
                name = call._name().asKnown().filter(value -> !value.isBlank()).orElse("");
                input = call._arguments().asKnown().orElse("");
            }
            ToolIdentity identity = tools.get(index);
            if (identity == null) {
                if (nextToolIndex >= MAX_TOOL_CALLS) {
                    throw new IllegalArgumentException("OpenAI streamed more than 4096 Tool calls");
                }
                identity = new ToolIdentity(nextToolIndex++, callId, name, freeForm);
                tools.put(index, identity);
                appendInput(identity, input);
            } else {
                identity.requireIdentity(callId, name, freeForm);
                if (identity.completed || !identity.input.toString().startsWith(input)) {
                    throw new IllegalArgumentException("OpenAI repeated a conflicting or completed Tool item");
                }
                identity.acceptName(name);
                emitUnseenInput(identity);
            }
            return;
        }
        if (event.isFunctionCallArgumentsDelta()) {
            var delta = event.asFunctionCallArgumentsDelta();
            appendInput(requireTool(outputIndex(delta.outputIndex()), false), delta.delta());
            return;
        }
        if (event.isFunctionCallArgumentsDone()) {
            var done = event.asFunctionCallArgumentsDone();
            ToolIdentity identity = requireTool(outputIndex(done.outputIndex()), false);
            // Compatible gateways may supply the name only in an extension field.
            var nameValue = done._allProperties().get("name");
            String name = nameValue instanceof JsonString text && !text.value().isBlank()
                    ? text.value() : identity.name;
            identity.acceptName(requireText(name, "Tool name"));
            completeInput(identity, done.arguments());
            return;
        }
        if (event.isCustomToolCallInputDelta()) {
            var delta = event.asCustomToolCallInputDelta();
            appendInput(requireTool(outputIndex(delta.outputIndex()), true), delta.delta());
            return;
        }
        if (event.isCustomToolCallInputDone()) {
            var done = event.asCustomToolCallInputDone();
            completeInput(requireTool(outputIndex(done.outputIndex()), true), done.input());
        }
    }

    // The terminal snapshot authorizes execution, but it cannot silently replace
    // a Tool identity or completed input already observed on this same stream.
    void verifyTerminal(Response response) {
        var output = response.output();
        for (var entry : tools.entrySet()) {
            int index = entry.getKey();
            ToolIdentity identity = entry.getValue();
            if (index >= output.size()) {
                throw new IllegalArgumentException("OpenAI terminal response omitted an observed Tool item");
            }
            var item = output.get(index);
            String input;
            if (item.isFunctionCall()) {
                var call = item.asFunctionCall();
                identity.requireIdentity(call.callId(), call.name(), false);
                input = call.arguments();
            } else if (item.isCustomToolCall()) {
                var call = item.asCustomToolCall();
                identity.requireIdentity(call.callId(), call.name(), true);
                input = call.input();
            } else {
                throw new IllegalArgumentException("OpenAI terminal response replaced an observed Tool item");
            }
            String observed = identity.input.toString();
            if (identity.completed ? !input.equals(observed) : !input.startsWith(observed)) {
                throw new IllegalArgumentException("OpenAI terminal Tool input contradicts observed input");
            }
        }
    }

    private ToolIdentity requireTool(int index, boolean freeForm) {
        ToolIdentity identity = tools.get(index);
        if (identity == null || identity.freeForm != freeForm) {
            throw new IllegalArgumentException("OpenAI streamed Tool input before stable identity");
        }
        return identity;
    }

    private void appendInput(ToolIdentity identity, String delta) {
        if (identity.completed) {
            throw new IllegalArgumentException("OpenAI streamed input after Tool completion");
        }
        if ((long) identity.input.length() + delta.length() > MAX_TOOL_INPUT_CHARACTERS
                || (long) totalInputCharacters + delta.length() > MAX_TOTAL_INPUT_CHARACTERS) {
            throw new IllegalArgumentException("OpenAI streamed Tool input exceeds its bounded limit");
        }
        identity.input.append(delta);
        totalInputCharacters += delta.length();
        emitUnseenInput(identity);
    }

    private void completeInput(ToolIdentity identity, String input) {
        if (identity.completed || !input.startsWith(identity.input.toString())) {
            throw new IllegalArgumentException("OpenAI completed Tool input contradicts observed input");
        }
        appendInput(identity, input.substring(identity.input.length()));
        identity.completed = true;
        sink.accept(new ModelStreamEvent.ToolCallDelta(identity.streamIndex, identity.callId,
                requireText(identity.name, "Tool name"), "", true));
    }

    private void emitUnseenInput(ToolIdentity identity) {
        if (!identity.name.isEmpty() && identity.emittedLength < identity.input.length()) {
            emitToolFragments(identity.streamIndex, identity.callId, identity.name,
                    identity.input.substring(identity.emittedLength));
            identity.emittedLength = identity.input.length();
        }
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

    private static final class ToolIdentity {
        private final int streamIndex;
        private final String callId;
        private String name;
        private final boolean freeForm;
        private final StringBuilder input = new StringBuilder();
        private int emittedLength;
        private boolean completed;

        private ToolIdentity(int streamIndex, String callId, String name, boolean freeForm) {
            this.streamIndex = streamIndex;
            this.callId = callId;
            this.name = name;
            this.freeForm = freeForm;
        }

        private void requireIdentity(String candidateId, String candidateName, boolean candidateFreeForm) {
            if (!callId.equals(candidateId) || freeForm != candidateFreeForm
                    || (!name.isEmpty() && !candidateName.isEmpty() && !name.equals(candidateName))) {
                throw new IllegalArgumentException("OpenAI changed an observed Tool identity");
            }
        }

        private void acceptName(String candidate) {
            requireIdentity(callId, candidate, freeForm);
            if (!candidate.isEmpty()) {
                name = candidate;
            }
        }
    }
}
