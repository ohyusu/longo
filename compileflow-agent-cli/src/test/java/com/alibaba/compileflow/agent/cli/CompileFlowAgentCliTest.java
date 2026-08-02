package com.alibaba.compileflow.agent.cli;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class CompileFlowAgentCliTest {

    @Test
    void runsExplicitClasspathApplicationAndStreamsKernelEvents() {
        Invocation invocation = invocation();

        int code = invocation.cli.execute(List.of(
                "run",
                "--app",
                TestApplication.class.getName(),
                "--events",
                "hello",
                "agent"));

        assertThat(code).isZero();
        assertThat(invocation.output()).contains("answer: hello agent");
        assertThat(invocation.error())
                .contains("code=run.started")
                .contains("code=run.completed");
    }

    @Test
    void explainsStableDefinitionWithoutCallingModel() {
        Invocation invocation = invocation();

        int code = invocation.cli.execute(List.of(
                "explain",
                "--app",
                TestApplication.class.getName()));

        assertThat(code).isZero();
        assertThat(invocation.output())
                .contains("agent=cli-test@1.0.0")
                .contains("model=cli-model")
                .contains("tools=0")
                .contains("structuredOutput.dialect=none")
                .contains("budget.providerTurns=")
                .contains("budget.usagePolicy=BEST_EFFORT");
    }

    private static Invocation invocation() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        return new Invocation(
                new CompileFlowAgentCli(
                        new PrintStream(output, true, StandardCharsets.UTF_8),
                        new PrintStream(error, true, StandardCharsets.UTF_8),
                        CompileFlowAgentCliTest.class.getClassLoader()),
                output,
                error);
    }

    public static final class TestApplication implements AgentApplication {

        public TestApplication() {
        }

        @Override
        public Agent agent() {
            return Agent.builder()
                    .id("cli-test")
                    .version("1.0.0")
                    .instructions("Answer the user")
                    .model(new EchoModel())
                    .build();
        }
    }

    private static final class EchoModel implements AgentModel {

        @Override
        public String id() {
            return "cli-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            String input = request.messages().stream()
                    .filter(message -> message.role()
                            == com.alibaba.compileflow.agent.api.message.MessageRole.USER)
                    .reduce((first, second) -> second)
                    .orElseThrow()
                    .text();
            return CompletableFuture.completedFuture(
                    ModelResponse.completed(AgentMessage.assistant(
                            MessageId.of("answer_1"),
                            "answer: " + input,
                            List.of())));
        }
    }

    private record Invocation(
            CompileFlowAgentCli cli,
            ByteArrayOutputStream outputBytes,
            ByteArrayOutputStream errorBytes) {

        private String output() {
            return outputBytes.toString(StandardCharsets.UTF_8);
        }

        private String error() {
            return errorBytes.toString(StandardCharsets.UTF_8);
        }
    }
}
