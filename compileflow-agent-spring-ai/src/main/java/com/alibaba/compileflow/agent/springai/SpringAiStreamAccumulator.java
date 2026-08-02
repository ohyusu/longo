package com.alibaba.compileflow.agent.springai;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/** Bounded, provider-neutral assembly for Spring AI streaming chunks. */
final class SpringAiStreamAccumulator {

    private static final int MAX_TEXT_CHARACTERS = 4_194_304;
    private static final int MAX_ARGUMENT_CHARACTERS = 1_048_576;
    private static final int MAX_TOOL_CALLS = 4_096;
    private static final long MAX_TOTAL_CHARACTERS = 67_108_864;

    private final ModelCallContext context;
    private final Consumer<ModelStreamEvent> events;
    private final StringBuilder text = new StringBuilder();
    private final LinkedHashMap<String, PartialToolCall> calls =
            new LinkedHashMap<>();
    private int anonymousCallSequence;
    private long totalCharacters;
    private String responseId;
    private String model;
    private String finishReason;
    private ModelUsage usage = ModelUsage.unreported();

    SpringAiStreamAccumulator(
            ModelCallContext context, Consumer<ModelStreamEvent> events) {
        this.context = context;
        this.events = events;
    }

    void accept(ChatResponse response) {
        if (response == null || response.getResult() == null
                || response.getResult().getOutput() == null) {
            throw new Failure("Spring AI stream emitted no primary generation");
        }
        captureResponseMetadata(response);
        AssistantMessage output = response.getResult().getOutput();
        String chunk = output.getText();
        if (chunk != null && !chunk.isEmpty()) {
            if (isReasoning(output)) {
                events.accept(new ModelStreamEvent.ProviderEvent(
                        "spring-ai.reasoning-progress",
                        Map.of("characters", Integer.toString(chunk.length()))));
            } else {
                appendVisibleText(chunk);
            }
        }
        for (AssistantMessage.ToolCall call : output.getToolCalls()) {
            acceptToolCall(call);
        }
    }

    ModelResponse finish() {
        List<ToolCall> completedCalls = new ArrayList<>(calls.size());
        for (PartialToolCall call : calls.values()) {
            if (call.name == null || call.name.isBlank()) {
                throw new Failure(
                        "Spring AI tool call completed without a name");
            }
            events.accept(new ModelStreamEvent.ToolCallDelta(
                    call.index,
                    call.id,
                    call.name,
                    "",
                    true));
            completedCalls.add(new ToolCall(
                    ToolCallId.of(call.id),
                    call.name,
                    call.arguments.toString()));
        }
        AgentMessage message = AgentMessage.assistant(
                MessageId.of(SpringAiModel.normalizeIdentifier(
                        responseId,
                        "spring-message-" + context.turnId().value())),
                text.toString(),
                completedCalls);
        Optional<String> providerResponseId = Optional.ofNullable(responseId)
                .filter(value -> !value.isBlank());
        String effectiveFinishReason = SpringAiModel.normalizeFinishReason(
                finishReason, !completedCalls.isEmpty());
        Map<String, String> metadata = model == null || model.isBlank()
                ? Map.of()
                : Map.of("spring-ai.model", model);
        return new ModelResponse(
                message,
                providerResponseId,
                effectiveFinishReason,
                usage,
                metadata);
    }

    Optional<String> responseId() {
        return Optional.ofNullable(responseId)
                .filter(value -> !value.isBlank());
    }

    private void captureResponseMetadata(ChatResponse response) {
        if (response.getResult().getMetadata() != null) {
            String candidate = response.getResult().getMetadata()
                    .getFinishReason();
            if (candidate != null && !candidate.isBlank()) {
                finishReason = candidate;
            }
        }
        if (response.getMetadata() == null) {
            return;
        }
        String candidateId = response.getMetadata().getId();
        if (candidateId != null && !candidateId.isBlank()) {
            responseId = candidateId;
        }
        String candidateModel = response.getMetadata().getModel();
        if (candidateModel != null && !candidateModel.isBlank()) {
            model = candidateModel;
        }
        Usage candidateUsage = response.getMetadata().getUsage();
        if (candidateUsage != null
                && !(candidateUsage instanceof EmptyUsage)
                && candidateUsage.getPromptTokens() != null
                && candidateUsage.getCompletionTokens() != null) {
            usage = ModelUsage.tokens(
                    nonNegative(candidateUsage.getPromptTokens()),
                    nonNegative(candidateUsage.getCompletionTokens()));
        }
    }

    private void appendVisibleText(String chunk) {
        reserveCharacters(chunk.length());
        if ((long) text.length() + chunk.length() > MAX_TEXT_CHARACTERS) {
            throw new Failure("Spring AI streamed text exceeds 4 MiB");
        }
        text.append(chunk);
        emitTextDeltas(chunk);
    }

