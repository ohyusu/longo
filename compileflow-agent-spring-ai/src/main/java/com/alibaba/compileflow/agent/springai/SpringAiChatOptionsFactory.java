package com.alibaba.compileflow.agent.springai;

import com.alibaba.compileflow.agent.api.model.ModelRequest;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;

/** Provider-aware escape hatch that keeps namespaced options out of the core. */
@FunctionalInterface
public interface SpringAiChatOptionsFactory {

    ChatOptions create(
            ModelRequest request,
            List<ToolCallback> definitionOnlyTools);
}
