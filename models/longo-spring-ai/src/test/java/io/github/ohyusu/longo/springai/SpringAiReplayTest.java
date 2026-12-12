package io.github.ohyusu.longo.springai;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;

import com.anthropic.models.messages.Model;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAiReplayTest {
    private static final String PRIVATE_THOUGHT = "private-replay-reasoning";
    private static final String SIGNATURE = "opaque-signed-thinking-fixture";
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void qualifiedExecutionUsesTheCapturedProviderOptionsWhenHostDefaultsChange() {
        var limit = new AtomicInteger(64);
        var observed = new AtomicReference<ChatOptions>();
        ChatOptions liveDefaults = (ChatOptions) Proxy.newProxyInstance(ChatOptions.class.getClassLoader(),
                new Class<?>[]{ChatOptions.class}, (proxy, method, args) -> {
                    var options = OpenAiChatOptions.builder().apiKey("fixture").model("glm-fixture")
                            .maxTokens(limit.get()).build();
                    return method.invoke(options, args);
                });
        var provider = new ChatModel() {
            @Override public ChatOptions getOptions() { return liveDefaults; }
            @Override public ChatResponse call(Prompt prompt) {
                observed.set(prompt.getOptions());
                return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
            }
        };
        var builder = SpringAiModel.builder(provider).invocationMode(SpringAiInvocationMode.BLOCKING)
                .executor(Runnable::run)
                .continuationScope(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "zhipu", "glm-fixture", "local")
                .executionSettings("transport-v1");
        var first = builder.build();
        limit.set(128);
        var second = builder.build();
        assertThat(first.executionScope()).isNotEqualTo(second.executionScope());
        first.generate(request(List.of(user())), context("first"), ignored -> {}).toCompletableFuture().join();
        assertThat(observed.get()).isInstanceOf(OpenAiChatOptions.class);
        assertThat(observed.get().getMaxTokens()).isEqualTo(64);
        second.generate(request(List.of(user())), context("second"), ignored -> {}).toCompletableFuture().join();
        assertThat(observed.get().getMaxTokens()).isEqualTo(128);
    }

    @Test
    void qualifiedScopeBindsSamplingDefaultsSeparatelyFromTheDeclaredSettings() {
        var options = OpenAiChatOptions.builder().apiKey("fixture").model("glm-fixture").temperature(0.1).build();
        var warmer = options.mutate().temperature(0.8).build();
        var first = SpringAiModel.builder(OpenAiChatModel.builder().options(options).build())
                .continuationScope(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "zhipu", "glm-fixture", "local")
                .executionSettings("transport-v1").build();
        var second = SpringAiModel.builder(OpenAiChatModel.builder().options(warmer).build())
                .continuationScope(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "zhipu", "glm-fixture", "local")
                .executionSettings("transport-v1").build();
        assertThat(second.executionScope()).isNotEqualTo(first.executionScope());
    }

    @Test
    void customDispatchCodeNeedsAnExplicitIdentityForCrossInstanceAccounting() {
        var provider = OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                .apiKey("fixture").model("glm-fixture").build()).build();
        var builder = SpringAiModel.builder(provider)
                .continuationScope(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "zhipu", "glm-fixture", "local")
                .optionsFactory((request, tools) -> ChatOptions.builder().model("glm-fixture").build());
        assertThat(builder.build().executionScope()).isNotEqualTo(builder.build().executionScope());
        var configured = builder.executionSettings("options-v1").build();
        assertThat(builder.build().executionScope()).isEqualTo(configured.executionScope());
        assertThat(builder.executionSettings("options-v2").build().executionScope()).isNotEqualTo(configured.executionScope());
    }

    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void anthropicToolRoundReplaysSignedThinkingInOriginalOrderAfterReassembly(SpringAiInvocationMode mode)
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(mode == SpringAiInvocationMode.BLOCKING ? anthropicBlocking(true) : anthropicStream(true));
            server.enqueue(mode == SpringAiInvocationMode.BLOCKING ? anthropicBlocking(false) : anthropicStream(false));
            var options = AnthropicChatOptions.builder().baseUrl(server.url("/").toString())
                    .apiKey("fixture-key").model(Model.of("claude-fixture")).maxTokens(128).maxRetries(0).build();
            String route = server.url("/").toString();
            var first = SpringAiModel.builder(AnthropicChatModel.builder().options(options).build())
                    .invocationMode(mode).continuationScope(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "anthropic", "claude-fixture", route).build();
            AgentMessage assistant = first.generate(request(List.of(user())), context("first"), ignored -> {})
                    .toCompletableFuture().join().message();
            assertThat(assistant.requireTextOnly()).isEqualTo("checking");
            assertThat(assistant.providerContinuation()).isPresent();
            assertThat(assistant.toString()).doesNotContain(PRIVATE_THOUGHT, SIGNATURE);
            assertThat(assistant.toolCalls()).hasSize(1);
            // A separately constructed adapter proves no process-local SDK
            // message or cache is needed to resume a saved exchange.
            var resumed = SpringAiModel.builder(AnthropicChatModel.builder().options(options).build())
                    .invocationMode(mode).continuationScope(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "anthropic", "claude-fixture", route).build();
            assertThat(resumed.executionScope()).isNotEqualTo(first.executionScope());
            AgentMessage reply = resumed.generate(request(List.of(user(), assistant, toolResult(assistant))),
                    context("second"), ignored -> {}).toCompletableFuture().join().message();
            assertThat(reply.requireTextOnly()).isEqualTo("done");
            assertThat(reply.providerContinuation()).isEmpty();
            server.takeRequest();
            var wire = JSON.readTree(server.takeRequest().getBody().readUtf8());
            var blocks = wire.path("messages").get(1).path("content");
            assertThat(blocks.size()).isEqualTo(3);
            assertThat(blocks.get(0).path("type").asString()).isEqualTo("thinking");
            assertThat(blocks.get(0).path("thinking").asString()).isEqualTo(PRIVATE_THOUGHT);
            assertThat(blocks.get(0).path("signature").asString()).isEqualTo(SIGNATURE);
            assertThat(blocks.get(1).path("type").asString()).isEqualTo("text");
            assertThat(blocks.get(2).path("type").asString()).isEqualTo("tool_use");
            assertThat(blocks.get(2).path("id").asString()).isEqualTo("toolu_1");
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void openAiCompatibleGlmToolRoundReplaysPrivateReasoningAndNotLocalMetadata() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(sse("""
                    data: {"id":"chat_first","object":"chat.completion.chunk","created":1,"model":"glm-fixture","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"private-replay-"},"finish_reason":null}]}

                    data: {"id":"chat_first","object":"chat.completion.chunk","created":1,"model":"glm-fixture","choices":[{"index":0,"delta":{"reasoning_content":"reasoning","content":"checking"},"finish_reason":null}]}

                    data: {"id":"chat_first","object":"chat.completion.chunk","created":1,"model":"glm-fixture","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]},"finish_reason":null}]}

                    data: {"id":"chat_first","object":"chat.completion.chunk","created":1,"model":"glm-fixture","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                    data: [DONE]

                    """));
            server.enqueue(sse("""
                    data: {"id":"chat_second","object":"chat.completion.chunk","created":1,"model":"glm-fixture","choices":[{"index":0,"delta":{"role":"assistant","content":"done"},"finish_reason":null}]}

                    data: {"id":"chat_second","object":"chat.completion.chunk","created":1,"model":"glm-fixture","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """));
            String route = server.url("/v1").toString();
            var options = OpenAiChatOptions.builder().baseUrl(route).apiKey("fixture-key")
                    .model("glm-fixture").maxRetries(0).build();
            var first = SpringAiModel.builder(OpenAiChatModel.builder().options(options).build())
                    .continuationScope(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "zhipu", "glm-fixture", route).build();
            AgentMessage assistant = first.generate(request(List.of(user())), context("first"), ignored -> {})
                    .toCompletableFuture().join().message();
            assertThat(assistant.requireTextOnly()).isEqualTo("checking");
            assertThat(assistant.providerContinuation()).isPresent();
            var resumed = SpringAiModel.builder(OpenAiChatModel.builder().options(options).build())
                    .continuationScope(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "zhipu", "glm-fixture", route).build();
            assertThat(resumed.executionScope()).isNotEqualTo(first.executionScope());
            AgentMessage reply = resumed.generate(request(List.of(user(), assistant, toolResult(assistant))),
                    context("second"), ignored -> {}).toCompletableFuture().join().message();
            assertThat(reply.requireTextOnly()).isEqualTo("done");
            assertThat(reply.providerContinuation()).isEmpty();
            server.takeRequest();
            var wire = JSON.readTree(server.takeRequest().getBody().readUtf8());
            assertThat(wire.path("messages").get(1).path("reasoning_content").asString())
                    .isEqualTo(PRIVATE_THOUGHT);
            assertThat(wire.path("messages").get(1).path("tool_calls").get(0).path("id").asString())
                    .isEqualTo("call_1");
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void replayIsRouteBoundAndCannotOverrideAuthoritativeToolIdentity() {
        var scope = new SpringAiReplay(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "anthropic", "claude-fixture", "route-a");
        var call = new ToolCall(ToolCallId.of("call_1"), "lookup", "{}");
        var visible = AgentMessage.assistant(MessageId.of("assistant"), "checking", List.of(call));
        var stored = scope.capture(visible, List.of(
                new ReasoningPart(PRIVATE_THOUGHT, null, new OpaquePayload("anthropic", "signature", SIGNATURE),
                        Map.of()),
                TextPart.of("checking"),
                ToolCallPart.of(new AssistantMessage.ToolCall("call_1", "function", "lookup", "{}"))));
        assertThat(scope.restore(stored)).isPresent();
        assertThat(new SpringAiReplay(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "anthropic", "claude-fixture", "route-b").restore(stored)).isEmpty();
        assertThat(new SpringAiReplay(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "anthropic", "claude-other", "route-a").restore(stored)).isEmpty();
        assertThat(new SpringAiReplay(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "zhipu", "claude-fixture", "route-a").restore(stored)).isEmpty();
        assertThat(new SpringAiReplay(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "anthropic",
                "claude-fixture", "route-a").restore(stored)).isEmpty();
        assertThatThrownBy(() -> scope.capture(visible, List.of(
                new ReasoningPart(PRIVATE_THOUGHT, null, new OpaquePayload("other", "signature", SIGNATURE), Map.of()),
                TextPart.of("checking"),
                ToolCallPart.of(new AssistantMessage.ToolCall("call_1", "function", "lookup", "{}")))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scope.capture(visible, List.of(
                new ReasoningPart(PRIVATE_THOUGHT, null, null, Map.of()),
                TextPart.of("checking"),
                ToolCallPart.of(new AssistantMessage.ToolCall("call_1", "function", "lookup", "{}")))))
                .isInstanceOf(IllegalArgumentException.class);
        var edited = AgentMessage.assistantWithContinuation(stored.id(), "checking",
                List.of(new ToolCall(call.id(), "lookup", "{\"changed\":true}")),
                stored.providerContinuation().orElseThrow());
        assertThatThrownBy(() -> scope.restore(edited)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Tool identity or arguments changed");
        assertThatThrownBy(() -> scope.requireModel("claude-other")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ordinaryAssistantCannotRestorePrivateToolRoundEnvelope() {
        var scope = new SpringAiReplay(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "anthropic",
                "claude-fixture", "route-a");
        var call = new ToolCall(ToolCallId.of("call_1"), "lookup", "{}");
        var visible = AgentMessage.assistant(MessageId.of("assistant"), "checking", List.of(call));
        var stored = scope.capture(visible, List.of(
                new ReasoningPart(PRIVATE_THOUGHT, null, new OpaquePayload("anthropic", "signature", SIGNATURE),
                        Map.of()), TextPart.of("checking"),
                ToolCallPart.of(new AssistantMessage.ToolCall("call_1", "function", "lookup", "{}"))));
        // Even externally restored or edited plain replies cannot acquire private replay authority.
        var ordinary = AgentMessage.assistantWithContinuation(stored.id(), "checking", List.of(),
                stored.providerContinuation().orElseThrow());
        assertThat(scope.restore(ordinary)).isEmpty();
    }

    private static AgentMessage user() {
        return AgentMessage.user(MessageId.of("user"), "Look up the weather");
    }

    private static AgentMessage toolResult(AgentMessage assistant) {
        return AgentMessage.tool(MessageId.of("result"), assistant.toolCalls().get(0).id(), "sunny",
                new ToolResultFact("lookup", ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                Map.of());
    }

    private static ModelRequest request(List<AgentMessage> messages) {
        return new ModelRequest(messages, List.of(new ModelTool("lookup", "Lookup", SCHEMA)), Map.of());
    }

    private static ModelCallContext context(String turn) {
        return new ModelCallContext(RunId.of("run"), TurnId.of(turn), Instant.now().plusSeconds(30), () -> false);
    }

    private static MockResponse anthropicBlocking(boolean tool) {
        String content = tool ? """
                [{"type":"thinking","thinking":"private-replay-reasoning","signature":"opaque-signed-thinking-fixture"},
                {"type":"text","text":"checking"},{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}]
                """ : """
                [{"type":"text","text":"done"}]
                """;
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(
                "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-fixture\",\"content\":"
                        + content + ",\"stop_reason\":\"" + (tool ? "tool_use" : "end_turn")
                        + "\",\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}");
    }

    private static MockResponse anthropicStream(boolean tool) {
        String start = """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-fixture","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":0}}}

                """;
        String content = tool ? """
                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"private-replay-"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"reasoning"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"opaque-signed-thinking-fixture"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: content_block_start
                data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":"","citations":null}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"checking"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":1}

                event: content_block_start
                data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{}"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":2}

                """ : """
                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"","citations":null}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"done"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                """;
        return sse(start + content + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\""
                + (tool ? "tool_use" : "end_turn") + "\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":5}}\n\n"
                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
    }

    private static MockResponse sse(String body) {
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }
}
