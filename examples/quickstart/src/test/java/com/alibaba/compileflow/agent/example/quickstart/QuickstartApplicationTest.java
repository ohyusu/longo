package com.alibaba.compileflow.agent.example.quickstart;

import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.core.AgentRunners;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QuickstartApplicationTest {

    @Test
    void runsCompleteOwnedToolLoop() {
        QuickstartApplication application = new QuickstartApplication();
        try (var runner = AgentRunners.local()) {
            var result = runner.run(
                    application.agent(),
                    AgentRequest.text("status of A-1"));
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("Order A-1 is paid.");
            assertThat(result.messages())
                    .filteredOn(message -> message.role() == MessageRole.TOOL)
                    .singleElement()
                    .satisfies(message -> assertThat(message.structuredJson())
                            .contains("{\"id\":\"A-1\",\"status\":\"PAID\"}"));
        }
    }

    @Test
    void runsMinimalTextExample() {
        assertThat(MinimalTextAgent.run().text())
                .isEqualTo("Hello from CompileFlow Agent.");
    }

    @Test
    void runsStreamingExample() {
        var run = StreamingAgent.run();
        assertThat(run.deltas()).containsExactly("Hello", " stream");
        assertThat(run.result().text()).isEqualTo("Hello stream");
    }

    @Test
    void runsStatefulSessionExample() {
        assertThat(StatefulAgent.run().text()).isEqualTo("user-messages=2");
    }

    @Test
    void runsStructuredOutputExample() {
        assertThat(StructuredOutputAgent.run().structuredOutput())
                .hasValueSatisfying(output -> assertThat(output.json())
                        .isEqualTo("{\"label\":\"POSITIVE\"}"));
    }

    @Test
    void runsOutputGuardrailExample() {
        var result = GuardrailedAgent.run();
        assertThat(result.termination())
                .isEqualTo(RunTermination.GUARDRAIL_REJECTED);
        assertThat(result.text()).isEmpty();
        assertThat(result.metadata())
                .containsEntry("reasonCode", "guardrail.example-secret");
    }
}
