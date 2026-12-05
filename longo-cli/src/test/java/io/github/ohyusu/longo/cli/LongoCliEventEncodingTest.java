package io.github.ohyusu.longo.cli;

import io.github.ohyusu.longo.api.Agent;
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
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;

class LongoCliEventEncodingTest {
    private static final String SUPPLEMENTARY = new String(Character.toChars(0x1F642));
    private static final String SPECIAL_TEXT = "ASCII" + '"' + '\\' + '\b' + '\f' + '\n' + '\r' + '\t'
            + (char) 0x01 + "-" + SUPPLEMENTARY + "-end";
    private static final String ESCAPED_SPECIAL_PREFIX =
            "ASCII" + "\\\"" + "\\\\" + "\\b" + "\\f" + "\\n" + "\\r" + "\\t" + "\\u0001-";

    @Test
    void preservesUnpairedSurrogatesInRealRunStartedEventAttributes() {
        Invocation invocation = invocation();

        int code = invocation.cli.execute(List.of("run", "--app", LoneSurrogateApplication.class.getName(),
                "--events", "hello"));

        assertThat(code).isZero();
        assertThat(invocation.runStarted())
            .contains("\"agentVersion\":\"version-\\ud800\"")
            .contains("\"modelId\":\"model-\\udc00\"");
    }

    @Test
    void preservesSupplementaryCharactersAndExistingJsonEscapesInRealRunStartedEventAttributes() {
        Invocation invocation = invocation();

        int code = invocation.cli.execute(List.of("run", "--app", WellFormedApplication.class.getName(),
                "--events", "hello"));

        assertThat(code).isZero();
        String started = invocation.runStarted();
        assertSpecialAttribute(started, "agentVersion", "version-");
        assertSpecialAttribute(started, "modelId", "model-");
    }

    private static void assertSpecialAttribute(String event, String name, String prefix) {
        String expectedPrefix = "\"" + name + "\":\"" + prefix + ESCAPED_SPECIAL_PREFIX;
        String rawPair = expectedPrefix + SUPPLEMENTARY + "-end\"";
        String escapedPair = expectedPrefix + "\\ud83d\\ude42-end\"";
        assertThat(event.contains(rawPair) || event.contains(escapedPair))
            .as("complete %s value retains ASCII, JSON escapes and the supplementary character", name)
            .isTrue();
    }

    private static Invocation invocation() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        LongoCli cli = new LongoCli(
                new PrintStream(output, true, StandardCharsets.UTF_8),
                new PrintStream(error, true, StandardCharsets.UTF_8),
                LongoCliEventEncodingTest.class.getClassLoader());
        return new Invocation(cli, error);
    }

    private static Agent agent(String version, String modelId) {
        return Agent.builder()
            .id("cli-event-encoding")
            .version(version)
            .instructions("Answer the user")
            .model(new EchoModel(modelId))
            .build();
    }

    public static final class LoneSurrogateApplication implements AgentApplication {
        public LoneSurrogateApplication() {
        }

        @Override
        public Agent agent() {
            return LongoCliEventEncodingTest.agent(
                    "version-" + (char) 0xD800, "model-" + (char) 0xDC00);
        }
    }

    public static final class WellFormedApplication implements AgentApplication {
        public WellFormedApplication() {
        }

        @Override
        public Agent agent() {
            return LongoCliEventEncodingTest.agent("version-" + SPECIAL_TEXT, "model-" + SPECIAL_TEXT);
        }
    }

    private static final class EchoModel implements AgentModel {
        private final String id;

        private EchoModel(String id) {
            this.id = id;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("answer_1"), "answer: hello", List.of())));
        }
    }

    private record Invocation(LongoCli cli, ByteArrayOutputStream errorBytes) {
        private String runStarted() {
            List<String> started = errorBytes.toString(StandardCharsets.UTF_8)
                .lines()
                .filter(line -> line.contains("\"code\":\"run.started\""))
                .toList();
            assertThat(started).hasSize(1);
            return started.get(0);
        }
    }
}