    private void acceptToolCall(AssistantMessage.ToolCall incoming) {
        String rawId = incoming.id();
        boolean anonymous = rawId == null || rawId.isBlank();
        int anonymousIndex = anonymous ? anonymousCallSequence++ : -1;
        String id = SpringAiModel.normalizeIdentifier(
                rawId,
                "spring-call-" + context.turnId().value() + "-anonymous-"
                        + anonymousIndex);
        String key = anonymous
                ? "anonymous:" + anonymousIndex
                : "id:" + id;
        PartialToolCall call = calls.get(key);
        if (call == null) {
            if (calls.size() >= MAX_TOOL_CALLS) {
                throw new Failure(
                        "Spring AI stream exceeds 4096 tool calls");
            }
            call = new PartialToolCall(calls.size(), id);
            calls.put(key, call);
            reserveCharacters(id.length());
        }
        String incomingName = incoming.name();
        if (incomingName != null && !incomingName.isBlank()) {
            if (incomingName.length() > 128) {
                throw new Failure(
                        "Spring AI tool name exceeds 128 characters");
            }
            if (call.name != null && !call.name.equals(incomingName)) {
                throw new Failure(
                        "Spring AI reused a tool call ID with another name");
            }
            if (call.name == null) {
                call.name = incomingName;
                reserveCharacters(incomingName.length());
            }
        }
        String incomingArguments = incoming.arguments() == null
                ? "" : incoming.arguments();
        String delta = argumentDelta(call.arguments, incomingArguments);
        if (delta.isEmpty()) {
            return;
        }
        reserveCharacters(delta.length());
        if ((long) call.arguments.length() + delta.length()
                > MAX_ARGUMENT_CHARACTERS) {
            throw new Failure(
                    "Spring AI tool arguments exceed 1 MiB");
        }
        call.arguments.append(delta);
        emitToolArgumentDeltas(call, delta);
    }

    private static String argumentDelta(
            StringBuilder accumulated, String incoming) {
        if (incoming.isEmpty()) {
            return "";
        }
        if (incoming.length() >= accumulated.length()
                && startsWith(incoming, accumulated)) {
            return incoming.substring(accumulated.length());
        }
        if (endsWith(accumulated, incoming)) {
            return "";
        }
        return incoming;
    }

    private static boolean startsWith(
            String value, StringBuilder prefix) {
        for (int index = 0; index < prefix.length(); index++) {
            if (value.charAt(index) != prefix.charAt(index)) {
                return false;
            }
        }
        return true;
    }

    private static boolean endsWith(
            StringBuilder value, String suffix) {
        if (suffix.length() > value.length()) {
            return false;
        }
        int offset = value.length() - suffix.length();
        for (int index = 0; index < suffix.length(); index++) {
            if (value.charAt(offset + index) != suffix.charAt(index)) {
                return false;
            }
        }
        return true;
    }

    private void emitTextDeltas(String value) {
        int start = 0;
        while (start < value.length()) {
            int end = SpringAiModel.boundedEnd(value, start);
            events.accept(new ModelStreamEvent.OutputTextDelta(
                    value.substring(start, end)));
            start = end;
        }
    }

    private void emitToolArgumentDeltas(
            PartialToolCall call, String value) {
        int start = 0;
        while (start < value.length()) {
            int end = SpringAiModel.boundedEnd(value, start);
            events.accept(new ModelStreamEvent.ToolCallDelta(
                    call.index,
                    call.id,
                    call.name == null ? "" : call.name,
                    value.substring(start, end),
                    false));
            start = end;
        }
    }

    private void reserveCharacters(int count) {
        try {
            totalCharacters = Math.addExact(totalCharacters, count);
        } catch (ArithmeticException overflow) {
            throw new Failure(
                    "Spring AI stream character accounting overflowed");
        }
        if (totalCharacters > MAX_TOTAL_CHARACTERS) {
            throw new Failure(
                    "Spring AI stream exceeds the 64 MiB aggregate limit");
        }
    }

    private static boolean isReasoning(AssistantMessage message) {
        return SpringAiModel.isReasoningOnly(message);
    }

    private static long nonNegative(Integer value) {
        return value == null ? 0L : Math.max(0L, value.longValue());
    }

    static final class Failure extends RuntimeException {

        private Failure(String message) {
            super(message);
        }
    }

    private static final class PartialToolCall {

        private final int index;
        private final String id;
        private final StringBuilder arguments = new StringBuilder();
        private String name;

        private PartialToolCall(int index, String id) {
            this.index = index;
            this.id = id;
        }
    }
}
