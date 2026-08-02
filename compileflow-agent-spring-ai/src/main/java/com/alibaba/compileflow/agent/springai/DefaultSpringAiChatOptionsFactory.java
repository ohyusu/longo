package com.alibaba.compileflow.agent.springai;

import com.alibaba.compileflow.agent.api.model.ModelRequest;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.StructuredOutputChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;

/** Maps only stable, provider-neutral options; custom provider options use an SPI. */
public final class DefaultSpringAiChatOptionsFactory
        implements SpringAiChatOptionsFactory {

    private final ChatOptions providerDefaults;

    public DefaultSpringAiChatOptionsFactory() {
        this(null);
    }

    DefaultSpringAiChatOptionsFactory(ChatOptions providerDefaults) {
        this.providerDefaults = providerDefaults;
    }

    @Override
    public ChatOptions create(
            ModelRequest request,
            List<ToolCallback> definitionOnlyTools) {
        ChatOptions.Builder<?> builder;
        if (providerDefaults != null) {
            ChatOptions.Builder<?> providerBuilder = providerDefaults.mutate();
            boolean supportsTools = definitionOnlyTools.isEmpty()
                    || providerBuilder
                    instanceof ToolCallingChatOptions.Builder<?>;
            boolean supportsOutput = request.outputSchema().isEmpty()
                    || providerBuilder
                    instanceof StructuredOutputChatOptions.Builder<?>;
            builder = supportsTools && supportsOutput
                    ? providerBuilder
                    : providerNeutralBuilder(request, definitionOnlyTools);
            if (builder == providerBuilder) {
                applyTools(builder, definitionOnlyTools);
                applyOutputSchema(builder, request);
            }
        } else {
            builder = providerNeutralBuilder(request, definitionOnlyTools);
        }
        Map<String, Object> options = request.options();
        optionalString(options, "model").ifPresent(builder::model);
        optionalNumber(options, "temperature")
                .ifPresent(value -> builder.temperature(value.doubleValue()));
        optionalNumber(options, "maxTokens")
                .ifPresent(value -> builder.maxTokens(value.intValue()));
        optionalNumber(options, "topP")
                .ifPresent(value -> builder.topP(value.doubleValue()));
        optionalNumber(options, "topK")
                .ifPresent(value -> builder.topK(value.intValue()));
        optionalNumber(options, "frequencyPenalty")
                .ifPresent(value ->
                        builder.frequencyPenalty(value.doubleValue()));
        optionalNumber(options, "presencePenalty")
                .ifPresent(value ->
                        builder.presencePenalty(value.doubleValue()));
        Object stops = options.get("stopSequences");
        if (stops != null) {
            if (!(stops instanceof List<?> values)
                    || values.stream().anyMatch(value ->
                    !(value instanceof String))) {
                throw new IllegalArgumentException(
                        "stopSequences must be a list of strings");
            }
            builder.stopSequences(values.stream()
                    .map(String.class::cast)
                    .toList());
        }
        return builder.build();
    }

    private static ChatOptions.Builder<?> providerNeutralBuilder(
            ModelRequest request,
            List<ToolCallback> definitionOnlyTools) {
        if (request.outputSchema().isPresent()) {
            if (!definitionOnlyTools.isEmpty()) {
                throw new IllegalArgumentException(
                        "Spring AI's provider-neutral options cannot combine "
                                + "tools and native structured output; provide "
                                + "a provider-specific SpringAiChatOptionsFactory");
            }
            return StructuredOutputChatOptions.builder()
                    .outputSchema(request.outputSchema().orElseThrow().schema());
        }
        return ToolCallingChatOptions.builder()
                .toolCallbacks(definitionOnlyTools);
    }

    private static void applyTools(
            ChatOptions.Builder<?> builder,
            List<ToolCallback> definitionOnlyTools) {
        if (builder instanceof ToolCallingChatOptions.Builder<?> toolBuilder) {
            toolBuilder.toolCallbacks(definitionOnlyTools);
        } else if (!definitionOnlyTools.isEmpty()) {
            throw new IllegalArgumentException(
                    "Spring AI Provider options do not support tool definitions");
        }
    }

    private static void applyOutputSchema(
            ChatOptions.Builder<?> builder, ModelRequest request) {
        if (request.outputSchema().isEmpty()) {
            return;
        }
        if (builder instanceof StructuredOutputChatOptions.Builder<?> structured) {
            structured.outputSchema(
                    request.outputSchema().orElseThrow().schema());
            return;
        }
        throw new IllegalArgumentException(
                "Spring AI Provider options do not support structured output");
    }

    private static java.util.Optional<String> optionalString(
            Map<String, Object> options, String name) {
        Object value = options.get(name);
        if (value == null) {
            return java.util.Optional.empty();
        }
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(
                    name + " must be a non-blank string");
        }
        return java.util.Optional.of(text);
    }

    private static java.util.Optional<Number> optionalNumber(
            Map<String, Object> options, String name) {
        Object value = options.get(name);
        if (value == null) {
            return java.util.Optional.empty();
        }
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException(name + " must be a number");
        }
        return java.util.Optional.of(number);
    }
}
