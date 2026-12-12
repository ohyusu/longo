package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.tool.ToolResult;
import java.util.Objects;

record ToolExecutionObservation(ToolResult committedResult, ToolResult.Outcome handlerOutcome,
        ToolOutputValidationOutcome outputValidation) {
    ToolExecutionObservation {
        committedResult = Objects.requireNonNull(committedResult);
        handlerOutcome = Objects.requireNonNull(handlerOutcome);
        outputValidation = Objects.requireNonNull(outputValidation);
    }

    static ToolExecutionObservation committed(ToolResult result) {
        return new ToolExecutionObservation(result, result.outcome(), ToolOutputValidationOutcome.NOT_APPLICABLE);
    }
}
