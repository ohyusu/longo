package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.models.ResponsesModel;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCustomToolCall;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseOutputMessage;
import com.openai.models.responses.ResponseStatus;
import com.openai.models.responses.ResponseUsage;
import com.openai.core.ObjectMappers;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

final class OpenAiResponseMapper {
    /**
     * Use the SDK mapper so generated response models retain only wire fields.
     */
    private static final ObjectMapper JSON = ObjectMappers.jsonMapper();

    private OpenAiResponseMapper() {
    }

    static ModelResponse map(Response response, ModelCallContext context, String selectedModel, String routeFingerprint) {
        if (response == null) {
            throw new IllegalArgumentException("OpenAI returned no Response");
        }
        Optional<String> providerResponseId = optionalResponseId(response);
        ResponseStatus.Value rawStatus =
                response.status().map(ResponseStatus::value).orElse(ResponseStatus.Value._UNKNOWN);
        if (rawStatus == ResponseStatus.Value.FAILED) {
            throw OpenAiFailures.providerResponseFailure(providerResponseId, usage(response.usage()));
        }
        if (response.output().size() > OpenAiResponsesModel.MAX_CONTINUATION_ITEMS) {
            throw new IllegalArgumentException("OpenAI response exceeds the continuation output item limit");
        }
        response = normalizeTerminalResponse(response, context);
        String responseId = requireText(response.id(), "response ID");
        String actualModel = responseModel(response.model());

        var assistant = new OpenAiAssistantOutput();
        List<ToolCall> calls = new ArrayList<>();
        for (ResponseOutputItem item : response.output()) {
            if (item.isReasoning()) {
                if (item
                    .asReasoning()
                    .encryptedContent()
                    .filter(value -> !value.isBlank())
                    .isEmpty()) {
                    throw new IllegalArgumentException(
                            "OpenAI stateless reasoning output has no encrypted continuation content");
                }
                continue;
            }
            if (item.isMessage()) {
                assistant.accept(item.asMessage());
                continue;
            }
            if (item.isFunctionCall()) {
                if (calls.size() >= 4_096) {
                    throw new IllegalArgumentException("OpenAI returned more than 4096 Tool calls");
                }
                ResponseFunctionToolCall call = item.asFunctionCall();
                String callId = requireText(call.callId(), "Tool call ID");
                calls.add(
                        new ToolCall(ToolCallId.of(callId), requireText(call.name(), "Tool name"), call.arguments(),
                                call
                                    .id()
                                    .filter(value -> !value.isBlank())
                                    .map(value -> Map.of("openai.output.item.id", value))
                                    .orElseGet(Map::of)));
                continue;
            }
            if (item.isCustomToolCall()) {
                if (calls.size() >= 4_096) {
                    throw new IllegalArgumentException("OpenAI returned more than 4096 Tool calls");
                }
                ResponseCustomToolCall call = item.asCustomToolCall();
                String callId = requireText(call.callId(), "Tool call ID");
                calls.add(ToolCall.freeForm(ToolCallId.of(callId), requireText(call.name(), "Tool name"), call.input(),
                        call
                            .id()
                            .filter(value -> !value.isBlank())
                            .map(value -> Map.of("openai.output.item.id", value))
                            .orElseGet(Map::of)));
                continue;
            }
            throw new IllegalArgumentException("OpenAI returned an unrequested output item type");
        }
        String text = assistant.text();
        if (text.isEmpty() && calls.isEmpty() && rawStatus != ResponseStatus.Value.INCOMPLETE) {
            throw new IllegalArgumentException("OpenAI returned no visible output or Tool call");
        }

        AgentMessage message = AgentMessage.assistantWithContinuation(MessageId.of(assistant.messageId(responseId)),
                text, calls,
                new ProviderContinuation(OpenAiResponsesModel.PROVIDER_ID, Optional.of(selectedModel),
                        OpenAiResponsesModel.CONTINUATION_PROTOCOL, continuationPayload(response),
                        Optional.of(routeFingerprint)));
        ModelResponseStatus status = assistant.refused() ? ModelResponseStatus.REJECTED : status(rawStatus);
        if (status == ModelResponseStatus.COMPLETE && (assistant.commentaryOnly() && calls.isEmpty()
                || response.output().stream().anyMatch(item -> !consistentWithCompletion(item)))) {
            status = ModelResponseStatus.UNKNOWN;
        }
        String finishReason = assistant.refused() ? "refusal" : rawStatus.name().toLowerCase(Locale.ROOT);
        return new ModelResponse(message, providerResponseId, status, finishReason, usage(response.usage()),
                usageMetadata(response.usage(), actualModel));
    }

