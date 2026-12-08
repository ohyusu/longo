package io.github.ohyusu.longo.core.causal;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.UsageEvidencePolicy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Exact input, output, and usage accounting at the Provider trust boundary.
 */
public final class AgentModelBudget {
    private AgentModelBudget() {
    }

    /**
     * Applies the complete Provider request character and message budgets.
     *
     * @param request exact Provider request
     * @param budget run budgets
     */
    public static void enforceInput(ModelRequest request, RunLimits budget) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(budget, "budget");
        if (request.messages().size() > budget.maxInputMessages()) {
            throw budgetFailure("budget.input-messages", "Model input message budget was exhausted");
        }
        long characters = 0;
        for (AgentMessage message : request.messages()) {
            try {
                characters = addInput(characters, messageCharacters(message), budget);
            } catch (ArithmeticException overflow) {
                throw budgetFailure("budget.input-characters", "Model input character budget was exhausted");
            }
        }
        for (ModelTool tool : request.tools()) {
            characters = addInput(characters,
                    (long) tool.name().length() + tool.description().length() + inputContractUnits(tool.inputContract())
                    + tool.outputSchemaDialect().uri().length(), budget);
            if (tool.outputJsonSchema().isPresent()) {
                characters = addInput(characters, tool.outputJsonSchema().orElseThrow().length(), budget);
            }
        }
        if (request.outputSchema().isPresent()) {
            JsonOutputSchema schema = request.outputSchema().orElseThrow();
            characters = addInput(characters,
                    (long) schema.name().length() + schema.description().length() + schema.schema().length()
                    + schema.dialect().uri().length(), budget);
        }
        addOptionMap(characters, request.options(), budget);
    }

    static long reserveOutput(long current, ModelResponse response, RunLimits budget) {
        return addOutput(current, outputCharacters(response), budget);
    }

    /**
     * Measures the complete observed response before checking cumulative adoption limits.
     *
     * @param response exact observed Provider response
     * @return accounted output units, including message content and response metadata
     */
    public static long outputCharacters(ModelResponse response) {
        AgentMessage message = Objects.requireNonNull(response, "response").message();
        try {
            long units = messageCharacters(message);
            units = Math.addExact(units, response.providerResponseId().map(String::length).orElse(0));
            units = Math.addExact(units, (long) response.status().name().length() + response.finishReason().length());
            return Math.addExact(units, stringMapUnits(response.metadata()));
        } catch (ArithmeticException overflow) {
            throw budgetFailure("budget.output-characters", "Model output character budget was exhausted");
        }
    }

    /**
     * Measures one immutable message using the same units as Provider admission.
     * Text and metadata use UTF-16 characters; embedded resources use bytes.
     * This measurement is not a JVM heap quota and does not choose a queue limit.
     *
     * @param message exact message, including identity, metadata and resource data
     * @return complete accounted message units
     * @throws ArithmeticException if the accounted size cannot fit in a long
     * @hidden
     */
    public static long messageCharacters(AgentMessage message) {
        Objects.requireNonNull(message, "message");
        long units = Math.addExact((long) message.id().value().length() + message.role().name().length(),
                messageUnits(message));
        if (message.inResponseTo().isPresent()) {
            units = Math.addExact(units, message.inResponseTo().orElseThrow().value().length());
        }
        if (message.providerContinuation().isPresent()) {
            var continuation = message.providerContinuation().orElseThrow();
            units = Math.addExact(units, (long) continuation.providerId().length() + continuation.protocol().length()
                    + continuation.payload().length() + continuation.modelId().map(String::length).orElse(0)
                    + continuation.routeFingerprint().map(String::length).orElse(0));
        }
        for (ToolCall call : message.toolCalls()) {
            units = Math.addExact(units,
                    (long) call.id().value().length() + call.toolName().length() + call.input().raw().length());
            units = Math.addExact(units, stringMapUnits(call.metadata()));
        }
        if (message.toolResult().isPresent()) {
            var fact = message.toolResult().orElseThrow();
            units = Math.addExact(units, (long) fact.toolName().length() + fact.outcome().name().length()
                    + fact.admission().name().length() + fact.disposition().name().length()
                    + fact.errorCode().length() + fact.admissionCode().length());
        }
        return Math.addExact(units, stringMapUnits(message.metadata()));
    }

    private static long stringMapUnits(Map<String, String> values) {
        long units = 0;
        for (var entry : values.entrySet()) units = Math.addExact(units, (long) entry.getKey().length() + entry.getValue().length());
        return units;
    }

    private static long messageUnits(AgentMessage message) {
        long units = 0;
        for (MessageContent part : message.content()) {
            units = Math.addExact(units,
                    part instanceof MessageContent.Text text
                    ? text.value().length()
                    : resourceUnits(((MessageContent.Resource) part).descriptor()));
        }
        if (message.toolResultPayload().isPresent()) {
            ToolResultPayload payload = message.toolResultPayload().orElseThrow();
            for (ToolResultPayload.Part part : payload.parts()) {
                units = Math.addExact(units,
                        part instanceof ToolResultPayload.Text text
                        ? text.value().length()
                        : resourceUnits(((ToolResultPayload.Resource) part).descriptor()));
            }
            units = Math.addExact(units, payload.structuredJson().map(String::length).orElse(0));
        }
        return units;
    }

    private static long resourceUnits(ResourceDescriptor descriptor) {
        long units = descriptor.mediaType().length() + descriptor.name().map(String::length).orElse(0);
        if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
            return Math.addExact(units, embedded.byteLength());
        }
        if (descriptor instanceof ResourceDescriptor.Reference reference) {
            long referenceUnits = (long) reference.uri().toString().length()
                    + reference.expiresAt().map(expiry -> expiry.toString().length()).orElse(0);
            return Math.addExact(units, referenceUnits);
        }
        ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) descriptor;
        return Math.addExact(units, (long) provider.providerId().length() + provider.resourceId().length());
    }

    private static long inputContractUnits(ToolInputContract contract) {
        if (contract instanceof ToolInputContract.JsonSchema json) {
            return (long) json.schema().length() + json.dialect().uri().length();
        }
        ToolInputContract.FreeForm freeForm = (ToolInputContract.FreeForm) contract;
        return freeForm
            .grammar()
            .map(grammar -> (long) grammar.syntax().name().length() + grammar.definition().length())
            .orElse(0L);
    }

    /**
     * Checks original Run limits against retained observed usage before adoption.
     *
     * @param budget original Run limits and required usage evidence policy
     * @param usage retained cumulative usage with its reporting completeness
     * @param outputCharacters cumulative accounted output units
     */
    public static void enforceUsage(RunLimits budget, ModelUsage usage, long outputCharacters) {
        if (budget.usageEvidencePolicy() == UsageEvidencePolicy.REQUIRE_COMPLETE && !usage.complete()) {
            throw failure(RunTermination.LIMIT_UNVERIFIABLE, "budget.usage-unreported",
                    "Provider usage evidence is incomplete");
        }
        if (budget.usageEvidencePolicy() == UsageEvidencePolicy.REQUIRE_TOKEN_COUNTS
                && (!usage.inputTokensReported() || !usage.outputTokensReported())) {
            throw failure(RunTermination.LIMIT_UNVERIFIABLE, "budget.tokens-unreported",
                    "Provider token usage evidence is incomplete");
        }
        if (usage.inputTokens() > budget.maxInputTokens()) {
            throw budgetFailure("budget.input-tokens", "Input token budget was exhausted");
        }
        if (usage.outputTokens() > budget.maxOutputTokens()) {
            throw budgetFailure("budget.output-tokens", "Output token budget was exhausted");
        }
        if (outputCharacters > budget.maxOutputCharacters()) {
            throw budgetFailure("budget.output-characters", "Model output character budget was exhausted");
        }
        if (usage.cost().compareTo(budget.maxCost()) > 0) {
            throw budgetFailure("budget.cost", "Model cost budget was exhausted");
        }
    }

    private static long addOptionMap(long current, Map<String, Object> values, RunLimits budget) {
        long next = current;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            next = addInput(next, entry.getKey().length(), budget);
            next = addOptionValue(next, entry.getValue(), budget);
        }
        return next;
    }

    private static long addOptionValue(long current, Object value, RunLimits budget) {
        if (value instanceof String text) {
            return addInput(current, text.length(), budget);
        }
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> values = (Map<String, Object>) map;
            return addOptionMap(current, values, budget);
        }
        if (value instanceof List<?> values) {
            long next = current;
            for (Object item : values) {
                next = addOptionValue(next, item, budget);
            }
            return next;
        }
        return addInput(current, value.toString().length(), budget);
    }

    private static long addInput(long current, long increment, RunLimits budget) {
        return add(current, increment, budget.maxInputCharacters(), "budget.input-characters",
                "Model input character budget was exhausted");
    }

    private static long addOutput(long current, long increment, RunLimits budget) {
        return add(current, increment, budget.maxOutputCharacters(), "budget.output-characters",
                "Model output character budget was exhausted");
    }

    private static long add(long current, long increment, long limit, String reasonCode, String message) {
        long next;
        try {
            next = Math.addExact(current, increment);
        } catch (ArithmeticException overflow) {
            throw budgetFailure(reasonCode, message);
        }
        if (next > limit) {
            throw budgetFailure(reasonCode, message);
        }
        return next;
    }

    private static AgentLoopState.Failure budgetFailure(String reasonCode, String message) {
        return failure(RunTermination.LIMIT_REACHED, reasonCode, message);
    }

    private static AgentLoopState.Failure failure(RunTermination termination, String reasonCode, String message) {
        return new AgentLoopState.Failure(termination, reasonCode, message);
    }
}
