package com.alibaba.compileflow.agent.example.quickstart;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.guardrail.GuardrailDecision;
import com.alibaba.compileflow.agent.api.guardrail.Guardrails;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.core.AgentRunners;
import com.alibaba.compileflow.agent.core.LocalAgentRunnerOptions;

/** Minimal output tripwire without a generic middleware pipeline. */
public final class GuardrailedAgent {

    private GuardrailedAgent() {
    }

    public static AgentResult run() {
        Agent agent = Agent.builder()
                .id("guardrailed-agent")
                .instructions("Answer concisely without secrets.")
                .model(new MinimalTextAgent.TextModelAdapter())
                .build();
        LocalAgentRunnerOptions options = LocalAgentRunnerOptions.builder()
                .outputGuardrail(Guardrails.output(
                        "block-example-secret",
                        context -> context.output().text().contains("CompileFlow")
                                ? GuardrailDecision.block(
                                "guardrail.example-secret",
                                "The candidate answer contains protected example text")
                                : GuardrailDecision.pass()))
                .build();
        try (var runner = AgentRunners.local(options)) {
            return runner.run(agent, AgentRequest.text("hello"));
        }
    }

    public static void main(String[] args) {
        AgentResult result = run();
        System.out.println(result.termination() + ": "
                + result.metadata().get("reasonCode"));
    }
}
