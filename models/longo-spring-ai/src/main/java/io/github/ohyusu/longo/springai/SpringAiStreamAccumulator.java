package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Bounded, provider-neutral assembly for Spring AI streaming chunks.
 */
final class SpringAiStreamAccumulator {
    private static final int MAX_TEXT_CHARACTERS = 4_194_304;
    private static final int MAX_ARGUMENT_CHARACTERS = 1_048_576;
    private static final int MAX_TOOL_CALLS = 4_096;
    private static final int MAX_INDEXED_PARTS = 8_192;
    private static final long MAX_TOTAL_CHARACTERS = 67_108_864;
    private final ModelCallContext context;
    private final Consumer<ModelStreamEvent> events;
    private final SpringAiReplay replay;
    private final SpringAiReplay.StreamParts replayParts;
    private final StringBuilder legacyText = new StringBuilder();
    private final TreeMap<Integer, IndexedText> indexedText = new TreeMap<>();
    private final Map<Integer, Class<?>> indexedPartKinds = new LinkedHashMap<>();
    private int visibleCharacters;
    private final LinkedHashMap<String, PartialToolCall> calls = new LinkedHashMap<>();
    private final Map<Integer, String> indexedCallIds = new LinkedHashMap<>();
    private long totalCharacters;
    private String responseId;
    private String model;
    private String finishReason;
    private boolean conflictingEvidence;
    private ModelUsage usage = ModelUsage.unreported();
    private Usage providerUsage;

    SpringAiStreamAccumulator(ModelCallContext context, Consumer<ModelStreamEvent> events) {
        this(context, events, null);
    }

    SpringAiStreamAccumulator(ModelCallContext context, Consumer<ModelStreamEvent> events, SpringAiReplay replay) {
        this.context = context;
        this.events = events;
        this.replay = replay;
        this.replayParts = replay == null ? null : new SpringAiReplay.StreamParts();
    }

    void accept(ChatResponse response) {
        if (response == null) {
            throw new Failure("Spring AI stream emitted no primary generation");
        }
        if (response.getResults().isEmpty()) {
            Usage candidate = response.getMetadata() == null ? null : response.getMetadata().getUsage();
            if (candidate == null || candidate instanceof EmptyUsage) {
                throw new Failure("Spring AI stream emitted no primary generation");
            }
            // Accounting trailers never supply terminal authority.
            captureResponseMetadata(response);
            return;
        }
        captureResponseMetadata(response);
        boolean terminated = finishReason != null;
        Generation generation = SpringAiModel.primaryGeneration(response).orElse(null);
        if (generation != null && generation.getMetadata() != null) {
            String candidate = generation.getMetadata().getFinishReason();
            if (candidate != null && !candidate.isBlank() && !"_UNKNOWN".equalsIgnoreCase(candidate.trim())) {
                finishReason = consistentMetadata(finishReason, SpringAiModel.normalizeFinishReason(candidate),
                        "finish reason");
            }
        }
        for (Generation candidate : response.getResults()) {
            if (candidate == null || candidate.getOutput() == null) {
                throw new Failure("Spring AI stream emitted no primary generation");
            }
            AssistantMessage output = candidate.getOutput();
            if (SpringAiModel.isPrimaryChoice(output)) {
                for (MessagePart part : output.getParts()) {
                    if (part instanceof TextPart value && value.text().isEmpty() && value.payload() == null
                            && !part.attributes().containsKey(StreamingParts.PART_INDEX_ATTRIBUTE)
                            && !StreamingParts.isPartial(part)) {
                        continue;
                    }
                    requireOpenForOutput(terminated);
                    registerPartIndex(part);
                }
                if (replayParts != null) {
                    replayParts.accept(output);
                }
            }
            if (SpringAiModel.isPrimaryChoice(output) && SpringAiModel.isReasoningOnly(output)
                    && output.getText() != null && !output.getText().isEmpty()) {
                requireOpenForOutput(terminated);
                events.accept(new ModelStreamEvent.ProviderEvent("spring-ai.reasoning-progress",
                        Map.of("characters", Integer.toString(output.getText().length()))));
            }
        }
        if (generation == null) return;
        AssistantMessage output = generation.getOutput();
        acceptVisibleText(output);
        for (MessagePart part : output.getParts()) {
            if (part instanceof ToolCallPart toolPart) {
                requireOpenForOutput(terminated);
                acceptToolPart(toolPart);
            }
        }
    }

