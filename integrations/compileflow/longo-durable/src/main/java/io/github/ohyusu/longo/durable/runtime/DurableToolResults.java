package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;

/** Validates successful Tool observations before they enter durable evidence. */
final class DurableToolResults {
    private DurableToolResults() {}

    static ToolResult validate(Tool tool, ToolResult result, OfflineJsonSchemaValidator jsonSchemas) {
        if (result.outcome() != ToolResult.Outcome.SUCCEEDED) {
            return result;
        }
        OfflineJsonSchemaValidator.Validation validation =
                jsonSchemas.validateToolResult(tool.spec(), result.structuredJson());
        if (validation.valid()) {
            return tool.spec().outputJsonSchema().isPresent() ? ToolResult.accepted(result) : result;
        }
        return ToolResult.rejected(result,
                result.structuredJson().isEmpty() ? "TOOL_OUTPUT_MISSING" : "TOOL_OUTPUT_INVALID",
                validation.explanation());
    }
}
