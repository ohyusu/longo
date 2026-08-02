package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Final JSON value that has passed the agent's declared output schema. */
public record StructuredOutput(String schemaName, String json) {

    public StructuredOutput {
        schemaName = AgentApiValues.requireText(
                schemaName, "schemaName", 128);
        json = AgentApiValues.requireText(json, "json", 4_194_304);
    }
}
