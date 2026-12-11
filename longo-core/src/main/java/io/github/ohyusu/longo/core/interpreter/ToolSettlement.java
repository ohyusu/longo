package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.causal.ToolResultSemantics;

record ToolSettlement(AgentMessage message, ToolResult result, RuntimeException failure,
        ToolResultSemantics.Complete completion) {}
