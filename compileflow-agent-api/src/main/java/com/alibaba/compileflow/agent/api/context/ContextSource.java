package com.alibaba.compileflow.agent.api.context;

import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;

import java.util.List;
import java.util.concurrent.CompletionStage;

/** Per-turn source of typed context data. */
public interface ContextSource extends RuntimeExtension {

    /** @return whether source failure must stop the provider turn */
    default ContextFailureMode failureMode() {
        return ContextFailureMode.REQUIRED;
    }

    /**
     * Loads fresh context for one provider turn.
     *
     * @param context bounded turn facts
     * @return context items to project into the provider request
     */
    CompletionStage<List<ContextItem>> load(ContextSourceContext context);
}
