package io.github.ohyusu.longo.deepseek;

import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class DeepSeekToolPayloadAdmissionTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resourceToolPayloadIsRejectedBeforeHttpEvenWhenJsonExists(boolean structured) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = ("data: {\"id\":\"reply\",\"model\":\"deepseek-test\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key",
                "deepseek-test", 1024, DeepSeekReasoningEffort.OFF, Duration.ofSeconds(5))) {
            ToolResultPayload payload = ToolResultPayload.of(List.of(
                    new ToolResultPayload.Text("Screenshot evidence"),
                    new ToolResultPayload.Resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3}))),
                    structured ? Optional.of("{\"width\":320}") : Optional.empty());
            ToolCall call = new ToolCall(ToolCallId.of("inspect-call"), "inspect", "{}");
            ModelRequest request = new ModelRequest(List.of(
                    AgentMessage.user(MessageId.of("user"), "Inspect"),
                    AgentMessage.assistantWithContinuation(MessageId.of("assistant"), "", List.of(call),
                            new ProviderContinuation(DeepSeekChatCompletionsModel.PROVIDER_ID,
                                    Optional.of("deepseek-test"), DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL,
                                    "original private continuation", Optional.of(DeepSeekChatCompletionsModel.continuationRouteFingerprint(
                                            URI.create("http://127.0.0.1:" + server.getAddress().getPort()))))),
                    AgentMessage.tool(MessageId.of("tool"), call.id(), payload,
                            new ToolResultFact("inspect", ToolResult.Outcome.SUCCEEDED,
                                    ToolResult.Disposition.CONTINUE, ""), Map.of())), List.of(), Map.of());
            ModelCallContext context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"),
                    Instant.now().plusSeconds(30), () -> false);

            assertThatThrownBy(() -> model.generate(request, context, ignored -> {})
                    .toCompletableFuture().get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .hasRootCauseMessage("Tool result payload contains non-text content")
                    .satisfies(failure -> {
                        ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                        assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(cause.errorCode()).isEqualTo("DEEPSEEK_INVALID_REQUEST");
                    });
            assertThat(requests).hasValue(0);
        } finally {
            server.stop(0);
        }
    }
}
