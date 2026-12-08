package io.github.ohyusu.longo.springai;

import org.springframework.ai.chat.model.ChatModel;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import com.anthropic.models.messages.Model;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecordedProviderConformanceTest {
    @Test
    void openAiWireShapeIgnoresLocalMessageIdentityAndMetadata() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    jsonResponse(
                            """
                    {
                      "id": "chatcmpl_local_shape_1",
                      "object": "chat.completion",
                      "created": 1785657600,
                      "model": "gpt-5-mini",
                      "choices": [{
                        "index": 0,
                        "message": {"role": "assistant", "content": "pong"},
                        "finish_reason": "stop"
                      }],
                      "usage": {"prompt_tokens": 4, "completion_tokens": 1, "total_tokens": 5}
                    }
                    """));
            server.enqueue(
                    jsonResponse(
                            """
                    {
                      "id": "chatcmpl_local_shape_2",
                      "object": "chat.completion",
                      "created": 1785657600,
                      "model": "gpt-5-mini",
                      "choices": [{
                        "index": 0,
                        "message": {"role": "assistant", "content": "pong"},
                        "finish_reason": "stop"
                      }],
                      "usage": {"prompt_tokens": 4, "completion_tokens": 1, "total_tokens": 5}
                    }
                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            SpringAiModel model = blocking(OpenAiChatModel.builder().options(options).build());

            model
                .generate(localIdentityRequest("local-message-a", "private-marker-a"), context(), ignored -> {})
                .toCompletableFuture()
                .join();
            model
                .generate(localIdentityRequest("local-message-b", "private-marker-b"), context(), ignored -> {})
                .toCompletableFuture()
                .join();

            String firstBody = server.takeRequest().getBody().readUtf8();
            String secondBody = server.takeRequest().getBody().readUtf8();
            assertThat(secondBody).isEqualTo(firstBody);
            assertThat(firstBody)
                .contains("same provider-visible prompt")
                .doesNotContain("local-message-a", "local-message-b", "private-marker-a", "private-marker-b",
                        "compileflow.message.id", "compileflow.local.marker");
        }
    }

    @Test
    void openAiWirePreservesTextImageTextPartOrder() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(jsonResponse("""
                    {"id":"chatcmpl_order","object":"chat.completion","created":1,"model":"gpt-5-mini",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}],
                    "usage":{"prompt_tokens":5,"completion_tokens":1,"total_tokens":6}}
                    """));
            var options = OpenAiChatOptions.builder().baseUrl(server.url("/v1").toString())
                    .apiKey("recorded-test-key").model("gpt-5-mini").maxRetries(0).build();
            var model = blocking(OpenAiChatModel.builder().options(options).build());
            AgentMessage input = AgentMessage.user(MessageId.of("user"), List.of(
                    MessageContent.text("before-image"),
                    MessageContent.resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3})),
                    MessageContent.text("after-image")));
            model.generate(new ModelRequest(List.of(input), List.of(), Map.of()), context(), ignored -> {})
                    .toCompletableFuture().join();
            String body = server.takeRequest().getBody().readUtf8();
            assertThat(body).contains("before-image", "data:image/png;base64,AQID", "after-image");
            assertThat(body.indexOf("before-image")).isLessThan(body.indexOf("data:image/png;base64,AQID"));
            assertThat(body.indexOf("data:image/png;base64,AQID")).isLessThan(body.indexOf("after-image"));
        }
    }

    @Test
    void openAiWireDoesNotInterpretLocalAssistantMetadataAsProviderReasoning() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(jsonResponse("""
                    {"id":"chatcmpl_metadata","object":"chat.completion","created":1,"model":"gpt-5-mini",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}],
                    "usage":{"prompt_tokens":5,"completion_tokens":1,"total_tokens":6}}
                    """));
            var options = OpenAiChatOptions.builder().baseUrl(server.url("/v1").toString())
                    .apiKey("recorded-test-key").model("gpt-5-mini").maxRetries(0).build();
            var model = blocking(OpenAiChatModel.builder().options(options).build());
            AgentMessage local = AgentMessage.builder(MessageId.of("local_assistant"), MessageRole.ASSISTANT)
                    .text("previous visible answer")
                    .metadata(Map.of("reasoningContent", "private-local-metadata-canary"))
                    .build();
            var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_1"), "first"),
                    local, AgentMessage.user(MessageId.of("user_2"), "next")), List.of(), Map.of());
            model.generate(request, context(), ignored -> {}).toCompletableFuture().join();
            assertThat(server.takeRequest().getBody().readUtf8()).contains("previous visible answer")
                    .doesNotContain("private-local-metadata-canary", "reasoning_content");
        }
    }

    @Test
    void openAiProtocolPreservesToolCallIdentityUsageAndFinishReason() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    jsonResponse(
                            """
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
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();

            ModelResponse response =
                    blocking(provider)
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join();

            assertToolResponse(response, "chatcmpl_recorded_openai", "call_openai_1", "tool_calls", 21, 7);
            RecordedRequest recorded = server.takeRequest();
            assertThat(recorded.getPath()).isEqualTo("/v1/chat/completions");
            assertThat(recorded.getBody().readUtf8()).contains("lookup_weather").contains(
                    "What is the weather in Paris?");
        }
    }

    @Test
    void openAiBlockingProtocolPreservesParallelToolCallsInWireOrder() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    jsonResponse(
                            """
                    {
                      "id": "chatcmpl_recorded_openai_parallel",
                      "object": "chat.completion",
                      "created": 1785657600,
                      "model": "gpt-5-mini",
                      "choices": [{
                        "index": 0,
                        "message": {
                          "role": "assistant",
                          "content": null,
                          "tool_calls": [
                            {
                              "id": "call_openai_paris",
                              "type": "function",
                              "function": {
                                "name": "lookup_weather",
                                "arguments": "{\\\"city\\\":\\\"Paris\\\"}"
                              }
                            },
                            {
                              "id": "call_openai_berlin",
                              "type": "function",
                              "function": {
                                "name": "lookup_weather",
                                "arguments": "{\\\"city\\\":\\\"Berlin\\\"}"
                              }
                            }
                          ]
                        },
                        "finish_reason": "tool_calls"
                      }],
                      "usage": {
                        "prompt_tokens": 25,
                        "completion_tokens": 12,
                        "total_tokens": 37
                      }
                    }
                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .parallelToolCalls(true)
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();

            ModelResponse response =
                    blocking(provider)
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join();

            assertThat(response.providerResponseId()).contains("chatcmpl_recorded_openai_parallel");
            assertThat(response.finishReason()).isEqualTo("tool_calls");
            assertThat(response.usage().inputTokens()).isEqualTo(25);
            assertThat(response.usage().outputTokens()).isEqualTo(12);
            assertThat(response.message().toolCalls())
                .extracting(call -> call.id().value())
                .containsExactly("call_openai_paris", "call_openai_berlin");
            assertThat(response.message().toolCalls())
                .extracting(call -> call.input().raw())
                .containsExactly("{\"city\":\"Paris\"}", "{\"city\":\"Berlin\"}");
            RecordedRequest recorded = server.takeRequest();
            assertThat(recorded.getPath()).isEqualTo("/v1/chat/completions");
            assertThat(recorded.getBody().readUtf8()).contains("\"parallel_tool_calls\":true");
        }
    }

    @Test
    void anthropicProtocolSuppressesThinkingAndPreservesToolCallEvidence() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    jsonResponse(
                            """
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
                      "usage": {"input_tokens": 23, "output_tokens": 9, "cache_read_input_tokens": 50, "cache_creation_input_tokens": 20}
                    }
                    """));
            AnthropicChatOptions options = AnthropicChatOptions
                .builder()
                .baseUrl(server.url("/").toString())
                .apiKey("recorded-test-key")
                .model(Model.of("claude-haiku-4-5"))
                .maxTokens(128)
                .maxRetries(0)
                .build();
            AnthropicChatModel provider = AnthropicChatModel.builder().options(options).build();

            ModelResponse response =
                    blocking(provider)
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join();

            assertToolResponse(response, "msg_recorded_anthropic", "toolu_anthropic_1", "tool_use", 93, 9);
            assertThat(response.metadata()).containsEntry("spring-ai.cache_read_input_tokens", "50")
                .containsEntry("spring-ai.cache_write_input_tokens", "20");
            assertThat(response.message().requireTextOnly()).isEqualTo("I will check.").doesNotContain(
                    "private reasoning");
            RecordedRequest recorded = server.takeRequest();
            assertThat(recorded.getPath()).isEqualTo("/v1/messages");
            assertThat(recorded.getBody().readUtf8()).contains("lookup_weather").contains(
                    "What is the weather in Paris?");
        }
    }

    @Test
    void openAiStreamingProtocolAggregatesDeltasAndTerminalUsage() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    data: {"id":"chatcmpl_stream_openai","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"hel"},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_openai","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"content":"lo"},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_openai","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}

                    data: [DONE]

                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();
            List<String> deltas = new ArrayList<>();

            ModelResponse response =
                    streaming(provider)
                .generate(request(), context(), event -> {
                    if (event instanceof ModelStreamEvent.OutputTextDelta delta) {
                        deltas.add(delta.text());
                    }
                })
                .toCompletableFuture()
                .join();

            assertThat(deltas).containsExactly("hel", "lo");
            assertThat(response.message().requireTextOnly()).isEqualTo("hello");
            assertThat(response.providerResponseId()).contains("chatcmpl_stream_openai");
            assertThat(response.finishReason()).isEqualTo("stop");
            assertThat(response.usage().inputTokens()).isEqualTo(5);
            assertThat(response.usage().outputTokens()).isEqualTo(2);
            RecordedRequest recorded = server.takeRequest();
            assertThat(recorded.getBody().readUtf8()).contains("\"stream\":true").contains("\"include_usage\":true");
        }
    }

    @Test
    void openAiStreamingProtocolPreservesMultipleToolCallsInWireOrder() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    data: {"id":"chatcmpl_stream_tools","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"role":"assistant"},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_tools","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_openai_paris","type":"function","function":{"name":"lookup_weather","arguments":"{\\\"city\\\":\\\"Par"}}]},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_tools","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"is\\\"}"}}]},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_tools","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_openai_berlin","type":"function","function":{"name":"lookup_weather","arguments":"{\\\"city\\\":\\\"Ber"}}]},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_tools","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"arguments":"lin\\\"}"}}]},"finish_reason":null}]}

                    data: {"id":"chatcmpl_stream_tools","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":17,"completion_tokens":11,"total_tokens":28}}

                    data: [DONE]

                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .parallelToolCalls(true)
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();
            List<ModelStreamEvent.ToolCallDelta> deltas = new ArrayList<>();

            ModelResponse response =
                    streaming(provider)
                .generate(request(), context(), event -> {
                    if (event instanceof ModelStreamEvent.ToolCallDelta delta) {
                        deltas.add(delta);
                    }
                })
                .toCompletableFuture()
                .join();

            assertThat(response.finishReason()).isEqualTo("tool_calls");
            assertThat(response.usage().inputTokens()).isEqualTo(17);
            assertThat(response.usage().outputTokens()).isEqualTo(11);
            assertThat(response.message().toolCalls())
                .extracting(call -> call.id().value())
                .containsExactly("call_openai_paris", "call_openai_berlin");
            assertThat(response.message().toolCalls())
                .extracting(call -> call.input().raw())
                .containsExactly("{\"city\":\"Paris\"}", "{\"city\":\"Berlin\"}");
            assertThat(deltas)
                .filteredOn(delta -> delta.complete())
                .extracting(ModelStreamEvent.ToolCallDelta::index)
                .containsExactly(0, 1);
            assertThat(server.takeRequest().getBody().readUtf8()).contains("\"parallel_tool_calls\":true");
        }
    }

    @Test
    void openAiSameChunkParallelDeltasAreMergedByToolIndex() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    data: {"id":"chatcmpl_parallel_shape","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_parallel_0","type":"function","function":{"name":"lookup_weather","arguments":""}},{"index":1,"id":"call_parallel_1","type":"function","function":{"name":"lookup_weather","arguments":""}}]},"finish_reason":null}]}

                    data: {"id":"chatcmpl_parallel_shape","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{}"}},{"index":1,"function":{"arguments":"{}"}}]},"finish_reason":null}]}

                    data: {"id":"chatcmpl_parallel_shape","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                    data: [DONE]

                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .parallelToolCalls(true)
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();
            List<ModelStreamEvent.ToolCallDelta> deltas = new ArrayList<>();

            ModelResponse response =
                    streaming(provider)
                .generate(request(), context(), event -> {
                    if (event instanceof ModelStreamEvent.ToolCallDelta delta) {
                        deltas.add(delta);
                    }
                })
                .toCompletableFuture()
                .join();

            assertThat(response.finishReason()).isEqualTo("tool_calls");
            assertThat(response.message().toolCalls())
                .extracting(call -> call.id().value())
                .containsExactly("call_parallel_0", "call_parallel_1");
            assertThat(response.message().toolCalls())
                .extracting(call -> call.input().raw())
                .containsExactly("{}", "{}");
            assertThat(deltas)
                .filteredOn(ModelStreamEvent.ToolCallDelta::complete)
                .extracting(ModelStreamEvent.ToolCallDelta::index)
                .containsExactly(0, 1);
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void openAiInterleavedParallelFragmentsKeepOriginalIdentityAndArguments() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(eventStreamResponse(
                    "data: {\"id\":\"chatcmpl_interleaved_original_calls\",\"object\":\"chat.completion.chunk\",\"created\":1785657600,\"model\":\"gpt-5-mini\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_original_paris\",\"type\":\"function\",\"function\":{\"name\":\"lookup_weather\",\"arguments\":\"{\\\"city\\\":\"}},{\"index\":1,\"id\":\"call_original_berlin\",\"type\":\"function\",\"function\":{\"name\":\"lookup_weather\",\"arguments\":\"{\\\"city\\\":\"}}]},\"finish_reason\":null}]}\n\ndata: {\"id\":\"chatcmpl_interleaved_original_calls\",\"object\":\"chat.completion.chunk\",\"created\":1785657600,\"model\":\"gpt-5-mini\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":1,\"function\":{\"arguments\":\"\\\"Berlin\\\"}\"}}]},\"finish_reason\":null}]}\n\ndata: {\"id\":\"chatcmpl_interleaved_original_calls\",\"object\":\"chat.completion.chunk\",\"created\":1785657600,\"model\":\"gpt-5-mini\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"Paris\\\"}\"}}]},\"finish_reason\":null}]}\n\ndata: {\"id\":\"chatcmpl_interleaved_original_calls\",\"object\":\"chat.completion.chunk\",\"created\":1785657600,\"model\":\"gpt-5-mini\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"));
            var options = OpenAiChatOptions.builder()
                .baseUrl(server.url("/v1").toString()).apiKey("recorded-test-key")
                .model("gpt-5-mini").parallelToolCalls(true).maxRetries(0).build();
            var provider = OpenAiChatModel.builder().options(options).build();
            List<ModelStreamEvent.ToolCallDelta> deltas = new ArrayList<>();
            var response = streaming(provider).generate(request(), context(), event -> {
                if (event instanceof ModelStreamEvent.ToolCallDelta delta) deltas.add(delta);
            }).toCompletableFuture().join();

            assertThat(response.finishReason()).isEqualTo("tool_calls");
            assertThat(response.message().toolCalls()).extracting(call -> call.id().value())
                .containsExactly("call_original_paris", "call_original_berlin");
            assertThat(response.message().toolCalls()).extracting(call -> call.input().raw())
                .containsExactly("{\"city\":\"Paris\"}", "{\"city\":\"Berlin\"}");
            assertThat(deltas).filteredOn(ModelStreamEvent.ToolCallDelta::complete)
                .extracting(ModelStreamEvent.ToolCallDelta::index).containsExactly(0, 1);
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void openAiStreamingProtocolRejectsOversizedToolArguments() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            String oversized = "x".repeat(1_048_577);
            String body = "data: {\"id\":\"chatcmpl_oversized_tool\"," + "\"object\":\"chat.completion.chunk\","
                    + "\"created\":1785657600,\"model\":\"gpt-5-mini\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{"
                    + "\"index\":0,\"id\":\"call_oversized\"," + "\"type\":\"function\",\"function\":{"
                    + "\"name\":\"lookup_weather\",\"arguments\":\"" + oversized
                    + "\"}}]},\"finish_reason\":null}]}\n\n" + "data: {\"id\":\"chatcmpl_oversized_tool\","
                    + "\"object\":\"chat.completion.chunk\"," + "\"created\":1785657600,\"model\":\"gpt-5-mini\","
                    + "\"choices\":[{\"index\":0,\"delta\":{}," + "\"finish_reason\":\"tool_calls\"}]}\n\n"
                    + "data: [DONE]\n\n";
            server.enqueue(eventStreamResponse(body));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();

            assertThatThrownBy(() -> streaming(provider)
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(ModelExecutionException.class)
                .satisfies(failure -> {
                    ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                    assertThat(cause.errorCode()).isEqualTo("SPRING_AI_INVALID_RESPONSE");
                    assertThat(cause.providerResponseId()).contains("chatcmpl_oversized_tool");
                });
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void anthropicStreamingProtocolSuppressesThinkingAndCombinesUsage() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_stream_anthropic","type":"message","role":"assistant","model":"claude-haiku-4-5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":13,"output_tokens":0,"cache_read_input_tokens":50,"cache_creation_input_tokens":20}}}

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
            AnthropicChatOptions options = AnthropicChatOptions
                .builder()
                .baseUrl(server.url("/").toString())
                .apiKey("recorded-test-key")
                .model(Model.of("claude-haiku-4-5"))
                .maxTokens(128)
                .maxRetries(0)
                .build();
            AnthropicChatModel provider = AnthropicChatModel.builder().options(options).build();
            List<ModelStreamEvent> events = new ArrayList<>();

            ModelResponse response =
                    streaming(provider).generate(request(), context(), events::add).toCompletableFuture().join();

            assertThat(response.message().requireTextOnly()).isEqualTo("sunny");
            assertThat(response.providerResponseId()).contains("msg_stream_anthropic");
            assertThat(response.finishReason()).isEqualTo("end_turn");
            assertThat(response.usage().inputTokens()).isEqualTo(83);
            assertThat(response.usage().outputTokens()).isEqualTo(4);
            assertThat(response.metadata()).containsEntry("spring-ai.cache_read_input_tokens", "50")
                .containsEntry("spring-ai.cache_write_input_tokens", "20");
            assertThat(events)
                .filteredOn(ModelStreamEvent.OutputTextDelta.class::isInstance)
                .extracting(event -> ((ModelStreamEvent.OutputTextDelta) event).text())
                .containsExactly("sun", "ny");
            assertThat(events).filteredOn(ModelStreamEvent.ProviderEvent.class::isInstance).isEmpty();
            assertThat(server.takeRequest().getBody().readUtf8()).contains("\"stream\":true");
        }
    }

    @Test
    void anthropicStreamingProtocolPreservesMultipleToolUseBlocks() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_stream_tools","type":"message","role":"assistant","model":"claude-haiku-4-5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":19,"output_tokens":0}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_paris","name":"lookup_weather","input":{}}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\\"city\\\":"}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\\\"Paris\\\"}"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":0}

                    event: content_block_start
                    data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_berlin","name":"lookup_weather","input":{}}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\\"city\\\":\\\"Ber"}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"lin\\\"}"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":1}

                    event: message_delta
                    data: {"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":12}}

                    event: message_stop
                    data: {"type":"message_stop"}

                    """));
            AnthropicChatOptions options = AnthropicChatOptions
                .builder()
                .baseUrl(server.url("/").toString())
                .apiKey("recorded-test-key")
                .model(Model.of("claude-haiku-4-5"))
                .maxTokens(128)
                .maxRetries(0)
                .build();
            AnthropicChatModel provider = AnthropicChatModel.builder().options(options).build();

            ModelResponse response =
                    streaming(provider)
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join();

            assertThat(response.finishReason()).isEqualTo("tool_use");
            assertThat(response.usage().inputTokens()).isEqualTo(19);
            assertThat(response.usage().outputTokens()).isEqualTo(12);
            assertThat(response.message().toolCalls())
                .extracting(call -> call.id().value())
                .containsExactly("toolu_paris", "toolu_berlin");
            assertThat(response.message().toolCalls())
                .extracting(call -> call.input().raw())
                .containsExactly("{\"city\":\"Paris\"}", "{\"city\":\"Berlin\"}");
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void openAiRateLimitAfterDispatchIsUnknownAndIsNotRetried() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    jsonErrorResponse(429,
                            """
                    {
                      "error": {
                        "message": "rate limited",
                        "type": "rate_limit_error",
                        "param": null,
                        "code": "rate_limit_exceeded"
                      }
                    }
                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();

            assertUnknown(() -> blocking(provider)
                        .generate(request(), context(), ignored -> {})
                        .toCompletableFuture()
                        .join(), "SPRING_AI_CALL_OUTCOME_UNKNOWN");

            assertThat(server.getRequestCount()).isEqualTo(1);
            assertThat(server.takeRequest().getPath()).isEqualTo("/v1/chat/completions");
        }
    }

    @Test
    void anthropicServerFailureAfterDispatchIsUnknownAndIsNotRetried() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    jsonErrorResponse(503,
                            """
                    {
                      "type": "error",
                      "error": {
                        "type": "api_error",
                        "message": "temporarily unavailable"
                      },
                      "request_id": "req_recorded_503"
                    }
                    """));
            AnthropicChatOptions options = AnthropicChatOptions
                .builder()
                .baseUrl(server.url("/").toString())
                .apiKey("recorded-test-key")
                .model(Model.of("claude-haiku-4-5"))
                .maxTokens(128)
                .maxRetries(0)
                .build();
            AnthropicChatModel provider = AnthropicChatModel.builder().options(options).build();

            assertUnknown(() -> streaming(provider)
                        .generate(request(), context(), ignored -> {})
                        .toCompletableFuture()
                        .join(), "SPRING_AI_CALL_OUTCOME_UNKNOWN");

            assertThat(server.getRequestCount()).isEqualTo(1);
            assertThat(server.takeRequest().getPath()).isEqualTo("/v1/messages");
        }
    }

    @Test
    void openAiConnectionLossAfterRequestIsUnknownAndIsNotRetried() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();

            assertUnknown(() -> blocking(provider)
                        .generate(request(), context(), ignored -> {})
                        .toCompletableFuture()
                        .join(), "SPRING_AI_CALL_OUTCOME_UNKNOWN");

            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void openAiTruncatedStreamCannotBecomeACompletedResponse() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    data: {"id":"chatcmpl_truncated_openai","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"partial"},"finish_reason":null}]}

                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();

            assertUnknown(() -> streaming(provider)
                        .generate(request(), context(), ignored -> {})
                        .toCompletableFuture()
                        .join(), "SPRING_AI_STREAM_OUTCOME_UNKNOWN");

            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void anthropicTruncatedStreamCannotBecomeACompletedResponse() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_truncated_anthropic","type":"message","role":"assistant","model":"claude-haiku-4-5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":7,"output_tokens":0}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"","citations":null}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":0}

                    """));
            AnthropicChatOptions options = AnthropicChatOptions
                .builder()
                .baseUrl(server.url("/").toString())
                .apiKey("recorded-test-key")
                .model(Model.of("claude-haiku-4-5"))
                .maxTokens(128)
                .maxRetries(0)
                .build();
            AnthropicChatModel provider = AnthropicChatModel.builder().options(options).build();

            assertUnknown(() -> streaming(provider)
                        .generate(request(), context(), ignored -> {})
                        .toCompletableFuture()
                        .join(), "SPRING_AI_STREAM_OUTCOME_UNKNOWN");

            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void openAiStreamingWithoutUsageKeepsUsageUnreported() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    eventStreamResponse(
                            """
                    data: {"id":"chatcmpl_no_usage","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"answer"},"finish_reason":null}]}

                    data: {"id":"chatcmpl_no_usage","object":"chat.completion.chunk","created":1785657600,"model":"gpt-5-mini","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """));
            OpenAiChatOptions options = OpenAiChatOptions
                .builder()
                .baseUrl(server.url("/v1").toString())
                .apiKey("recorded-test-key")
                .model("gpt-5-mini")
                .maxRetries(0)
                .build();
            OpenAiChatModel provider = OpenAiChatModel.builder().options(options).build();

            ModelResponse response =
                    streaming(provider)
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join();

            assertThat(response.message().requireTextOnly()).isEqualTo("answer");
            assertThat(response.usage().inputTokensReported()).isFalse();
            assertThat(response.usage().outputTokensReported()).isFalse();
            assertThat(response.usage().complete()).isFalse();
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    private static SpringAiModel blocking(ChatModel provider) {
        return SpringAiModel
            .builder(provider)
            .invocationMode(SpringAiInvocationMode.BLOCKING)
            .executor(Runnable::run)
            .build();
    }

    private static SpringAiModel streaming(ChatModel provider) {
        return SpringAiModel.builder(provider).invocationMode(SpringAiInvocationMode.STREAMING).build();
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_recorded_1"),
                        "What is the weather in Paris?")),
                List.of(
                        new ModelTool("lookup_weather", "Look up current weather",
                                """
                                {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}
                                """)),
                Map.of("temperature", 0.0, "maxTokens", 128));
    }

    private static ModelRequest localIdentityRequest(String messageId, String marker) {
        AgentMessage message = AgentMessage
            .builder(MessageId.of(messageId), MessageRole.USER)
            .text("same provider-visible prompt")
            .metadata(Map.of("compileflow.local.marker", marker))
            .build();
        return new ModelRequest(List.of(message), List.of(), Map.of("temperature", 0.0, "maxTokens", 128));
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run_recorded_1"), TurnId.of("turn_recorded_1"),
                Instant.now().plusSeconds(60), () -> false);
    }

    private static MockResponse jsonResponse(String body) {
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body);
    }

    private static MockResponse eventStreamResponse(String body) {
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static MockResponse jsonErrorResponse(int status, String body) {
        return new MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body);
    }

    private static void assertUnknown(Runnable invocation, String expectedErrorCode) {
        assertThatThrownBy(invocation::run)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                assertThat(cause.errorCode()).isEqualTo(expectedErrorCode);
            });
    }

    private static void assertToolResponse(ModelResponse response, String responseId, String callId, String finishReason,
            long inputTokens, long outputTokens) {
        assertThat(response.providerResponseId()).contains(responseId);
        assertThat(response.finishReason()).isEqualTo(finishReason);
        assertThat(response.usage().inputTokens()).isEqualTo(inputTokens);
        assertThat(response.usage().outputTokens()).isEqualTo(outputTokens);
        assertThat(response.message().toolCalls())
            .singleElement()
            .satisfies(call -> {
                assertThat(call.id().value()).isEqualTo(callId);
                assertThat(call.toolName()).isEqualTo("lookup_weather");
                assertThat(call.input().raw()).isEqualTo("{\"city\":\"Paris\"}");
            });
    }
}
