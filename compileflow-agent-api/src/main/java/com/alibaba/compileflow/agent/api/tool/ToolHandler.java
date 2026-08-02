package com.alibaba.compileflow.agent.api.tool;

import java.util.concurrent.CompletionStage;

/** Executable binding of a declared tool. */
@FunctionalInterface
public interface ToolHandler {

    CompletionStage<ToolResult> execute(
            ToolInvocation invocation,
            ToolExecutionContext context);
}
