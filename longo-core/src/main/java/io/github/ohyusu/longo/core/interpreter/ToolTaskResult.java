package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.util.Objects;

record ToolTaskResult(ToolCall call, ToolResult result, RuntimeException failure, Error fatal) {
    static ToolTaskResult success(ToolCall call, ToolResult result) {
        return new ToolTaskResult(Objects.requireNonNull(call), Objects.requireNonNull(result), null, null);
    }

    static ToolTaskResult failure(ToolCall call, RuntimeException failure) {
        return new ToolTaskResult(Objects.requireNonNull(call), null, Objects.requireNonNull(failure), null);
    }

    static ToolTaskResult fatal(ToolCall call, Error fatal) {
        return new ToolTaskResult(Objects.requireNonNull(call), null, null, Objects.requireNonNull(fatal));
    }
}
