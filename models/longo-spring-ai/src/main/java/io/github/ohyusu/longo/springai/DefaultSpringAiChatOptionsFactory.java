package io.github.ohyusu.longo.springai;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.model.ModelRequest;

import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.model.tool.StructuredOutputChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.json.JsonMapper;

/**
 * Maps only stable, provider-neutral options; custom provider options use an SPI.
 */
public final class DefaultSpringAiChatOptionsFactory implements SpringAiChatOptionsFactory {
    private static final JsonMapper OPTIONS_JSON = JsonMapper.builder().build();
    private static final Set<String> SUPPORTED_OPTIONS = Set.of("model", "temperature", "maxTokens", "topP", "topK",
            "frequencyPenalty", "presencePenalty", "stopSequences");
    private final ChatOptions providerDefaults;

    /**
     * Creates a provider-neutral factory without inherited provider defaults.
     */
    public DefaultSpringAiChatOptionsFactory() {
        this(null);
    }

    DefaultSpringAiChatOptionsFactory(ChatOptions providerDefaults) {
        this.providerDefaults = providerDefaults;
    }

    DefaultSpringAiChatOptionsFactory snapshot() {
        if (providerDefaults == null) {
            return this;
        }
        var builder = providerDefaults.mutate();
        var stops = providerDefaults.getStopSequences();
        if (stops != null) {
            builder.stopSequences(List.copyOf(stops));
        }
        return new DefaultSpringAiChatOptionsFactory(builder.build());
    }

    // Only the portable request options belong here. SDK-specific settings may contain credentials.
    String defaultsDigest() {
        if (providerDefaults == null) {
            return "none";
        }
        var fields = Arrays.asList(providerDefaults.getModel(), providerDefaults.getTemperature(),
                providerDefaults.getMaxTokens(), providerDefaults.getTopP(), providerDefaults.getTopK(),
                providerDefaults.getFrequencyPenalty(), providerDefaults.getPresencePenalty(),
                providerDefaults.getStopSequences());
        return ExactTextDigests.sha256(OPTIONS_JSON.writeValueAsString(fields));
    }

    @Override
    public ChatOptions create(ModelRequest request, List<ToolCallback> definitionOnlyTools) {
        ChatOptions.Builder<?> builder;
        if (providerDefaults != null) {
            ChatOptions.Builder<?> providerBuilder = providerDefaults.mutate();
            boolean supportsTools =
                    definitionOnlyTools.isEmpty() || providerBuilder instanceof ToolCallingChatOptions.Builder<?>;
            boolean supportsOutput =
                    request.outputSchema().isEmpty()
                    || providerBuilder instanceof StructuredOutputChatOptions.Builder<?>;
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
        options.keySet().forEach(name -> {
            if (!SUPPORTED_OPTIONS.contains(name)) {
                throw new IllegalArgumentException("Unsupported provider-neutral option: " + name);
            }
        });
        optionalString(options, "model").ifPresent(builder::model);
        optionalFiniteDouble(options, "temperature").ifPresent(builder::temperature);
        optionalExactInteger(options, "maxTokens").ifPresent(builder::maxTokens);
        optionalFiniteDouble(options, "topP").ifPresent(builder::topP);
        optionalExactInteger(options, "topK").ifPresent(builder::topK);
        optionalFiniteDouble(options, "frequencyPenalty").ifPresent(builder::frequencyPenalty);
        optionalFiniteDouble(options, "presencePenalty").ifPresent(builder::presencePenalty);
        Object stops = options.get("stopSequences");
        if (stops != null) {
            if (!(stops instanceof List<?> values) || values.stream().anyMatch(value -> !(value instanceof String))) {
                throw new IllegalArgumentException("stopSequences must be a list of strings");
            }
            builder.stopSequences(values.stream().map(String.class::cast).toList());
        }
        return builder.build();
    }

    private static ChatOptions.Builder<?> providerNeutralBuilder(ModelRequest request,
            List<ToolCallback> definitionOnlyTools) {
        if (request.outputSchema().isPresent()) {
            if (!definitionOnlyTools.isEmpty()) {
                throw new IllegalArgumentException(
                        "Spring AI's provider-neutral options cannot combine "
                        + "tools and native structured output; provide "
                        + "a provider-specific SpringAiChatOptionsFactory");
            }
            return StructuredOutputChatOptions.builder().outputSchema(request.outputSchema().orElseThrow().schema());
        }
        return ToolCallingChatOptions.builder().toolCallbacks(definitionOnlyTools);
    }

    private static void applyTools(ChatOptions.Builder<?> builder, List<ToolCallback> definitionOnlyTools) {
        if (builder instanceof ToolCallingChatOptions.Builder<?> toolBuilder) {
            toolBuilder.toolCallbacks(definitionOnlyTools);
        } else if (!definitionOnlyTools.isEmpty()) {
            throw new IllegalArgumentException("Spring AI Provider options do not support tool definitions");
        }
    }

    private static void applyOutputSchema(ChatOptions.Builder<?> builder, ModelRequest request) {
        if (request.outputSchema().isEmpty()) {
            return;
        }
        if (builder instanceof StructuredOutputChatOptions.Builder<?> structured) {
            structured.outputSchema(request.outputSchema().orElseThrow().schema());
            return;
        }
        throw new IllegalArgumentException("Spring AI Provider options do not support structured output");
    }

    private static Optional<String> optionalString(Map<String, Object> options, String name) {
        Object value = options.get(name);
        if (value == null) {
            return Optional.empty();
        }
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(name + " must be a non-blank string");
        }
        return Optional.of(text);
    }

    private static Optional<Number> optionalNumber(Map<String, Object> options, String name) {
        Object value = options.get(name);
        if (value == null) {
            return Optional.empty();
        }
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException(name + " must be a number");
        }
        return Optional.of(number);
    }

    private static Optional<Double> optionalFiniteDouble(Map<String, Object> options, String name) {
        return optionalNumber(options, name).map(number -> {
            double value = number.doubleValue();
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException(name + " must be a finite number");
            }
            return value;
        });
    }

    private static Optional<Integer> optionalExactInteger(Map<String, Object> options, String name) {
        return optionalNumber(options, name).map(number -> {
            try {
                return new BigDecimal(number.toString()).intValueExact();
            } catch (NumberFormatException | ArithmeticException invalid) {
                throw new IllegalArgumentException(name + " must be an exact 32-bit integer", invalid);
            }
        });
    }
}
