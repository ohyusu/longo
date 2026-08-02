package com.alibaba.compileflow.agent.springai;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.anthropic.models.messages.Model;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RecordedProviderConformanceTest {

    @Test
    void openAiProtocolPreservesToolCallIdentityUsageAndFinishReason()
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(jsonResponse("""
                    {
                      "id": "chatcmpl_recorded_openai",
                      "object": "chat.completion",
                      "created": 1785657600,
                      "model": "gpt-5-mini",
                      "choices": [{
                        "index": 0,
                        "message": {
                          "role": "assistant",
                          "content": null,
                          "tool_calls": [{
                            "id": "call_openai_1",
                            "type": "function",
                            "function": {
                              "name": "lookup_weather",
                              "arguments": "{\\"city\\":\\"Paris\\"}"
                            }
                          }]
                        },
                        "finish_reason": "tool_calls"
                      }],
                      "usage": {
                        "prompt_tokens": 21,
                        "completion_tokens": 7,
                        "total_tokens": 28
                      }
                    }
                    """));
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .baseUrl(server.url("/v1").toString())
                    .apiKey("recorded-test-key")
                    .model("gpt-5-mini")
                    .maxRetries(0)
                    .build();
            OpenAiChatModel provider = OpenAiChatModel.builder()
                    .options(options)
                    .build();

            ModelResponse response = blocking(provider).generate(
                            request(), context(), ignored -> {
                            })
                    .toCompletableFuture().join();

            assertToolResponse(response,
                    "chatcmpl_recorded_openai",
                    "call_openai_1",
                    "tool_calls",
                    21,
                    7);
            RecordedRequest recorded = server.takeRequest();
            assertThat(recorded.getPath()).isEqualTo("/v1/chat/completions");
            assertThat(recorded.getBody().readUtf8())
                    .contains("lookup_weather")
                    .contains("What is the weather in Paris?");
        }
    }

    @Test
    void anthropicProtocolSuppressesThinkingAndPreservesToolCallEvidence()
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(jsonResponse("""
                    {
                      "id": "msg_recorded_anthropic",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-haiku-4-5",
                      "content": [
                        {
                          "type": "thinking",
                          "thinking": "private reasoning",
                          "signature": "opaque-signature"
                        },
                        {"type": "text", "text": "I will check."},
                        {
                          "type": "tool_use",
                          "id": "toolu_anthropic_1",
                          "name": "lookup_weather",
                          "input": {"city": "Paris"}
                        }
                      ],
                      "stop_reason": "tool_use",
                      "stop_sequence": null,
                      "usage": {"input_tokens": 23, "output_tokens": 9}
                    }
                    """));
            AnthropicChatOptions options = AnthropicChatOptions.builder()
                    .baseUrl(server.url("/").toString())
                    .apiKey("recorded-test-key")
                    .model(Model.of("claude-haiku-4-5"))
                    .maxTokens(128)
                    .maxRetries(0)
                    .build();
            AnthropicChatModel provider = AnthropicChatModel.builder()
                    .options(options)
                    .build();

            ModelResponse response = blocking(provider).generate(
                            request(), context(), ignored -> {
                            })
                    .toCompletableFuture().join();

            assertToolResponse(response,
                    "msg_recorded_anthropic",
                    "toolu_anthropic_1",
                    "tool_use",
                    23,
                    9);
            assertThat(response.message().text())
                    .isEqualTo("I will check.")
                    .doesNotContain("private reasoning");
            RecordedRequest recorded = server.takeRequest();
            assertThat(recorded.getPath()).isEqualTo("/v1/messages");
            assertThat(recorded.getBody().readUtf8())
                    .contains("lookup_weather")
                    .contains("What is the weather in Paris?");
        }
    }

    @Test
    void openAiStreamingProtocolAggregatesDeltasAndTerminalUsage()
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(eventStreamResponse("""
                    data: {"id":"chatcmpl_stream_openai","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"hel"},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_openai","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"content":"lo"},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_openai","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}

                    data: [DONE]

                    """));
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .baseUrl(server.url("/v1").toString())
                    .apiKey("recorded-test-key")
                    .model("gpt-5-mini")
                    .maxRetries(0)
                    .build();
            OpenAiChatModel provider = OpenAiChatModel.builder()
                    .options(options)
                    .build();
            List<String> deltas = new ArrayList<>();

            ModelResponse response = streaming(provider).generate(
                            request(),
                            context(),
                            event -> {
                                if (event instanceof
                                        ModelStreamEvent.OutputTextDelta delta) {
                                    deltas.add(delta.text());
                                }
                            })
                    .toCompletableFuture().join();

            assertThat(deltas).containsExactly("hel", "lo");
            assertThat(response.message().text()).isEqualTo("hello");
            assertThat(response.providerResponseId())
                    .contains("chatcmpl_stream_openai");
            assertThat(response.finishReason()).isEqualTo("stop");
            assertThat(response.usage().inputTokens()).isEqualTo(5);
            assertThat(response.usage().outputTokens()).isEqualTo(2);
            RecordedRequest recorded = server.takeRequest();
            assertThat(recorded.getBody().readUtf8())
                    .contains("\"stream\":true")
                    .contains("\"include_usage\":true");
        }
    }

    @Test
    void anthropicStreamingProtocolSuppressesThinkingAndCombinesUsage()
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(eventStreamResponse("""
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_stream_anthropic","type":"message","role":"assistant","model":"claude-haiku-4-5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":13,"output_tokens":0}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"private reasoning"}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"opaque-signature"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":0}

                    event: content_block_start
                    data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":"","citations":null}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"sun"}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"ny"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":1}

                    event: message_delta
                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":4}}

                    event: message_stop
                    data: {"type":"message_stop"}

                    """));
            AnthropicChatOptions options = AnthropicChatOptions.builder()
                    .baseUrl(server.url("/").toString())
                    .apiKey("recorded-test-key")
                    .model(Model.of("claude-haiku-4-5"))
                    .maxTokens(128)
                    .maxRetries(0)
                    .build();
            AnthropicChatModel provider = AnthropicChatModel.builder()
                    .options(options)
                    .build();
            List<ModelStreamEvent> events = new ArrayList<>();

            ModelResponse response = streaming(provider).generate(
                            request(), context(), events::add)
                    .toCompletableFuture().join();

            assertThat(response.message().text()).isEqualTo("sunny");
            assertThat(response.providerResponseId())
                    .contains("msg_stream_anthropic");
            assertThat(response.finishReason()).isEqualTo("end_turn");
            assertThat(response.usage().inputTokens()).isEqualTo(13);
            assertThat(response.usage().outputTokens()).isEqualTo(4);
            assertThat(events)
                    .filteredOn(ModelStreamEvent.OutputTextDelta.class::isInstance)
                    .extracting(event ->
                            ((ModelStreamEvent.OutputTextDelta) event).text())
                    .containsExactly("sun", "ny");
            assertThat(events)
                    .filteredOn(ModelStreamEvent.ProviderEvent.class::isInstance)
                    .singleElement();
            assertThat(server.takeRequest().getBody().readUtf8())
                    .contains("\"stream\":true");
        }
    }

    private static SpringAiModel blocking(
            org.springframework.ai.chat.model.ChatModel provider) {
        return SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.BLOCKING)
                .executor(Runnable::run)
                .build();
    }

    private static SpringAiModel streaming(
            org.springframework.ai.chat.model.ChatModel provider) {
        return SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.STREAMING)
                .build();
    }

    private static ModelRequest request() {
        return new ModelRequest(
                List.of(AgentMessage.user(
                        MessageId.of("user_recorded_1"),
                        "What is the weather in Paris?")),
                List.of(new ModelTool(
                        "lookup_weather",
                        "Look up current weather",
                        """
                                {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}
                                """,
                        Map.of())),
                Map.of("temperature", 0.0, "maxTokens", 128));
    }

    private static ModelCallContext context() {
        return new ModelCallContext(
                RunId.of("run_recorded_1"),
                TurnId.of("turn_recorded_1"),
                Instant.parse("2026-08-02T00:00:00Z"),
                () -> false);
    }

    private static MockResponse jsonResponse(String body) {
        return new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }

    private static MockResponse eventStreamResponse(String body) {
        return new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body);
    }

    private static void assertToolResponse(
            ModelResponse response,
            String responseId,
            String callId,
            String finishReason,
            long inputTokens,
            long outputTokens) {
        assertThat(response.providerResponseId()).contains(responseId);
        assertThat(response.finishReason()).isEqualTo(finishReason);
        assertThat(response.usage().inputTokens()).isEqualTo(inputTokens);
        assertThat(response.usage().outputTokens()).isEqualTo(outputTokens);
        assertThat(response.message().toolCalls())
                .singleElement()
                .satisfies(call -> {
                    assertThat(call.id().value()).isEqualTo(callId);
                    assertThat(call.toolName()).isEqualTo("lookup_weather");
                    assertThat(call.argumentsJson())
                            .isEqualTo("{\"city\":\"Paris\"}");
                });
    }
}
