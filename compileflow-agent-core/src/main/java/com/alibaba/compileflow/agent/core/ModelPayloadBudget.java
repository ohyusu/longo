package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.UsageBudgetPolicy;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.JsonOutputSchema;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.tool.ToolCall;

import java.util.List;
import java.util.Map;

/** Exact character and usage accounting at the provider trust boundary. */
final class ModelPayloadBudget {

    private ModelPayloadBudget() {
    }

    static long reserveOutput(
            long current,
            ModelResponse response,
            RunBudget budget) {
        AgentMessage message = response.message();
        long next = addOutput(
                current,
                (long) message.id().value().length()
                        + message.role().name().length()
                        + message.text().length(),
                budget);
        if (message.structuredJson().isPresent()) {
            next = addOutput(
                    next,
                    message.structuredJson().orElseThrow().length(),
                    budget);
        }
        if (message.inResponseTo().isPresent()) {
            next = addOutput(
                    next,
                    message.inResponseTo().orElseThrow().value().length(),
                    budget);
        }
        for (ToolCall call : message.toolCalls()) {
            next = addOutput(
                    next,
                    (long) call.id().value().length()
                            + call.toolName().length()
                            + call.argumentsJson().length(),
                    budget);
            next = addStringMap(next, call.metadata(), budget, false);
        }
        next = addStringMap(next, message.metadata(), budget, false);
        if (response.providerResponseId().isPresent()) {
            next = addOutput(
                    next,
                    response.providerResponseId().orElseThrow().length(),
                    budget);
        }
        next = addOutput(next, response.finishReason().length(), budget);
        return addStringMap(next, response.metadata(), budget, false);
    }

    static void enforceUsage(
            RunBudget budget, ModelUsage usage, long outputCharacters) {
        if (budget.usageBudgetPolicy()
                == UsageBudgetPolicy.REQUIRE_COMPLETE
                && !usage.complete()) {
            throw new RunStop(
                    RunTermination.BUDGET_UNVERIFIABLE,
                    "budget.usage-unreported",
                    "Provider usage evidence is incomplete");
        }
        if (budget.usageBudgetPolicy()
                == UsageBudgetPolicy.REQUIRE_TOKEN_COUNTS
                && (!usage.inputTokensReported()
                || !usage.outputTokensReported())) {
            throw new RunStop(
                    RunTermination.BUDGET_UNVERIFIABLE,
                    "budget.tokens-unreported",
                    "Provider token usage evidence is incomplete");
        }
        // Incomplete numeric values remain useful lower bounds. Exceeding a
        // limit is therefore proven even when the final total is unavailable.
        if (usage.inputTokens() > budget.maxInputTokens()) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    "budget.input-tokens",
                    "Input token budget was exhausted");
        }
        if (usage.outputTokens() > budget.maxOutputTokens()) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    "budget.output-tokens",
                    "Output token budget was exhausted");
        }
        if (outputCharacters > budget.maxOutputCharacters()) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    "budget.output-characters",
                    "Model output character budget was exhausted");
        }
        if (usage.cost().compareTo(budget.maxCost()) > 0) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    "budget.cost",
                    "Model cost budget was exhausted");
        }
    }

    static void enforceInput(ModelRequest request, RunBudget budget) {
        if (request.messages().size() > budget.maxInputMessages()) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    "budget.input-messages",
                    "Model input message budget was exhausted");
        }
        long characters = 0;
        for (AgentMessage message : request.messages()) {
            characters = addInput(
                    characters,
                    (long) message.id().value().length()
                            + message.role().name().length()
                            + message.text().length(),
                    budget);
            if (message.structuredJson().isPresent()) {
                characters = addInput(
                        characters,
                        message.structuredJson().orElseThrow().length(),
                        budget);
            }
            if (message.inResponseTo().isPresent()) {
                characters = addInput(
                        characters,
                        message.inResponseTo().orElseThrow().value().length(),
                        budget);
            }
            for (ToolCall call : message.toolCalls()) {
                characters = addInput(
                        characters,
                        (long) call.id().value().length()
                                + call.toolName().length()
                                + call.argumentsJson().length(),
                        budget);
                characters = addStringMap(
                        characters, call.metadata(), budget, true);
            }
            characters = addStringMap(
                    characters, message.metadata(), budget, true);
        }
        for (ModelTool tool : request.tools()) {
            characters = addInput(
                    characters,
                    (long) tool.name().length()
                            + tool.description().length()
                            + tool.inputJsonSchema().length()
                            + tool.schemaDialect().uri().length(),
                    budget);
            if (tool.outputJsonSchema().isPresent()) {
                characters = addInput(
                        characters,
                        tool.outputJsonSchema().orElseThrow().length(),
                        budget);
            }
            characters = addStringMap(
                    characters, tool.metadata(), budget, true);
        }
        if (request.outputSchema().isPresent()) {
            JsonOutputSchema schema = request.outputSchema().orElseThrow();
            characters = addInput(
                    characters,
                    (long) schema.name().length()
                            + schema.description().length()
                            + schema.schema().length()
                            + schema.dialect().uri().length(),
                    budget);
        }
        addOptionMap(characters, request.options(), budget);
    }

    private static long addOptionMap(
            long current, Map<String, Object> values, RunBudget budget) {
        long next = current;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            next = addInput(next, entry.getKey().length(), budget);
            next = addOptionValue(next, entry.getValue(), budget);
        }
        return next;
    }

    private static long addOptionValue(
            long current, Object value, RunBudget budget) {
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

    private static long addStringMap(
            long current,
            Map<String, String> values,
            RunBudget budget,
            boolean input) {
        long next = current;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            long increment = (long) entry.getKey().length()
                    + entry.getValue().length();
            next = input
                    ? addInput(next, increment, budget)
                    : addOutput(next, increment, budget);
        }
        return next;
    }

    private static long addInput(
            long current, long increment, RunBudget budget) {
        return add(
                current,
                increment,
                budget.maxInputCharacters(),
                "budget.input-characters",
                "Model input character budget was exhausted");
    }

    private static long addOutput(
            long current, long increment, RunBudget budget) {
        return add(
                current,
                increment,
                budget.maxOutputCharacters(),
                "budget.output-characters",
                "Model output character budget was exhausted");
    }

    private static long add(
            long current,
            long increment,
            long limit,
            String reasonCode,
            String message) {
        long next;
        try {
            next = Math.addExact(current, increment);
        } catch (ArithmeticException overflow) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    reasonCode,
                    message);
        }
        if (next > limit) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    reasonCode,
                    message);
        }
        return next;
    }
}