    ModelResponse finish() {
        if (finishReason == null) {
            throw new Incomplete("Spring AI stream completed without terminal provider evidence");
        }
        List<ToolCall> completedCalls = new ArrayList<>(calls.size());
        // Unscoped OpenAI-compatible streams use first appearance. A scoped
        // continuation instead replays the original, indexed part sequence.
        var ordered = new ArrayList<>(calls.values());
        if (replay != null && ordered.stream().allMatch(call -> call.providerPartIndex != null)) {
            ordered.sort(java.util.Comparator.comparingInt(call -> call.providerPartIndex));
        }
        for (PartialToolCall call : ordered) {
            if (call.providerPartIndex != null && !call.indexedComplete) {
                throw new Failure("Spring AI stream ended before an indexed Tool call was complete");
            }
            if (call.name == null || call.name.isBlank()) {
                throw new Failure("Spring AI tool call completed without a name");
            }
            events.accept(new ModelStreamEvent.ToolCallDelta(call.index, call.id, call.name, "", true));
            completedCalls.add(new ToolCall(ToolCallId.of(call.id), call.name, call.arguments.toString()));
        }
        SpringAiModel.requireToolFinishEvidence(finishReason, completedCalls.size());
        AgentMessage message = AgentMessage.assistant(SpringAiModel.localMessageId(context), assembledText(),
                completedCalls);
        Optional<String> providerResponseId = Optional
            .ofNullable(responseId)
            .filter(value -> !value.isBlank());
        String effectiveFinishReason = SpringAiModel.normalizeFinishReason(finishReason);
        if (replay != null && !completedCalls.isEmpty()
                && ModelResponseStatus.fromFinishReason(effectiveFinishReason) == ModelResponseStatus.COMPLETE) {
            message = replay.capture(message, replayParts.finish());
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        if (model != null && !model.isBlank()) {
            metadata.put("spring-ai.model", model);
        }
        SpringAiModel.addUsageMetadata(metadata, providerUsage);
        return new ModelResponse(message, providerResponseId,
                ModelResponseStatus.fromFinishReason(effectiveFinishReason), effectiveFinishReason, usage,
                Map.copyOf(metadata));
    }

    Optional<String> responseId() {
        return Optional
            .ofNullable(responseId)
            .filter(value -> !value.isBlank());
    }

    ModelUsage observedUsage() {
        return usage;
    }

    boolean knownNonSuccess() {
        ModelResponseStatus status = ModelResponseStatus.fromFinishReason(finishReason);
        return !conflictingEvidence
                && (status == ModelResponseStatus.INCOMPLETE || status == ModelResponseStatus.REJECTED);
    }

    private void captureResponseMetadata(ChatResponse response) {
        if (response.getMetadata() == null) {
            return;
        }
        responseId = consistentMetadata(responseId, response.getMetadata().getId(), "response ID");
        model = consistentMetadata(model, response.getMetadata().getModel(), "model");
        Usage candidateUsage = response.getMetadata().getUsage();
        ModelUsage candidate = SpringAiModel.toModelUsage(candidateUsage);
        if (candidate.inputTokensReported() || candidate.outputTokensReported()) {
            usage = candidate;
            providerUsage = candidateUsage;
        }
    }

    private String consistentMetadata(String previous, String candidate, String field) {
        if (candidate == null || candidate.isBlank()) {
            return previous;
        }
        if (previous != null && !previous.equals(candidate)) {
            conflictingEvidence = true;
            throw new Failure("Spring AI stream changed " + field);
        }
        return candidate;
    }

    private Integer registerPartIndex(MessagePart part) {
        Integer index = StreamingParts.partIndex(part);
        if ((part.attributes().containsKey(StreamingParts.PART_INDEX_ATTRIBUTE) || StreamingParts.isPartial(part))
                && (index == null || index < 0)) {
            conflictingEvidence = true;
            throw new Failure("Spring AI emitted an invalid part index");
        }
        if (index != null) {
            Class<?> previous = indexedPartKinds.putIfAbsent(index, part.getClass());
            if ((previous != null && previous != part.getClass()) || indexedPartKinds.size() > MAX_INDEXED_PARTS) {
                conflictingEvidence = true;
                throw new Failure("Spring AI reused a typed part index or exceeded the part limit");
            }
        }
        return index;
    }

    private void acceptVisibleText(AssistantMessage output) {
        String projected = SpringAiModel.visibleText(output);
        boolean hasIndexedText = output.getParts().stream().anyMatch(part -> part instanceof TextPart
                && StreamingParts.partIndex(part) != null);
        if (!hasIndexedText) {
            if (!projected.isEmpty()) {
                appendLegacyText(projected);
            }
            return;
        }
        // A legacy reasoning projection must not be bypassed by interpreting the
        // underlying indexed text as public output.
        if (!projected.equals(output.getText())) {
            conflictingEvidence = true;
            throw new Failure("Spring AI legacy reasoning projection conflicts with indexed text");
        }
        for (MessagePart part : output.getParts()) {
            if (part instanceof TextPart value) {
                Integer index = StreamingParts.partIndex(value);
                if (index == null) {
                    if (!value.text().isEmpty()) {
                        appendLegacyText(value.text());
                    }
                    continue;
                }
                acceptIndexedText(index, value);
            }
        }
    }

    private void appendLegacyText(String value) {
        if (!indexedText.isEmpty()) {
            conflictingEvidence = true;
            throw new Failure("Spring AI mixed indexed and unindexed visible text");
        }
        reserveVisibleCharacters(value.length());
        legacyText.append(value);
        emitTextDeltas(value);
    }

    private void acceptIndexedText(int index, TextPart part) {
        if (!legacyText.isEmpty()) {
            conflictingEvidence = true;
            throw new Failure("Spring AI mixed indexed and unindexed visible text");
        }
        IndexedText slot = indexedText.computeIfAbsent(index, ignored -> new IndexedText());
        if (slot.complete) {
            conflictingEvidence = true;
            throw new Failure("Spring AI changed a completed text part");
        }
        String addition = part.text();
        if (!StreamingParts.isPartial(part)) {
            if (!addition.startsWith(slot.text.toString())) {
                conflictingEvidence = true;
                throw new Failure("Spring AI completed text contradicts its observed fragments");
            }
            addition = addition.substring(slot.text.length());
            slot.complete = true;
        }
        reserveVisibleCharacters(addition.length());
        slot.text.append(addition);
        emitTextDeltas(addition);
    }

    private void reserveVisibleCharacters(int count) {
        if ((long) visibleCharacters + count > MAX_TEXT_CHARACTERS) {
            throw new Failure("Spring AI streamed text exceeds 4 MiB");
        }
        reserveCharacters(count);
        visibleCharacters += count;
    }

    private String assembledText() {
        if (indexedText.isEmpty()) {
            return legacyText.toString();
        }
        StringBuilder result = new StringBuilder(visibleCharacters);
        for (IndexedText slot : indexedText.values()) {
            result.append(slot.text);
        }
        return result.toString();
    }

    private static final class IndexedText {
        private final StringBuilder text = new StringBuilder();
        private boolean complete;
    }

    private void acceptToolPart(ToolCallPart part) {
        AssistantMessage.ToolCall incoming = part.toolCall();
        SpringAiModel.requireFunctionCall(incoming);
        Integer partIndex = StreamingParts.partIndex(part);
        boolean partial = StreamingParts.isPartial(part);
        String id;
        try {
            id = SpringAiModel.requireProviderToolCallId(incoming.id());
        } catch (IllegalArgumentException invalid) {
            conflictingEvidence = true;
            throw new Failure(invalid.getMessage(), invalid);
        }
        String key = "id:" + id;
        PartialToolCall call = calls.get(key);
        if (call == null) {
            if (calls.size() >= MAX_TOOL_CALLS) {
                throw new Failure("Spring AI stream exceeds 4096 tool calls");
            }
            call = new PartialToolCall(calls.size(), id, partIndex);
            calls.put(key, call);
            reserveCharacters(id.length());
        }
        if (!java.util.Objects.equals(call.providerPartIndex, partIndex)) {
            conflictingEvidence = true;
            throw new Failure("Spring AI changed the index of an observed Tool call");
        }
        if (partIndex != null) {
            String previous = indexedCallIds.putIfAbsent(partIndex, id);
            if ((previous != null && !previous.equals(id)) || call.indexedComplete) {
                conflictingEvidence = true;
                throw new Failure("Spring AI reused a completed or conflicting Tool part index");
            }
        }
        String incomingName = incoming.name();
        if (incomingName != null && !incomingName.isBlank()) {
            if (incomingName.length() > 128) {
                throw new Failure("Spring AI tool name exceeds 128 characters");
            }
            if (call.name != null && !call.name.equals(incomingName)) {
                conflictingEvidence = true;
                throw new Failure("Spring AI reused a tool call ID with another name");
            }
            if (call.name == null) {
                call.name = incomingName;
                reserveCharacters(incomingName.length());
            }
        }
        String incomingArguments = incoming.arguments() == null ? "" : incoming.arguments();
        if (partIndex != null && !partial) {
            // Spring AI 2.1 supplies the complete arguments, not another delta.
            // The preview can be a prefix, but must never contradict execution.
            if (!incomingArguments.startsWith(call.arguments.toString())) {
                conflictingEvidence = true;
                throw new Failure("Spring AI completed Tool arguments contradict their observed fragments");
            }
            incomingArguments = incomingArguments.substring(call.arguments.length());
            call.indexedComplete = true;
        }
        if (incomingArguments.isEmpty()) {
            return;
        }
        reserveCharacters(incomingArguments.length());
        if ((long) call.arguments.length() + incomingArguments.length() > MAX_ARGUMENT_CHARACTERS) {
            throw new Failure("Spring AI tool arguments exceed 1 MiB");
        }
        call.arguments.append(incomingArguments);
        emitToolArgumentDeltas(call, incomingArguments);
    }

    private void emitTextDeltas(String value) {
        int start = 0;
        while (start < value.length()) {
            int end = SpringAiModel.boundedEnd(value, start);
            events.accept(new ModelStreamEvent.OutputTextDelta(value.substring(start, end)));
            start = end;
        }
    }

    private void emitToolArgumentDeltas(PartialToolCall call, String value) {
        int start = 0;
        while (start < value.length()) {
            int end = SpringAiModel.boundedEnd(value, start);
            events.accept(
                    new ModelStreamEvent.ToolCallDelta(call.index, call.id, call.name == null ? "" : call.name,
                            value.substring(start, end), false));
            start = end;
        }
    }

    private void reserveCharacters(int count) {
        try {
            totalCharacters = Math.addExact(totalCharacters, count);
        } catch (ArithmeticException overflow) {
            throw new Failure("Spring AI stream character accounting overflowed");
        }
        if (totalCharacters > MAX_TOTAL_CHARACTERS) {
            throw new Failure("Spring AI stream exceeds the 64 MiB aggregate limit");
        }
    }

    private void requireOpenForOutput(boolean terminated) {
        if (terminated) {
            conflictingEvidence = true;
            throw new Failure("Spring AI emitted output after terminal provider evidence");
        }
    }

    static final class Failure extends RuntimeException {
        private Failure(String message) {
            super(message);
        }

        private Failure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class Incomplete extends RuntimeException {
        private Incomplete(String message) {
            super(message);
        }
    }

    private static final class PartialToolCall {
        private final int index;
        private final String id;
        private final Integer providerPartIndex;
        private boolean indexedComplete;
        private final StringBuilder arguments = new StringBuilder();
        private String name;

        private PartialToolCall(int index, String id, Integer providerPartIndex) {
            this.index = index;
            this.id = id;
            this.providerPartIndex = providerPartIndex;
        }
    }
}
