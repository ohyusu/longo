package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.model.ModelRequest;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.tool.ToolCallback;
import java.util.List;

/**
 * Provider-aware escape hatch that keeps namespaced options out of the core.
 */
@FunctionalInterface
public interface SpringAiChatOptionsFactory {
    /**
     * Projects a bounded provider-neutral request into provider-specific options.
     * Definition callbacks must remain definition-only: Longo owns
     * all tool execution.
     *
     * @param request authoritative provider request
     * @param definitionOnlyTools callbacks exposing tool definitions only
     * @return complete Spring AI options for this call
     */
    ChatOptions create(ModelRequest request, List<ToolCallback> definitionOnlyTools);
}
