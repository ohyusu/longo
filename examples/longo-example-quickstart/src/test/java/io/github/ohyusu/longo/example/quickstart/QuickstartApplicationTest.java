package io.github.ohyusu.longo.example.quickstart;

import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.core.AgentRunners;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class QuickstartApplicationTest {
    @Test
    void runsCompleteOwnedToolLoop() {
        QuickstartApplication application = new QuickstartApplication();
        try (var runner = AgentRunners.create()) {
            var result = runner.run(application.agent(), AgentRequest.text("status of A-1"));
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("Order A-1 is paid.");
            assertThat(result.messages())
                .filteredOn(message -> message.role() == MessageRole.TOOL)
                .singleElement()
                .satisfies(message -> assertThat(message.toolResultPayload().orElseThrow().structuredJson())
                    .contains("{\"id\":\"A-1\",\"status\":\"PAID\"}"));
        }
    }

    @Test
    void runsMinimalTextExample() {
        assertThat(MinimalTextAgent.run().text()).isEqualTo("Hello from Longo.");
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
            .hasValueSatisfying(output -> assertThat(output.json()).isEqualTo("{\"label\":\"POSITIVE\"}"));
    }

    @Test
    void runsFinalAdmissionExample() {
        var result = FinalizationAgent.run();
        assertThat(result.termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(result.text()).isEmpty();
        assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("admission.example-protected-text");
    }
}
