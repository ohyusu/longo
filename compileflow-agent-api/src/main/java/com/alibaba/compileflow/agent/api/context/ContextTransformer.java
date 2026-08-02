package com.alibaba.compileflow.agent.api.context;

import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;
import com.alibaba.compileflow.agent.api.message.AgentMessage;

import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Stable, control-affecting extension invoked before each provider turn.
 * Governed runners must bind its identity and version in a manifest.
 */
public interface ContextTransformer extends RuntimeExtension {

    /**
     * Projects the provider-visible transcript without mutating session facts.
     *
     * @param messages current provider-visible messages
     * @param context bounded turn facts
     * @return transformed provider-visible messages
     */
    CompletionStage<List<AgentMessage>> transform(
            List<AgentMessage> messages,
            ContextTransformContext context);
}