    /**
     * Normalizes only identity fields that compatible Responses gateways may
     * omit from the terminal snapshot. Tool call identity and content remain
     * required and are still validated by {@link #map(Response, ModelCallContext)}.
     */
    static Response normalizeTerminalResponse(Response response, ModelCallContext context) {
        Objects.requireNonNull(response, "response");
        Objects.requireNonNull(context, "context");
        String responseId = optionalResponseId(response).orElseGet(() -> localResponseId(context));
        List<ResponseOutputItem> output = new ArrayList<>();
        int index = 0;
        for (ResponseOutputItem item : response.output()) {
            if (item.isFunctionCall()) {
                ResponseFunctionToolCall call = item.asFunctionCall();
                if (optionalFunctionItemId(call).isEmpty()) {
                    String callId = requireText(call.callId(), "Tool call ID");
                    call = call.toBuilder().id("compileflow-output-item-" + callId).build();
                    item = ResponseOutputItem.ofFunctionCall(call);
                }
            } else if (item.isCustomToolCall()) {
                ResponseCustomToolCall call = item.asCustomToolCall();
                if (optionalCustomItemId(call).isEmpty()) {
                    String callId = requireText(call.callId(), "Tool call ID");
                    call = call.toBuilder().id("compileflow-output-item-" + callId).build();
                    item = ResponseOutputItem.ofCustomToolCall(call);
                }
            } else if (item.isMessage()) {
                ResponseOutputMessage message = item.asMessage();
                if (optionalMessageId(message).isEmpty()) {
                    item = ResponseOutputItem.ofMessage(message
                        .toBuilder()
                        .id(responseId + "-message-" + index)
                        .build());
                }
            }
            output.add(item);
            index++;
        }
        return response.toBuilder().id(responseId).output(output).build();
    }

    private static String localResponseId(ModelCallContext context) {
        // A turn is one physical call here; AccountedAgentModel derives a
        // distinct turn for each attempt. A run alone is never an occurrence.
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Independent exact-text frames preserve both tuple boundaries and UTF-16 units.
            ExactTextDigests.updateFramed(digest, context.runId().value());
            ExactTextDigests.updateFramed(digest, context.turnId().value());
            return "compileflow-response-" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static Optional<String> optionalFunctionItemId(ResponseFunctionToolCall call) {
        try {
            return call.id().filter(value -> !value.isBlank());
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<String> optionalCustomItemId(ResponseCustomToolCall call) {
        try {
            return call.id().filter(value -> !value.isBlank());
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<String> optionalMessageId(ResponseOutputMessage message) {
        try {
            return Optional
                .ofNullable(message.id())
                .filter(value -> !value.isBlank());
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    static Optional<String> optionalResponseId(Response response) {
        try {
            return Optional
                .ofNullable(response.id())
                .filter(value -> !value.isBlank());
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    // A terminal envelope does not overrule contradictory item-level evidence.
    // Some compatible endpoints omit item status. Explicit null, malformed,
    // unknown and nonterminal values must never authorize an action.
    private static boolean consistentWithCompletion(ResponseOutputItem item) {
        if (item.isFunctionCall()) {
            var status = item.asFunctionCall()._status();
            return status.isMissing() || status.asKnown().filter(s -> "completed".equals(s.asString())).isPresent();
        }
        if (item.isMessage()) {
            var status = item.asMessage()._status();
            return status.isMissing() || status.asKnown().filter(s -> "completed".equals(s.asString())).isPresent();
        }
        if (item.isReasoning()) {
            var status = item.asReasoning()._status();
            return status.isMissing() || status.asKnown().filter(s -> "completed".equals(s.asString())).isPresent();
        }
        if (item.isCustomToolCall()) {
            var status = item.asCustomToolCall()._additionalProperties().get("status");
            return status == null || status.asString().filter("completed"::equals).isPresent();
        }
        return false;
    }

    private static ModelResponseStatus status(ResponseStatus.Value status) {
        return switch (status) {
            case COMPLETED -> ModelResponseStatus.COMPLETE;
            case INCOMPLETE -> ModelResponseStatus.INCOMPLETE;
            case CANCELLED, FAILED, IN_PROGRESS, QUEUED, _UNKNOWN -> ModelResponseStatus.UNKNOWN;
        };
    }

    static ModelUsage usage(Optional<ResponseUsage> usage) {
        return usage
            .map(value -> ModelUsage.tokens(value.inputTokens(), value.outputTokens()))
            .orElseGet(ModelUsage::unreported);
    }

    private static Map<String, String> usageMetadata(Optional<ResponseUsage> usage, String actualModel) {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("openai.model", actualModel);
        metadata.put("openai.api", "responses");
        usage.ifPresent(value -> {
            value
                .inputTokensDetails()
                ._cachedTokens()
                .asKnown()
                .ifPresent(tokens -> metadata.put("openai.cached_input_tokens", Long.toString(tokens)));
            value
                .inputTokensDetails()
                ._cacheWriteTokens()
                .asKnown()
                .ifPresent(tokens -> metadata.put("openai.cache_write_input_tokens", Long.toString(tokens)));
            value
                .outputTokensDetails()
                ._reasoningTokens()
                .asKnown()
                .ifPresent(tokens -> metadata.put("openai.reasoning_output_tokens", Long.toString(tokens)));
        });
        return Map.copyOf(metadata);
    }

    private static String requireText(String value, String description) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("OpenAI returned no stable " + description);
        }
        return value;
    }

    private static String responseModel(ResponsesModel model) {
        return model
            .string()
            .or(() -> model.chat().flatMap(value -> value._value().asKnown()))
            .or(() -> model.only().flatMap(value -> value._value().asKnown()))
            .map(value -> requireText(value, "response model"))
            .orElseThrow(() -> new IllegalArgumentException("OpenAI returned no stable response model"));
    }

    private static String continuationPayload(Response response) {
        try {
            return JSON.writeValueAsString(response.output());
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("OpenAI output items could not be retained for stateless replay", invalid);
        }
    }
}
