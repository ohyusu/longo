package io.github.ohyusu.longo.example.quickstart;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class QuickstartReuseRegressionTest {
    @Test
    void reusedAgentStartsACompleteToolLoopForEachIndependentRun() throws Exception {
        Agent agent = new QuickstartApplication().agent();
        try (AgentRunner runner = AgentRunners.create()) {
            AgentResult first = run(runner, agent, "What is the status of order A-1?");
            List<String> firstCalls = assertCurrentInputToolLoop(first);
            AgentResult second = run(runner, agent, "Check the status of order A-1 again.");

            assertThat(second.runId()).isNotEqualTo(first.runId());
            assertThat(assertCurrentInputToolLoop(second)).doesNotContainAnyElementsOf(firstCalls);
        }
    }

    @Test
    void retainedConversationStartsANewToolLoopForTheNextUserInput() throws Exception {
        Agent agent = new QuickstartApplication().agent();
        try (AgentRunner runner = new SessionAgentRunner(SessionId.of("quickstart-reuse"),
                new InMemorySessionStore(), AgentRunnerOptions.defaults())) {
            AgentResult first = run(runner, agent, "What is the status of order A-1?");
            List<String> firstCalls = assertCurrentInputToolLoop(first);
            AgentResult second = run(runner, agent, "Check the status of order A-1 again.");

            assertThat(second.runId()).isNotEqualTo(first.runId());
            assertThat(assertCurrentInputToolLoop(second)).doesNotContainAnyElementsOf(firstCalls);
            assertThat(second.messages()).extracting(message -> message.id().value()).doesNotHaveDuplicates();
            assertThat(second.messages().stream().flatMap(message -> message.toolCalls().stream())
                    .map(call -> call.id().value()).toList()).doesNotHaveDuplicates();
        }
    }

    private static AgentResult run(AgentRunner runner, Agent agent, String prompt) throws Exception {
        return runner.runAsync(agent, AgentRequest.text(prompt)).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static List<String> assertCurrentInputToolLoop(AgentResult result) {
        assertThat(result.termination()).as("terminal failure: %s", result.terminalFailure())
                .isEqualTo(RunTermination.COMPLETED);
        assertThat(result.text()).isEqualTo("Order A-1 is paid.");
        int lastUser = -1;
        for (int index = 0; index < result.messages().size(); index++) {
            if (result.messages().get(index).role() == MessageRole.USER) {
                lastUser = index;
            }
        }
        assertThat(lastUser).isNotNegative();
        List<AgentMessage> current = result.messages().subList(lastUser + 1, result.messages().size());
        assertThat(current).filteredOn(message -> message.role() == MessageRole.TOOL)
                .singleElement().satisfies(message -> assertThat(
                        message.toolResultPayload().orElseThrow().structuredJson())
                        .contains("{\"id\":\"A-1\",\"status\":\"PAID\"}"));
        List<String> calls = current.stream().flatMap(message -> message.toolCalls().stream())
                .map(call -> call.id().value()).toList();
        assertThat(calls).hasSize(1);
        return calls;
    }
}
