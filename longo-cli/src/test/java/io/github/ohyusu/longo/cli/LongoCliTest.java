package io.github.ohyusu.longo.cli;

import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;

class LongoCliTest {
    @Test
    void failedRunsKeepStderrAnEventOnlyStream() {
        var client = invocation();
        assertThat(client.cli.execute(List.of("run", "--app", TestApplication.class.getName(),
                "--events", "fail-fixture"))).isEqualTo(1);
        assertThat(client.error()).contains("\"code\":\"run.failed\"");
        assertThat(client.error().lines().toList()).allSatisfy(line ->
                assertThat(line).startsWith("{").endsWith("}").contains("\"code\":"));
        var human = invocation();
        assertThat(human.cli.execute(List.of("run", "--app", TestApplication.class.getName(),
                "fail-fixture"))).isEqualTo(1);
        assertThat(human.error()).contains("termination=", "reasonCode=");
    }

    @Test
    void doctorReportsRuntimePackageVersionWithoutAStaleSnapshotLiteral() {
        Invocation invocation = invocation();

        int code = invocation.cli.execute(List.of("doctor"));

        assertThat(code).isZero();
        assertThat(invocation.output())
            .contains("longo-cli=development")
            .contains("runtime.compatible=true")
            .doesNotContain("0.1.0-SNAPSHOT");
    }

    @Test
    void runsExplicitClasspathApplicationAndStreamsKernelEvents() {
        Invocation invocation = invocation();

        int code = invocation.cli.execute(List.of("run", "--app", TestApplication.class.getName(), "--events", "hello",
                "agent"));

        assertThat(code).isZero();
        assertThat(invocation.output()).contains("answer: hello agent");
        assertThat(invocation.error())
            .contains("\"schemaVersion\":" + AgentEvent.CURRENT_SCHEMA_VERSION)
            .contains("\"code\":\"run.started\"")
            .contains("\"code\":\"run.completed\"")
            .contains("\"attributes\":{");
        String expectedDigest = "a5d0f3efb9b9b6afee47fcf1336ca92ba907f0c35dc08a1e71559841e14195df";
        assertThat(invocation.error())
            .contains("\"contentDigestVersion\":\"compileflow.message-content.v2\"")
            .contains("\"contentSha256\":\"" + expectedDigest + "\"");
    }

    @Test
    void reportsFailureWhenTheEventSinkCannotDeliverEvents() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        LongoCli cli = new LongoCli(new PrintStream(output, true, StandardCharsets.UTF_8),
                failingStream(), LongoCliTest.class.getClassLoader());

        assertThat(cli.execute(List.of("run", "--app", TestApplication.class.getName(),
                "--events", "hello"))).isEqualTo(1);
        assertThat(output.size()).isZero();
    }

    @Test
    void reportsFailureWhenTheFinalResultCannotBeWritten() {
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        LongoCli cli = new LongoCli(failingStream(),
                new PrintStream(error, true, StandardCharsets.UTF_8), LongoCliTest.class.getClassLoader());

        assertThat(cli.execute(List.of("run", "--app", TestApplication.class.getName(), "hello"))).isEqualTo(1);
        assertThat(error.toString(StandardCharsets.UTF_8)).contains("could not write the Agent result");
    }

    private static PrintStream failingStream() {
        return new PrintStream(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw new IOException("fixture output failure");
            }
        }, true, StandardCharsets.UTF_8);
    }

    @Test
    void explainsStableDefinitionWithoutCallingModel() {
        Invocation invocation = invocation();

        int code = invocation.cli.execute(List.of("explain", "--app", TestApplication.class.getName()));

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
        return new Invocation(new LongoCli(new PrintStream(output, true, StandardCharsets.UTF_8),
                        new PrintStream(error, true, StandardCharsets.UTF_8),
                        LongoCliTest.class.getClassLoader()), output, error);
    }

    public static final class TestApplication implements AgentApplication {
        public TestApplication() {
        }

        @Override
        public Agent agent() {
            return Agent
                .builder()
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
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            String input = request
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.USER)
                .reduce((first, second) -> second)
                .orElseThrow()
                .requireTextOnly();
            if ("fail-fixture".equals(input)) {
                return CompletableFuture.failedFuture(new IllegalStateException("fixture failure"));
            }
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "answer_1"), "answer: " + input, List.of())));
        }
    }

    private record Invocation(LongoCli cli, ByteArrayOutputStream outputBytes,
            ByteArrayOutputStream errorBytes) {
        private String output() {
            return outputBytes.toString(StandardCharsets.UTF_8);
        }

        private String error() {
            return errorBytes.toString(StandardCharsets.UTF_8);
        }
    }
}
