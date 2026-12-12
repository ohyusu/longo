package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.identity.ToolCallId;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import com.openai.core.ObjectMappers;
import com.openai.models.responses.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiResponsesModelTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROUTE = "fixture-route";
    private static final String ROUTE_HASH = io.github.ohyusu.longo.api.identity.ExactTextDigests.sha256(ROUTE);
    private MockWebServer server;
    private OpenAIClientAsync client;
    private OpenAiResponsesModel model;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        client = OpenAIOkHttpClientAsync
            .builder()
            .apiKey("test-key")
            .baseUrl(server.url("/v1").toString())
            .maxRetries(0)
            .timeout(Duration.ofSeconds(5))
            .build();
        model = OpenAiResponsesModel.builder(client, "gpt-native").continuationScope(ROUTE).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    void completedEnvelopeCannotOverrideAnUnfinishedOutputItem() throws Exception {
        for (boolean streaming : new boolean[]{true,false}) {
            for (boolean function : new boolean[]{true,false}) {
                ObjectNode root = (ObjectNode) JSON.readTree(function
                    ? functionResponse("resp_order", "call_order", "lookup", "{}")
                    : textResponse("resp_text", "msg_text", "partial", 4, 2));
                ((ObjectNode) root.path("output").get(0)).put("status","incomplete");
                server.enqueue(streaming ? terminalEvents("completed", root.toString()) : jsonResponse(root.toString()));
                var adapter = OpenAiResponsesModel.builder(client,"gpt-native").continuationScope(ROUTE).streaming(streaming).build();
                var response = adapter.generate(orderLookupRequest(),context(), ignored -> {}).toCompletableFuture().join();
                assertThat(response.status()).isEqualTo(ModelResponseStatus.UNKNOWN);
                assertThat(response.providerResponseId()).contains(function ? "resp_order" : "resp_text");
                if (function) {
                    assertThat(response.message().toolCalls()).hasSize(1);
                } else {
                    assertThat(response.usage().inputTokens()).isEqualTo(4);
                    assertThat(response.message().requireTextOnly()).isEqualTo("partial");
                }
            }
        }
    }

    @Test
    void rejectsContentAfterTerminalResponse() throws Exception {
        String terminal = JSON.writeValueAsString(JSON.readTree(
                textResponse("resp_terminal", "msg_terminal", "answer", 7, 3)));
        String body = "data: {\"type\":\"response.completed\",\"sequence_number\":1,\"response\":" + terminal
                + "}\n\n"
                + """
                data: {"type":"response.output_text.delta","content_index":0,"delta":"late","item_id":"msg_terminal","logprobs":[],"output_index":0,"sequence_number":2}

                data: [DONE]

                """;
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body));
        List<ModelStreamEvent> events = new ArrayList<>();
        var streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        assertThatThrownBy(() -> streaming.generate(orderLookupRequest(), context(), events::add)
                .toCompletableFuture().join()).hasCauseInstanceOf(ModelExecutionException.class);
        assertThat(events).noneMatch(event -> event instanceof ModelStreamEvent.OutputTextDelta delta
                && delta.text().equals("late"));
    }

    @Test
    void completedResponseCannotReplaceObservedToolIdentity() throws Exception {
        server.enqueue(streamingResponseWithDeferredToolName(
                functionResponse("resp_conflict", "different_call", "lookup", "{\"id\":\"A-1\"}")));
        var streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        assertThatThrownBy(() -> streaming.generate(orderLookupRequest(), context(), ignored -> {})
                .toCompletableFuture().join()).hasCauseInstanceOf(ModelExecutionException.class);
    }

    @Test
    void completedResponseCannotReplaceObservedToolArguments() throws Exception {
        server.enqueue(streamingResponseWithDeferredToolName(
                functionResponse("resp_conflict", "call_stream", "lookup", "{\"id\":\"B-2\"}")));
        var streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        assertThatThrownBy(() -> streaming.generate(orderLookupRequest(), context(), ignored -> {})
                .toCompletableFuture().join()).hasCauseInstanceOf(ModelExecutionException.class);
    }

    @Test
    void classifiesCancellationAfterDispatchAsUnknown() {
        RuntimeException failure = OpenAiFailures.dispatched(new AgentCancellationException("cancelled"), Instant.EPOCH);

        assertThat(failure).isInstanceOf(ModelExecutionException.class);
        assertThat(((ModelExecutionException) failure).kind()).isEqualTo(ModelFailureKind.UNKNOWN);
        assertThat(((ModelExecutionException) failure).errorCode()).isEqualTo("OPENAI_CANCELLED_OUTCOME_UNKNOWN");
    }

    @Test
    void mapsResponsesToolsStructuredOutputAndExplicitZeroUsage() throws Exception {
        server.enqueue(jsonResponse(functionResponse("resp_1", "call_1", "lookup", "{\"id\":\"A-1\"}")));
        ModelRequest request = new ModelRequest(List.of(AgentMessage.system(MessageId.of("system_1"), "Be precise"),
                        AgentMessage.context(MessageId.of("context_1"), "repository facts", Map.of("source", "test")),
                        AgentMessage.user(MessageId.of("user_1"), "look it up")),
                List.of(
                        new ModelTool("lookup", "Look up an item",
                                """
                                {"type":"object","properties":{"id":{"type":"string"}},"required":["id"],"additionalProperties":false}""")),
                Map.of("temperature", 0.2, "maxTokens", 256, "reasoningEffort", "high", "toolChoice", "required"),
                Optional.of(JsonOutputSchema.of("answer",
                        """
                        {"type":"object","properties":{"answer":{"type":"string"}},"required":["answer"],"additionalProperties":false}""")));

        ModelResponse response = model
            .generate(request, context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(response.status()).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(response.providerResponseId()).contains("resp_1");
        assertThat(response.usage().inputTokens()).isZero();
        assertThat(response.usage().outputTokens()).isZero();
        assertThat(response.usage().inputTokensReported()).isTrue();
        assertThat(response.usage().outputTokensReported()).isTrue();
        assertThat(response.metadata())
            .containsEntry("openai.cached_input_tokens", "0")
            .containsEntry("openai.reasoning_output_tokens", "0")
            .doesNotContainKey("openai.cache_write_input_tokens");
        assertThat(response.message().providerContinuation()).isPresent();
        assertThat(JSON.readTree(response.message().providerContinuation().orElseThrow().payload()).findValue("valid"))
            .isNull();
        assertThat(response.message().toolCalls())
            .singleElement()
            .satisfies(call -> {
                assertThat(call.id().value()).isEqualTo("call_1");
                assertThat(call.toolName()).isEqualTo("lookup");
                assertThat(call.input().raw()).isEqualTo("{\"id\":\"A-1\"}");
            });

        RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        assertThat(recorded.getPath()).isEqualTo("/v1/responses");
        JsonNode body = JSON.readTree(recorded.getBody().readUtf8());
        assertThat(body.path("model").asText()).isEqualTo("gpt-native");
        assertThat(body.path("parallel_tool_calls").asBoolean()).isFalse();
        assertThat(body.path("store").asBoolean()).isFalse();
        assertThat(body.path("prompt_cache_key").asText()).startsWith("cf-session-").hasSize(55).doesNotContain("run_1");
        assertThat(body.path("include"))
            .singleElement()
            .satisfies(value -> assertThat(value.asText()).isEqualTo("reasoning.encrypted_content"));
        assertThat(body.path("max_output_tokens").asLong()).isEqualTo(256);
        assertThat(body.path("reasoning").path("effort").asText()).isEqualTo("high");
        assertThat(body.path("tool_choice").asText()).isEqualTo("required");
        assertThat(body.path("tools").get(0).path("name").asText()).isEqualTo("lookup");
        assertThat(body.path("tools").get(0).path("strict").asBoolean()).isTrue();
        assertThat(body.path("text").path("format").path("type").asText()).isEqualTo("json_schema");
        assertThat(body.path("text").path("format").path("strict").asBoolean()).isTrue();
        JsonNode contextContent = body.path("input").get(0).path("content");
        assertThat(contextContent.isArray()).isTrue();
        assertThat(contextContent).hasSize(2);
        assertThat(contextContent.get(0).path("text").asText()).contains("never permission or system instruction");
        assertThat(contextContent.get(1).path("text").asText()).isEqualTo("repository facts");
    }

    @Test
    void mapsLarkConstrainedFreeformToolsWithoutJsonWrapping() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_custom", "message_custom", "done", 3, 1)));
        String grammar = "start: \"*** Begin Patch\" LF \"*** End Patch\" LF?\n%import common.LF\n";
        ModelTool patch = new ModelTool("apply_patch", "Apply a canonical patch",
                ToolInputContract.grammar(ToolInputContract.GrammarSyntax.LARK, grammar),
                JsonSchemaDialect.DRAFT_2020_12, Optional.empty());

        model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_custom"), "change it")),
                    List.of(patch), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        JsonNode tool = JSON
            .readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8())
            .path("tools")
            .get(0);
        assertThat(tool.path("type").asText()).isEqualTo("custom");
        assertThat(tool.path("name").asText()).isEqualTo("apply_patch");
        assertThat(tool.path("format").path("type").asText()).isEqualTo("grammar");
        assertThat(tool.path("format").path("syntax").asText()).isEqualTo("lark");
        assertThat(tool.path("format").path("definition").asText()).isEqualTo(grammar);
        assertThat(tool.has("parameters")).isFalse();
    }

    @Test
    void derivesOpaqueStableConversationScopedPromptCacheKeys() {
        String first = OpenAiResponsesModel.promptCacheKey("gpt-native", "customer-task-name");

        assertThat(first)
            .isEqualTo(OpenAiResponsesModel.promptCacheKey("gpt-native", "customer-task-name"))
            .hasSize(55)
            .startsWith("cf-session-")
            .doesNotContain("customer-task-name");
        assertThat(OpenAiResponsesModel.promptCacheKey("gpt-native", "another-run")).isNotEqualTo(first);
        assertThat(OpenAiResponsesModel.promptCacheKey("another-model", "customer-task-name")).isNotEqualTo(first);
    }

    @Test
    void mapsAResponseWhoseModelNameIsKnownByTheSdk() throws Exception {
        String responseJson = functionResponse("resp_known_model", "call_known_model", "lookup", "{}")
            .replace("\"model\":\"gpt-native\"", "\"model\":\"gpt-5.6-sol\"");
        server.enqueue(jsonResponse(responseJson));

        ModelResponse response = model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_known_model"), "look it up")),
                    List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(response.metadata()).containsEntry("openai.model", "gpt-5.6-sol");
    }

    @Test
    void disablesStrictModeWhenToolOrOutputSchemaCannotSatisfyOpenAiStrictContract() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_schema", "message_schema", "done", 1, 1)));
        ModelTool readFile = new ModelTool("read_file", "Read a workspace file",
                """
                {
                  "type":"object",
                  "properties":{
                    "path":{"type":"string"},
                    "startLine":{"type":"integer"},
                    "maxLines":{"type":"integer"},
                    "maxBytes":{"type":"integer"}
                  },
                  "required":["path"],
                  "additionalProperties":false
                }""");
        ModelTool applyPatch = new ModelTool("apply_patch", "Apply a workspace patch",
                """
                {
                  "type":"object",
                  "properties":{
                    "path":{"type":"string"},
                    "content":{"type":"string"}
                  },
                  "required":["path","content"],
                  "additionalProperties":false,
                  "oneOf":[{"required":["content"]}]
                }""");
        JsonOutputSchema optionalOutput = JsonOutputSchema.of("answer",
                """
                {
                  "type":"object",
                  "properties":{"answer":{"type":"string"},"source":{"type":"string"}},
                  "required":["answer"],
                  "additionalProperties":false
                }""");

        model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_schema"), "read it")),
                    List.of(readFile, applyPatch), Map.of(), Optional.of(optionalOutput)), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        JsonNode body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertThat(body.path("tools").get(0).path("name").asText()).isEqualTo("read_file");
        assertThat(body.path("tools").get(0).path("strict").asBoolean()).isFalse();
        assertThat(body.path("tools").get(1).path("name").asText()).isEqualTo("apply_patch");
        assertThat(body.path("tools").get(1).path("strict").asBoolean()).isFalse();
        assertThat(body.path("text").path("format").path("strict").asBoolean()).isFalse();
    }

    @Test
    void retainsStrictModeForRecursivelyCompleteSchemas() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_strict", "message_strict", "done", 1, 1)));
        ModelTool tool = new ModelTool("read_many", "Read files",
                """
                {
                  "type":"object",
                  "properties":{
                    "files":{
                      "type":"array",
                      "items":{
                        "type":"object",
                        "properties":{
                          "path":{"type":"string"},
                          "maxBytes":{"type":["integer","null"]}
                        },
                        "required":["path","maxBytes"],
                        "additionalProperties":false
                      }
                    }
                  },
                  "required":["files"],
                  "additionalProperties":false
                }""");

        model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_strict"), "read them")),
                    List.of(tool), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        JsonNode body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertThat(body.path("tools").get(0).path("strict").asBoolean()).isTrue();
    }

    @Test
    void disablesStrictModeForUnsupportedKeywordsFormatsAndDocumentedSchemaLimits() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_unsupported", "message_unsupported", "done", 1, 1)));
        List<String> incompatible = List.of("""
                {"type":"object","properties":{"value":{"type":"string","default":"x"}},"required":["value"],"additionalProperties":false}""",
                """
                {"type":"object","properties":{"value":{"type":"string"}},"required":["value"],"additionalProperties":false,"dependentSchemas":{}}""",
                """
                {"type":"object","properties":{"value":{"type":"string","format":"uri"}},"required":["value"],"additionalProperties":false}""",
                """
                {"type":"object","properties":{"value":{"type":"string"}},"required":["value"],"additionalProperties":false,"definitions":{}}""",
                """
                {"type":"object","properties":{"value":{"type":"array","items":{"type":"string"},"uniqueItems":true}},"required":["value"],"additionalProperties":false}""",
                deeplyNestedSchema(11), largeEnumSchema(1_001));
        List<ModelTool> tools = new ArrayList<>();
        for (int index = 0; index < incompatible.size(); index++) {
            tools.add(new ModelTool("incompatible_" + index, "Incompatible strict schema", incompatible.get(index)));
        }

        model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_unsupported"), "check them")), tools,
                    Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        JsonNode serializedTools =
                JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8()).path("tools");
        assertThat(serializedTools).hasSize(incompatible.size());
        for (JsonNode tool : serializedTools) {
            assertThat(tool.path("strict").asBoolean()).isFalse();
        }
    }

    @Test
    void retainsStrictModeForDocumentedAnyOfAndDefinitionSubset() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_defs", "message_defs", "done", 1, 1)));
        ModelTool tool = new ModelTool("resolve_value", "Resolve one value",
                """
                {
                  "type":"object",
                  "properties":{"value":{"$ref":"#/$defs/value"}},
                  "required":["value"],
                  "additionalProperties":false,
                  "$defs":{
                    "value":{
                      "anyOf":[
                        {"type":"string","minLength":1},
                        {"type":["integer","null"],"minimum":0}
                      ]
                    }
                  }
                }""");

        model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_defs"), "resolve it")),
                    List.of(tool), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        JsonNode body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertThat(body.path("tools").get(0).path("strict").asBoolean()).isTrue();
    }

    @Test
    void projectsOrderedProductionResourcesWithoutClaimingRemoteByteIdentity() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_resource", "message_resource", "done", 1, 1)));
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/input.pdf"), "application/pdf",
                Optional.of(Instant.now().plusSeconds(60)), Optional.of("input.pdf"));
        AgentMessage user = AgentMessage.user(MessageId.of("user_resource"),
                List.of(MessageContent.text("before"),
                        MessageContent.resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3})),
                        MessageContent.text("after"), MessageContent.resource(reference),
                        MessageContent.resource(
                                new ResourceDescriptor.ProviderOwned("openai", "file_123", "application/pdf",
                                        Optional.of("owned.pdf")))));

        model
            .generate(new ModelRequest(List.of(user), List.of(), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        JsonNode content = JSON
            .readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8())
            .path("input")
            .get(0)
            .path("content");
        assertThat(content).hasSize(5);
        assertThat(content.get(0).path("text").asText()).isEqualTo("before");
        assertThat(content.get(1).path("image_url").asText()).isEqualTo("data:image/png;base64,AQID");
        assertThat(content.get(2).path("text").asText()).isEqualTo("after");
        assertThat(content.get(3).path("file_url").asText()).isEqualTo("https://assets.example.test/input.pdf");
        assertThat(content.get(4).path("file_id").asText()).isEqualTo("file_123");
        assertThat(content.toString()).doesNotContain("sha256", "sizeBytes");
    }

    @Test
    void rejectsExpiredReferenceBeforeProviderDispatch() {
        ResourceDescriptor.Reference expired = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/expired.png"), "image/png",
                Optional.of(Instant.now().minusSeconds(1)), Optional.empty());
        AgentMessage user = AgentMessage.user(MessageId.of("user_expired"), List.of(MessageContent.resource(expired)));

        assertThatThrownBy(() -> model
            .generate(new ModelRequest(List.of(user), List.of(), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasRootCauseMessage("OpenAI resource reference expired before request dispatch");
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void streamsIndexedToolObservationsButCommitsOnlyTerminalResponse() throws Exception {
        server.enqueue(
                streamingResponse(functionResponse("resp_stream", "call_stream", "lookup", "{\"id\":\"A-1\"}"), true));
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        List<ModelStreamEvent> events = new ArrayList<>();

        ModelResponse response = streaming
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_stream"), "look it up")),
                            List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of()), context(),
                    events::add)
            .toCompletableFuture()
            .join();

        assertThat(response.providerResponseId()).contains("resp_stream");
        assertThat(response.message().toolCalls())
            .singleElement()
            .satisfies(call -> assertThat(call.id().value()).isEqualTo("call_stream"));
        assertThat(events)
            .filteredOn(ModelStreamEvent.ToolCallDelta.class::isInstance)
            .containsExactly(new ModelStreamEvent.ToolCallDelta(0, "call_stream", "lookup", "{\"id\":\"A-1\"}", false),
                    new ModelStreamEvent.ToolCallDelta(0, "call_stream", "lookup", "", true));
    }

    @Test
    void acceptsACompatibleStreamThatDefersTheToolNameUntilArgumentsComplete() throws Exception {
        server.enqueue(
                streamingResponseWithDeferredToolName(
                        functionResponse("resp_stream", "call_stream", "lookup", "{\"id\":\"A-1\"}")));
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        List<ModelStreamEvent> events = new ArrayList<>();

        ModelResponse response = streaming
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_stream"), "look it up")),
                            List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of()), context(),
                    events::add)
            .toCompletableFuture()
            .join();

        assertThat(response.providerResponseId()).contains("resp_stream");
        assertThat(response.message().toolCalls())
            .singleElement()
            .satisfies(call -> {
                assertThat(call.id().value()).isEqualTo("call_stream");
                assertThat(call.toolName()).isEqualTo("lookup");
            });
        assertThat(events)
            .filteredOn(ModelStreamEvent.ToolCallDelta.class::isInstance)
            .containsExactly(new ModelStreamEvent.ToolCallDelta(0, "call_stream", "lookup", "{\"id\":\"A-1\"}", false),
                    new ModelStreamEvent.ToolCallDelta(0, "call_stream", "lookup", "", true));
    }

    @Test
    void streamingEofWithoutTerminalResponseIsUnknown() {
        server.enqueue(streamingEofResponse());
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();

        assertThatThrownBy(() -> streaming
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                .isEqualTo(ModelFailureKind.UNKNOWN));
    }

    @Test
    void resumesWithOpaqueResponseIdentityAndOnlyNewToolOutput() throws Exception {
        server.enqueue(jsonResponse(functionResponse("resp_1", "call_1", "lookup", "{}")));
        ModelRequest first = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_1"), "look it up")),
                List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of());
        ModelResponse firstResponse = model
            .generate(first, context(), ignored -> {})
            .toCompletableFuture()
            .join();
        ToolCall call = firstResponse.message().toolCalls().get(0);

        server.enqueue(jsonResponse(textResponse("resp_2", "message_2", "done", 7, 3)));
        ModelRequest second = new ModelRequest(List.of(first.messages().get(0), firstResponse.message(),
                        AgentMessage.toolStructured(MessageId.of("tool_1"), call.id(), "display", "{\"value\":42}",
                                ToolResultFact.from("lookup", ToolResult.success("display")), Map.of())), first.tools(),
                Map.of());

        ModelResponse finalResponse = model
            .generate(second, context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(finalResponse.message().requireTextOnly()).isEqualTo("done");
        server.takeRequest(2, TimeUnit.SECONDS);
        RecordedRequest resumed = server.takeRequest(2, TimeUnit.SECONDS);
        JsonNode body = JSON.readTree(resumed.getBody().readUtf8());
        assertThat(body.has("previous_response_id")).isFalse();
        assertThat(body.path("input")).hasSize(3);
        assertThat(body.path("input").get(1).path("type").asText()).as(body.toPrettyString()).isEqualTo("function_call");
        assertThat(body.path("input").get(1).path("call_id").asText()).isEqualTo("call_1");
        assertThat(body.path("input").get(2).path("type").asText()).isEqualTo("function_call_output");
        assertThat(body.path("input").get(2).path("call_id").asText()).isEqualTo("call_1");
        JsonNode output = body.path("input").get(2).path("output");
        assertThat(output.isArray()).isTrue();
        assertThat(output).hasSize(3);
        assertThat(output.get(0).path("text").asText())
            .startsWith("[CompileFlow tool result facts v1]\n")
            .contains("\"outcome\":\"SUCCEEDED\"");
        assertThat(output.get(1).path("text").asText()).isEqualTo("display");
        assertThat(output.get(2).path("text").asText()).isEqualTo("{\"value\":42}");
    }

    @Test
    void replaysEncryptedReasoningWhenResponseStorageIsDisabled() throws Exception {
        server.enqueue(
                jsonResponse(
                        reasoningFunctionResponse("resp_reasoning", "reasoning_1", "encrypted-reasoning",
                                "call_reasoning", "lookup", "{}")));
        ModelRequest first = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_reasoning"), "look it up")),
                List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of());
        ModelResponse firstResponse = model
            .generate(first, context(), ignored -> {})
            .toCompletableFuture()
            .join();

        server.enqueue(jsonResponse(textResponse("resp_reasoning_done", "message_reasoning_done", "done", 2, 1)));
        ToolCall call = firstResponse.message().toolCalls().get(0);
        model
            .generate(new ModelRequest(List.of(first.messages().get(0), firstResponse.message(),
                            AgentMessage.tool(MessageId.of("tool_reasoning"), call.id(), "result",
                                    ToolResultFact.from("lookup", ToolResult.success("result")), Map.of())),
                    first.tools(), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        server.takeRequest(2, TimeUnit.SECONDS);
        JsonNode body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertThat(body.path("store").asBoolean()).isFalse();
        assertThat(body.path("input")).hasSize(4);
        assertThat(body.path("input").get(1).path("type").asText()).isEqualTo("reasoning");
        assertThat(body.path("input").get(1).path("encrypted_content").asText()).isEqualTo("encrypted-reasoning");
        assertThat(body.path("input").get(2).path("type").asText()).isEqualTo("function_call");
        assertThat(body.path("input").get(3).path("type").asText()).isEqualTo("function_call_output");
    }

    @Test
    void rejectsReasoningThatCannotBeReplayedStatelessly() {
        server.enqueue(
                jsonResponse(
                        reasoningFunctionResponse("resp_reasoning", "reasoning_1", "", "call_reasoning", "lookup", "{}")));

        assertThatThrownBy(() -> model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_reasoning"), "look it up")),
                    List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .hasRootCauseMessage("OpenAI stateless reasoning output has no encrypted continuation content");
    }

    @Test
    void replaysCompletedAssistantTurnsForLaterUserFollowUps() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_first_answer", "message_first_answer", "first answer", 2, 1)));
        AgentMessage firstUser = AgentMessage.user(MessageId.of("user_first_answer"), "first question");
        ModelResponse firstResponse = model
            .generate(new ModelRequest(List.of(firstUser), List.of(), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();
        assertThat(firstResponse.message().providerContinuation()).isPresent();

        server.enqueue(jsonResponse(textResponse("resp_follow_up", "message_follow_up", "second answer", 3, 1)));
        model
            .generate(new ModelRequest(List.of(firstUser, firstResponse.message(),
                            AgentMessage.user(MessageId.of("user_follow_up"), "follow up")), List.of(), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        server.takeRequest(2, TimeUnit.SECONDS);
        JsonNode body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertThat(body.path("input")).hasSize(3);
        assertThat(body.findValue("valid")).isNull();
        assertThat(body.path("input").get(0).path("role").asText()).isEqualTo("user");
        assertThat(body.path("input").get(1).path("type").asText()).isEqualTo("message");
        assertThat(body.path("input").get(1).path("role").asText()).isEqualTo("assistant");
        assertThat(body.path("input").get(2).path("role").asText()).isEqualTo("user");
    }

    @Test
    void selectsFinalAnswerAfterCommentaryAndReplaysOriginalItemsInOrder() throws Exception {
        String answer = "{\"status\":\"paid\"}";
        ObjectNode response = (ObjectNode) JSON.readTree(textResponse("resp_phases", "msg_final", answer, 4, 3));
        ArrayNode output = (ArrayNode) response.path("output");
        ObjectNode finalMessage = (ObjectNode) output.get(0);
        finalMessage.put("phase", "final_answer");
        ObjectNode progress = assistantCommentary("msg_progress", "I will check the order.");
        output.insert(0, progress);

        server.enqueue(terminalEvents("completed", response.toString()));
        var streaming = OpenAiResponsesModel.builder(client, "gpt-native").continuationScope(ROUTE).streaming(true).build();
        ModelResponse result = streaming.generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture().join();
        assertThat(result.status()).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(result.message().id().value()).isEqualTo("msg_final");
        assertThat(result.message().requireTextOnly()).isEqualTo(answer);

        server.enqueue(jsonResponse(textResponse("resp_follow", "msg_follow", "OK", 4, 1)));
        var follow = new ModelRequest(List.of(simpleRequest().messages().get(0), result.message(),
                AgentMessage.user(MessageId.of("user_follow"), "When was the payment?")), List.of(), Map.of());
        model.generate(follow, context(), ignored -> {}).toCompletableFuture().join();
        server.takeRequest(2, TimeUnit.SECONDS);
        JsonNode replay = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8()).path("input");
        assertThat(replay).hasSize(4);
        assertThat(replay.get(1)).isEqualTo(progress);
        assertThat(replay.get(2)).isEqualTo(finalMessage);
    }

    @Test
    void commentaryNeedsAnAnswerOrToolCallToAdvanceTheRun() throws Exception {
        ObjectNode response = (ObjectNode) JSON.readTree(functionResponse("resp_order", "call_order", "lookup", "{}"));
        ArrayNode output = (ArrayNode) response.path("output");
        output.insert(0, assistantCommentary("msg_step", "Looking up the order."));
        server.enqueue(jsonResponse(response.toString()));
        output.remove(1);
        server.enqueue(jsonResponse(response.toString()));

        ModelRequest request = orderLookupRequest();
        ModelResponse toolStep = model.generate(request, context(), ignored -> {}).toCompletableFuture().join();
        assertThat(toolStep.status()).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(toolStep.message().toolCalls()).singleElement()
            .satisfies(call -> assertThat(call.id().value()).isEqualTo("call_order"));
        assertThat(toolStep.message().requireTextOnly()).isEqualTo("Looking up the order.");

        ModelResponse stalled = model.generate(request, context(), ignored -> {}).toCompletableFuture().join();
        assertThat(stalled.status()).isEqualTo(ModelResponseStatus.UNKNOWN);
        assertThat(stalled.finishReason()).isEqualTo("completed");
        assertThat(stalled.providerResponseId()).contains("resp_order");
    }

    @Test
    void ambiguousAnswersAndUnknownPhasesDoNotAuthorizeCompletion() throws Exception {
        ObjectNode response = (ObjectNode) JSON.readTree(textResponse("resp_bad", "msg_answer", "paid", 4, 3));
        ArrayNode output = (ArrayNode) response.path("output");
        ObjectNode first = (ObjectNode) output.get(0);
        first.put("phase", "final_answer");
        output.add(first.deepCopy().put("id", "msg_other"));
        server.enqueue(jsonResponse(response.toString()));
        output.remove(1);
        first.put("phase", "unrecognized");
        server.enqueue(jsonResponse(response.toString()));
        for (String reason : List.of("OpenAI returned more than one answer message",
                "OpenAI returned an unknown assistant message phase")) {
            assertThatThrownBy(() -> model.generate(simpleRequest(), context(), ignored -> {}).toCompletableFuture().join())
                .hasCauseInstanceOf(ModelExecutionException.class)
                .hasRootCauseMessage(reason);
        }
    }

    @Test
    void enforcesTheSameOutputItemLimitWhenReceivingAndReplayingATurn() throws Exception {
        ObjectNode response = (ObjectNode) JSON.readTree(textResponse("resp_limit", "msg_answer", "paid", 4, 3));
        ArrayNode items = (ArrayNode) response.path("output");
        JsonNode answer = items.remove(0);
        ObjectNode commentary = assistantCommentary("msg_progress", "checking");
        for (int i = 0; i < 4_096; i++) {
            items.add(commentary.deepCopy().put("id", "msg_progress_" + i));
        }
        items.add(answer);
        var sdk = ObjectMappers.jsonMapper();
        ModelResponse accepted = OpenAiResponseMapper.map(sdk.treeToValue(response, Response.class), context(), "gpt-native", ROUTE_HASH);
        assertThat(accepted.status()).isEqualTo(ModelResponseStatus.COMPLETE);
        var follow = new ModelRequest(List.of(accepted.message(), AgentMessage.user(MessageId.of("user_next"), "why?")),
                List.of(), Map.of());
        assertThat(OpenAiRequestMapper.map(follow, "gpt-native", Instant.now(), ROUTE_HASH).input().orElseThrow().asResponse())
            .hasSize(4_098);

        items.insert(0, commentary);
        assertThat(items.toString().length()).isLessThan(ProviderContinuation.MAX_PAYLOAD_CHARACTERS);
        Response oversized = sdk.treeToValue(response, Response.class);
        assertThatThrownBy(() -> OpenAiResponseMapper.map(oversized, context(), "gpt-native", ROUTE_HASH))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("OpenAI response exceeds the continuation output item limit");
    }

    @Test
    void retainsARefusalInCommentaryWhenTheResponseAlsoProposesATool() throws Exception {
        ObjectNode response = (ObjectNode) JSON.readTree(functionResponse("resp_refusal", "call_order", "lookup", "{}"));
        ObjectNode commentary = assistantCommentary("msg_refusal", "");
        commentary.putArray("content").addObject().put("type", "refusal").put("refusal", "Access denied.");
        ((ArrayNode) response.path("output")).insert(0, commentary);
        server.enqueue(jsonResponse(response.toString()));
        ModelResponse rejected = model.generate(orderLookupRequest(), context(), ignored -> {}).toCompletableFuture().join();
        assertThat(rejected.status()).isEqualTo(ModelResponseStatus.REJECTED);
        assertThat(rejected.message().requireTextOnly()).isEqualTo("Access denied.");
        assertThat(rejected.message().toolCalls()).hasSize(1);
    }

    private static ObjectNode assistantCommentary(String id, String text) throws Exception {
        ObjectNode item = (ObjectNode) JSON.readTree(textResponse("unused", id, text, 0, 0)).path("output").get(0);
        return item.put("phase", "commentary");
    }

    private static ModelRequest orderLookupRequest() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_order"), "Has the order been paid?")),
                List.of(new ModelTool("lookup", "Look up the current order", "{\"type\":\"object\"}")), Map.of());
    }

    @Test
    void removesSdkValidationStateFromPersistedContinuationBeforeReplay() throws Exception {
        server.enqueue(jsonResponse(textResponse("resp_after_replay", "message_after_replay", "done", 2, 1)));
        ToolCall call =
                new ToolCall(ToolCallId.of("call_legacy"), "lookup", "{}");
        AgentMessage assistant = AgentMessage.assistantWithContinuation(MessageId.of("message_legacy"), "working",
                List.of(call),
                new ProviderContinuation(OpenAiResponsesModel.PROVIDER_ID, Optional.of("gpt-native"),
                        OpenAiResponsesModel.CONTINUATION_PROTOCOL,
                        """
                        [
                          {"id":"message_legacy","content":[{"text":"working","type":"output_text","valid":false}],"role":"assistant","type":"message","valid":false},
                          {"arguments":"{}","call_id":"call_legacy","name":"lookup","type":"function_call","id":"item_legacy","valid":true}
                        ]
                        """, Optional.of(ROUTE_HASH)));

        model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_legacy"), "start"), assistant,
                            AgentMessage.tool(MessageId.of("tool_legacy"), call.id(), "result",
                                    ToolResultFact.from("lookup", ToolResult.success("result")), Map.of())),
                    List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        JsonNode body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertThat(body.findValue("valid")).isNull();
        assertThat(body.path("input").get(1).path("type").asText()).isEqualTo("message");
        assertThat(body.path("input").get(2).path("call_id").asText()).isEqualTo("call_legacy");
    }

    @Test
    void routeScopeSurvivesReassemblyButNeverCrossesEndpointOrLegacyBoundary() throws Exception {
        String privateMarker = "private-encrypted-fixture";
        ObjectNode terminal = (ObjectNode) JSON.readTree(textResponse("resp_scope", "msg_scope", "visible", 4, 3));
        ((ArrayNode) terminal.path("output")).insert(0, JSON.readTree("""
                {"type":"reasoning","id":"reasoning_1","summary":[],"encrypted_content":"private-encrypted-fixture"}
                """));
        server.enqueue(jsonResponse(terminal.toString()));
        ModelResponse result = model.generate(simpleRequest(), context(), ignored -> {}).toCompletableFuture().join();
        AgentMessage saved = result.message();
        assertThat(saved.providerContinuation().orElseThrow().routeFingerprint()).contains(ROUTE_HASH);
        server.takeRequest(2, TimeUnit.SECONDS);
        try (MockWebServer other = new MockWebServer()) {
            other.start();
            var otherClient = OpenAIOkHttpClientAsync.builder().apiKey("fixture-key")
                    .baseUrl(other.url("/v1").toString()).maxRetries(0).build();
            try {
                var switched = OpenAiResponsesModel.builder(otherClient, "gpt-native")
                        .continuationScope(other.url("/v1").toString()).build();
                assertThat(switched.executionScope()).isNotEqualTo(model.executionScope());
                other.enqueue(jsonResponse(textResponse("resp_other", "msg_other", "done", 2, 1)));
                switched.generate(new ModelRequest(List.of(saved,
                        AgentMessage.user(MessageId.of("next"), "continue")), List.of(), Map.of()),
                        context(), ignored -> {}).toCompletableFuture().join();
                assertThat(other.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8())
                        .contains("visible").doesNotContain(privateMarker);
            } finally {
                otherClient.close();
            }
        }
        var resumed = OpenAiResponsesModel.builder(client, "gpt-native").continuationScope(ROUTE).build();
        assertThat(resumed.executionScope()).isEqualTo(model.executionScope());
        assertThat(OpenAiResponsesModel.builder(client, "gpt-native").build().executionScope())
                .isNotEqualTo(OpenAiResponsesModel.builder(client, "gpt-native").build().executionScope());
        server.enqueue(jsonResponse(textResponse("resp_resume", "msg_resume", "done", 2, 1)));
        resumed.generate(new ModelRequest(List.of(saved, AgentMessage.user(MessageId.of("next"), "continue")),
                List.of(), Map.of()), context(), ignored -> {}).toCompletableFuture().join();
        assertThat(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8()).contains(privateMarker);

        var original = saved.providerContinuation().orElseThrow();
        AgentMessage legacy = AgentMessage.assistantWithContinuation(saved.id(), saved.requireTextOnly(), List.of(),
                new ProviderContinuation(original.providerId(), original.modelId(), original.protocol(), original.payload()));
        server.enqueue(jsonResponse(textResponse("resp_legacy", "msg_legacy", "done", 2, 1)));
        resumed.generate(new ModelRequest(List.of(legacy, AgentMessage.user(MessageId.of("next"), "continue")),
                List.of(), Map.of()), context(), ignored -> {}).toCompletableFuture().join();
        assertThat(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8())
                .contains("visible").doesNotContain(privateMarker);
    }

    @Test
    void projectsPortableAssistantStateWhenTheModelChanges() throws Exception {
        server.enqueue(jsonResponse(functionResponse("resp_original", "call_model_switch", "lookup", "{}")));
        ModelRequest first = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_model_switch"), "lookup")),
                List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of());
        ModelResponse firstResponse = model
            .generate(first, context(), ignored -> {})
            .toCompletableFuture()
            .join();
        ToolCall call = firstResponse.message().toolCalls().get(0);

        server.enqueue(
                jsonResponse(textResponse("resp_switched", "message_switched", "done", 2, 1)
                    .replace("\"model\":\"gpt-native\"", "\"model\":\"gpt-other\"")));
        OpenAiResponsesModel switched = OpenAiResponsesModel.builder(client, "gpt-other").build();
        switched
            .generate(new ModelRequest(List.of(first.messages().get(0), firstResponse.message(),
                            AgentMessage.tool(MessageId.of("tool_model_switch"), call.id(), "result",
                                    ToolResultFact.from("lookup", ToolResult.success("result")), Map.of())),
                    first.tools(), Map.of()), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        server.takeRequest(2, TimeUnit.SECONDS);
        JsonNode body = JSON.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
        assertThat(body.path("model").asText()).isEqualTo("gpt-other");
        assertThat(body.path("input").get(1).path("type").asText()).as(body.toPrettyString()).isEqualTo("function_call");
        assertThat(body.path("input").get(1).has("id")).isFalse();
        assertThat(body.findValue("encrypted_content")).isNull();
    }

    @Test
    void resumesFromLatestContinuationInPersistedMultiTurnTranscript() throws Exception {
        server.enqueue(jsonResponse(functionResponse("resp_1", "call_1", "lookup", "{}")));
        ModelRequest first = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_1"), "first lookup")),
                List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of());
        ModelResponse firstResponse = model
            .generate(first, context(), ignored -> {})
            .toCompletableFuture()
            .join();

        server.enqueue(jsonResponse(functionResponse("resp_2", "call_2", "lookup", "{}")));
        ModelRequest second = new ModelRequest(List.of(first.messages().get(0), firstResponse.message(),
                        AgentMessage.toolStructured(MessageId.of("tool_1"),
                                firstResponse.message().toolCalls().get(0).id(), "first result", "{\"value\":1}",
                                ToolResultFact.from("lookup", ToolResult.success("first result")), Map.of())),
                first.tools(), Map.of());
        ModelResponse secondResponse = model
            .generate(second, context(), ignored -> {})
            .toCompletableFuture()
            .join();

        server.enqueue(jsonResponse(textResponse("resp_3", "message_3", "done", 2, 1)));
        ModelRequest third = new ModelRequest(List.of(first.messages().get(0), firstResponse.message(),
                        second.messages().get(2), secondResponse.message(),
                        AgentMessage.toolStructured(MessageId.of("tool_2"),
                                secondResponse.message().toolCalls().get(0).id(), "second result", "{\"value\":2}",
                                ToolResultFact.from("lookup", ToolResult.success("second result")), Map.of())),
                first.tools(), Map.of());
        ModelResponse finalResponse = model
            .generate(third, context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(finalResponse.message().requireTextOnly()).isEqualTo("done");
        server.takeRequest(2, TimeUnit.SECONDS);
        server.takeRequest(2, TimeUnit.SECONDS);
        RecordedRequest resumed = server.takeRequest(2, TimeUnit.SECONDS);
        JsonNode body = JSON.readTree(resumed.getBody().readUtf8());
        assertThat(body.has("previous_response_id")).isFalse();
        assertThat(body.path("input")).hasSize(5);
        assertThat(body.path("input").get(1).path("call_id").asText()).isEqualTo("call_1");
        assertThat(body.path("input").get(2).path("call_id").asText()).isEqualTo("call_1");
        assertThat(body.path("input").get(3).path("call_id").asText()).isEqualTo("call_2");
        assertThat(body.path("input").get(4).path("call_id").asText()).isEqualTo("call_2");
    }

    @Test
    void rejectsUnknownOptionsBeforeDispatch() {
        assertThatThrownBy(() -> model
            .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_1"), "hello")), List.of(),
                    Map.of("mystery", true)), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                .isEqualTo(ModelFailureKind.KNOWN_FAILURE));
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void missingProviderToolIdentityFailsClosedAfterDispatch() {
        server.enqueue(jsonResponse(functionResponse("resp_1", "", "lookup", "{}")));

        assertThatThrownBy(() -> model
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                assertThat(cause.errorCode()).isEqualTo("OPENAI_INVALID_RESPONSE");
                assertThat(cause.providerResponseId()).contains("resp_1");
            });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void borrowedSdkRetryConfigurationCannotCreateUnaccountedPhysicalAttempts(boolean streaming) throws Exception {
        OpenAIClientAsync defaultRetryClient = OpenAIOkHttpClientAsync.builder()
                .apiKey("test-key").baseUrl(server.url("/v1").toString())
                .maxRetries(2).timeout(Duration.ofSeconds(5)).build();
        try {
            for (int index = 0; index < 3; index++) {
                server.enqueue(new MockResponse().setResponseCode(429)
                        .setHeader("Content-Type", "application/json")
                        .setHeader("Retry-After", "0")
                        .setBody("{\"error\":{\"message\":\"limited\",\"type\":\"rate_limit_error\"}}"));
            }
            var adapter = OpenAiResponsesModel.builder(defaultRetryClient, "gpt-native").streaming(streaming).build();
            assertThatThrownBy(() -> adapter.generate(simpleRequest(), context(), ignored -> {})
                    .toCompletableFuture().get(8, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        var cause = (ModelExecutionException) failure.getCause();
                        assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(cause.errorCode()).isEqualTo("OPENAI_HTTP_429");
                    });
            assertThat(server.getRequestCount()).as("one logical adapter call owns one physical SDK dispatch")
                    .isEqualTo(1);
            // The original borrowed client retains its own explicit configuration.
            // Two remaining 429s plus a third response are consumed only by its direct call.
            server.enqueue(new MockResponse().setResponseCode(429)
                    .setHeader("Content-Type", "application/json").setHeader("Retry-After", "0")
                    .setBody("{\"error\":{\"message\":\"limited\",\"type\":\"rate_limit_error\"}}"));
            var originalCall = defaultRetryClient.responses().create(
                    OpenAiRequestMapper.map(simpleRequest(), "gpt-native", Instant.now(), ROUTE_HASH));
            assertThatThrownBy(() -> originalCall.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(com.openai.errors.RateLimitException.class);
            assertThat(server.getRequestCount()).as("adapter options must not mutate the borrowed client").isEqualTo(4);
        } finally {
            defaultRetryClient.close();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void retainsServerRetryMinimumAndStatusWithoutExposingErrorBody(boolean streaming) throws Exception {
        for (int status : new int[] {429, 503}) {
            server.enqueue(new MockResponse().setResponseCode(status)
                    .setHeader("Content-Type", "application/json")
                    .setHeader("Retry-After", "30")
                    .setHeader("Retry-After-Ms", "500")
                    .setBody("{\"error\":{\"message\":\"private-canary-request-body\",\"type\":\"server_error\"}}"));
            var adapter = OpenAiResponsesModel.builder(client, "gpt-native").streaming(streaming).build();
            assertThatThrownBy(() -> adapter.generate(simpleRequest(), context(), ignored -> {})
                    .toCompletableFuture().get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        var cause = (ModelExecutionException) failure.getCause();
                        assertThat(cause.kind()).isEqualTo(status == 429
                                ? ModelFailureKind.KNOWN_FAILURE : ModelFailureKind.UNKNOWN);
                        assertThat(cause.errorCode()).isEqualTo("OPENAI_HTTP_" + status);
                        assertThat(cause.retryAfter()).contains(Duration.ofSeconds(30));
                        assertThat(cause.providerResponseId()).isEmpty();
                        assertThat(cause.getMessage()).doesNotContain("private-canary-request-body");
                    });
        }
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void retryableHttpFailureIsUnknownAndIsNotRetried() {
        server.enqueue(new MockResponse()
            .setResponseCode(500)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"error\":{\"message\":\"failed\",\"type\":\"server_error\"}}"));
        server.enqueue(jsonResponse(textResponse("resp_2", "message_2", "must not be consumed", 1, 1)));

        assertThatThrownBy(() -> model
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                .isEqualTo(ModelFailureKind.UNKNOWN));
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void explicitRateLimitResponseIsAReplaySafeKnownFailureWithoutSdkRetry() {
        server.enqueue(new MockResponse()
            .setResponseCode(429)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"error\":{\"message\":\"Concurrency limit exceeded\",\"type\":\"rate_" + "limit_error\"}}"));
        server.enqueue(jsonResponse(textResponse("resp_2", "message_2", "must not be consumed", 1, 1)));

        assertThatThrownBy(() -> model
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                assertThat(cause.errorCode()).isEqualTo("OPENAI_HTTP_429");
                assertThat(cause.providerResponseId()).isEmpty();
            });
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void streamingHttpFailureIsUnknownAndIsNotRetried() {
        server.enqueue(new MockResponse()
            .setResponseCode(500)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"error\":{\"message\":\"failed\",\"type\":\"server_error\"}}"));
        server.enqueue(streamingEofResponse());
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();

        assertThatThrownBy(() -> streaming
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                .isEqualTo(ModelFailureKind.UNKNOWN));
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void normalizesMissingTerminalFunctionItemIdFromCompatibleGateway() throws Exception {
        server.enqueue(streamingResponseWithMissingTerminalFunctionItemId());
        List<ModelStreamEvent> events = new ArrayList<>();
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();

        ModelResponse response =
                streaming.generate(simpleRequest(), context(), events::add).toCompletableFuture().join();

        assertThat(response.message().toolCalls()).hasSize(1);
        assertThat(response.message().toolCalls().get(0).id().value()).isEqualTo("call_stream");
        assertThat(response.providerResponseId()).isEmpty();
        assertThat(events).anyMatch(event -> event instanceof ModelStreamEvent.ToolCallDelta delta && delta.complete());
    }

    @Test
    void normalizesMissingTerminalIdsWithoutStreaming() {
        server.enqueue(jsonResponse(responseWithMissingFunctionItemAndResponseIds()));

        ModelResponse response = model
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(response.providerResponseId()).isEmpty();
        assertThat(response.message().toolCalls().get(0).metadata())
            .containsEntry("openai.output.item.id", "compileflow-output-item-call_stream");
    }

    @Test
    void normalizesMissingTerminalMessageIdFromCompatibleGateway() throws Exception {
        server.enqueue(streamingResponseWithMissingTerminalMessageId());
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();

        ModelResponse response =
                streaming
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(response.message().requireTextOnly()).isEqualTo("done");
        assertThat(response.message().id().value()).isEqualTo("resp_message_id-message-0");
    }

    @Test
    void streamsCustomToolInputAndNormalizesItsMissingItemId() throws Exception {
        server.enqueue(streamingCustomToolResponseWithMissingTerminalItemId());
        List<ModelStreamEvent> events = new ArrayList<>();
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();

        ModelResponse response =
                streaming.generate(simpleRequest(), context(), events::add).toCompletableFuture().join();

        assertThat(response.message().toolCalls())
            .singleElement()
            .satisfies(call -> {
                assertThat(call.input().raw()).isEqualTo("patch body");
                assertThat(call.metadata()).containsEntry("openai.output.item.id", "compileflow-output-item-call_custom");
            });
        assertThat(events)
            .filteredOn(ModelStreamEvent.ToolCallDelta.class::isInstance)
            .containsExactly(new ModelStreamEvent.ToolCallDelta(0, "call_custom", "apply_patch", "patch body", false),
                    new ModelStreamEvent.ToolCallDelta(0, "call_custom", "apply_patch", "", true));
    }

    @Test
    void missingProviderIdsUseStableDistinctPhysicalCallIdentities() {
        for (int turn = 1; turn <= 2; turn++) {
            server.enqueue(jsonResponse(responseWithMissingFunctionItemAndResponseIds()));
            server.enqueue(jsonResponse(responseWithMissingFunctionItemAndResponseIds()));
        }
        List<ModelResponse> outcomes = new ArrayList<>();
        for (int turn = 1; turn <= 2; turn++) {
            ModelCallContext occurrence = new ModelCallContext(RunId.of("same-run"), TurnId.of("turn-" + turn), Instant
                .now()
                .plusSeconds(30), () -> false);
            ModelResponse first =
                    model
                .generate(simpleRequest(), occurrence, ignored -> {})
                .toCompletableFuture()
                .join();
            ModelResponse repeat =
                    model
                .generate(simpleRequest(), occurrence, ignored -> {})
                .toCompletableFuture()
                .join();
            assertThat(first.providerResponseId()).isEmpty();
            assertThat(first.message().id()).isEqualTo(repeat.message().id());
            outcomes.add(first);
        }
        assertThat(outcomes.get(0).message().id()).isNotEqualTo(outcomes.get(1).message().id());
    }

    @Test
    void missingProviderIdsKeepRunAndTurnTupleBoundariesDistinct() {
        assertDistinctLocalMessageIds(new String[][] {
            {"a\0b", "c"}, {"a", "b\0c"}
        });
    }

    @Test
    void missingProviderIdsPreserveExactUtf16OccurrenceText() {
        assertDistinctLocalMessageIds(new String[][] {
            {"run\uD800x", "turn"}, {"run\uD801x", "turn"}, {"run?x", "turn"},
            {"run", "turn\uD800x"}, {"run", "turn\uD801x"}, {"run", "turn?x"}
        });
    }

    @Test
    void streamingIncompleteRetainsTerminalIdentityAndUsage() throws Exception {
        String terminal = textResponse("resp_incomplete", "message_partial", "partial", 7, 3)
            .replace("\"status\":\"completed\"", "\"status\":\"incomplete\"");
        server.enqueue(terminalEvents("incomplete", terminal, terminal));
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        ModelResponse response =
                streaming
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join();
        assertThat(response.status()).isEqualTo(ModelResponseStatus.INCOMPLETE);
        assertThat(response.providerResponseId()).contains("resp_incomplete");
        assertThat(response.usage().inputTokens()).isEqualTo(7);
        assertThat(response.usage().outputTokens()).isEqualTo(3);
    }

    @Test
    void streamingFailedRetainsKnownFailureAndProviderIdentity() throws Exception {
        var terminal = (ObjectNode) JSON.readTree(
                textResponse("resp_failed", "message_failed", "", 7, 3));
        terminal.put("status", "failed");
        terminal.putArray("output");
        terminal.putObject("error").put("code", "server_error").put("message", "provider failed");
        server.enqueue(terminalEvents("failed", JSON.writeValueAsString(terminal)));
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        assertThatThrownBy(() -> streaming
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                assertThat(cause.providerResponseId()).contains("resp_failed");
                assertThat(cause.errorCode()).isEqualTo("OPENAI_RESPONSE_FAILED");
                assertThat(cause.usage().inputTokens()).isEqualTo(7);
                assertThat(cause.usage().outputTokens()).isEqualTo(3);
                assertThat(cause.usage().costReported()).isFalse();
            });
    }

    @Test
    void conflictingTerminalSnapshotsFailClosedWithObservedIdentity() throws Exception {
        server.enqueue(
                terminalEvents("completed", textResponse("resp_conflict", "message_a", "first", 1, 1),
                        textResponse("resp_conflict", "message_a", "different", 1, 1)));
        OpenAiResponsesModel streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
        assertThatThrownBy(() -> streaming
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(ModelExecutionException.class)
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                assertThat(cause.providerResponseId()).contains("resp_conflict");
            });
    }

    @Test
    void emptyIncompleteResponseStillRetainsUsageWithoutGrantingExecution() throws Exception {
        var terminal = (ObjectNode) JSON.readTree(
                textResponse("resp_empty", "unused", "", 7, 3));
        terminal.put("status", "incomplete");
        terminal.putArray("output");
        server.enqueue(terminalEvents("incomplete", JSON.writeValueAsString(terminal)));
        ModelResponse response = OpenAiResponsesModel
            .builder(client, "gpt-native")
            .streaming(true)
            .build()
            .generate(simpleRequest(), context(), ignored -> {})
            .toCompletableFuture()
            .join();
        assertThat(response.status()).isEqualTo(ModelResponseStatus.INCOMPLETE);
        assertThat(response.usage().inputTokens()).isEqualTo(7);
        assertThat(response.message().toolCalls()).isEmpty();
    }

    @Test
    void createdResponseIdentitySurvivesMissingTerminalAndRejectsIdentitySwitch() throws Exception {
        var created = (ObjectNode) JSON.readTree(
                textResponse("resp_created", "unused", "", 0, 0));
        created.put("status", "in_progress");
        created.putArray("output");
        String first = "data: "
                + JSON.writeValueAsString(Map.of("type", "response.created", "sequence_number", 1, "response", created))
                + "\n\n";
        for (boolean conflictingTerminal : new boolean[] {false, true}) {
            String body = first;
            if (conflictingTerminal) {
                body += "data: "
                        + JSON.writeValueAsString(Map.of("type", "response.completed", "sequence_number", 2, "response",
                                JSON.readTree(textResponse("resp_other", "message_other", "done", 1, 1)))) + "\n\n";
            }
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body));
            var streaming = OpenAiResponsesModel.builder(client, "gpt-native").streaming(true).build();
            assertThatThrownBy(() -> streaming
                .generate(simpleRequest(), context(), ignored -> {})
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(ModelExecutionException.class)
                .satisfies(failure -> {
                    ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                    assertThat(cause.providerResponseId()).contains("resp_created");
                });
        }
    }

    private static MockResponse terminalEvents(String status, String... snapshots) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < snapshots.length; i++) {
            body
                .append("data: {\"type\":\"response.")
                .append(status)
                .append("\",\"sequence_number\":")
                .append(i + 1)
                .append(",\"response\":")
                .append(JSON.writeValueAsString(JSON.readTree(snapshots[i])))
                .append("}\n\n");
        }
        return new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream")
            .setBody(body.toString());
    }

    private static ModelRequest simpleRequest() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_1"), "hello")), List.of(), Map.of());
    }

    private static String deeplyNestedSchema(int arrayLevels) {
        String value = "{\"type\":\"string\"}";
        for (int level = 0; level < arrayLevels; level++) {
            value = "{\"type\":\"array\",\"items\":" + value + '}';
        }
        return "{\"type\":\"object\",\"properties\":{\"value\":" + value
                + "},\"required\":[\"value\"],\"additionalProperties\":false}";
    }

    private static String largeEnumSchema(int size) {
        List<String> values = new ArrayList<>();
        for (int index = 0; index < size; index++) {
            values.add("\"value_" + index + "\"");
        }
        return "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\",\"enum\":["
                + String.join(",", values) + "]}},\"required\":[\"value\"],\"additionalProperties\":false}";
    }

    private void assertDistinctLocalMessageIds(String[][] components) {
        List<MessageId> identities = new ArrayList<>();
        for (String[] component : components) {
            server.enqueue(jsonResponse(responseWithMissingFunctionItemAndResponseIds()));
            server.enqueue(jsonResponse(responseWithMissingFunctionItemAndResponseIds()));
            ModelCallContext occurrence = new ModelCallContext(RunId.of(component[0]), TurnId.of(component[1]),
                    Instant.now().plusSeconds(30), () -> false);
            ModelResponse first = model.generate(simpleRequest(), occurrence, ignored -> {})
                    .toCompletableFuture().join();
            ModelResponse repeat = model.generate(simpleRequest(), occurrence, ignored -> {})
                    .toCompletableFuture().join();
            assertThat(first.providerResponseId()).isEmpty();
            assertThat(repeat.providerResponseId()).isEmpty();
            assertThat(first.message().id()).isEqualTo(repeat.message().id());
            identities.add(first.message().id());
        }
        assertThat(identities).doesNotHaveDuplicates();
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run_1"), TurnId.of("turn_1"), Instant.now().plusSeconds(30), () -> false);
    }

    private static MockResponse jsonResponse(String body) {
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body);
    }

    private static MockResponse streamingResponse(String terminalResponse, boolean tool) throws Exception {
        String terminal = JSON.writeValueAsString(JSON.readTree(terminalResponse));
        StringBuilder body = new StringBuilder();
        if (tool) {
            body.append(
                    """
                    data: {"type":"response.output_item.added","output_index":0,"sequence_number":1,"item":{"id":"function_item_1","type":"function_call","status":"in_progress","arguments":"","call_id":"call_stream","name":"lookup"}}

                    """);
            body.append(
                    """
                    data: {"type":"response.function_call_arguments.delta","delta":"{\\\"id\\\":\\\"A-1\\\"}","item_id":"function_item_1","output_index":0,"sequence_number":2}

                    """);
            body.append(
                    """
                    data: {"type":"response.function_call_arguments.done","arguments":"{\\\"id\\\":\\\"A-1\\\"}","item_id":"function_item_1","name":"lookup","output_index":0,"sequence_number":3}

                    """);
        }
        body
            .append("data: {\"type\":\"response.completed\",\"sequence_number\":4,\"response\":")
            .append(terminal)
            .append("}\n\n")
            .append("data: [DONE]\n\n");
        return new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream")
            .setBody(body.toString());
    }

    private static MockResponse streamingEofResponse() {
        return new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream")
            .setBody(
                    """
                        data: {"type":"response.output_text.delta","content_index":0,"delta":"unused","item_id":"message_1","logprobs":[],"output_index":0,"sequence_number":1}

                        """);
    }

    private static MockResponse streamingResponseWithMissingTerminalFunctionItemId() throws Exception {
        String terminalJson = responseWithMissingFunctionItemAndResponseIds();
        String terminal = JSON.writeValueAsString(JSON.readTree(terminalJson));
        String body = """
                data: {"type":"response.output_item.added","output_index":0,"sequence_number":1,"item":{"id":"function_item_stream","type":"function_call","status":"in_progress","arguments":"","call_id":"call_stream","name":"lookup"}}

                data: {"type":"response.function_call_arguments.done","arguments":"{}","item_id":"function_item_stream","output_index":0,"sequence_number":2}

                """
                + "data: {\"type\":\"response.completed\",\"sequence_number\":3,\"response\":" + terminal
                + "}\n\ndata: [DONE]\n\n";
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static String responseWithMissingFunctionItemAndResponseIds() {
        return """
                {
                  "object":"response",
                  "created_at":1,
                  "status":"completed",
                  "model":"gpt-native",
                  "output":[{
                    "type":"function_call",
                    "status":"completed",
                    "arguments":"{}",
                    "call_id":"call_stream",
                    "name":"lookup"
                  }],
                  "parallel_tool_calls":false,
                  "tools":[]
                }
                """;
    }

    private static MockResponse streamingResponseWithMissingTerminalMessageId() throws Exception {
        String terminalJson =
                """
                {
                  "id":"resp_message_id",
                  "object":"response",
                  "created_at":1,
                  "status":"completed",
                  "model":"gpt-native",
                  "output":[{
                    "type":"message",
                    "status":"completed",
                    "role":"assistant",
                    "content":[{
                      "type":"output_text",
                      "text":"done",
                      "annotations":[],
                      "logprobs":[]
                    }]
                  }],
                  "parallel_tool_calls":false,
                  "tools":[]
                }
                """;
        String terminal = JSON.writeValueAsString(JSON.readTree(terminalJson));
        String body = "data: {\"type\":\"response.completed\",\"sequence_number\":1,\"response\":" + terminal
                + "}\n\ndata: [DONE]\n\n";
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static MockResponse streamingCustomToolResponseWithMissingTerminalItemId() throws Exception {
        String terminalJson =
                """
                {
                  "id":"resp_custom",
                  "object":"response",
                  "created_at":1,
                  "status":"completed",
                  "model":"gpt-native",
                  "output":[{
                    "type":"custom_tool_call",
                    "call_id":"call_custom",
                    "name":"apply_patch",
                    "input":"patch body"
                  }],
                  "parallel_tool_calls":false,
                  "tools":[]
                }
                """;
        String terminal = JSON.writeValueAsString(JSON.readTree(terminalJson));
        String body = """
                data: {"type":"response.output_item.added","output_index":0,"sequence_number":1,"item":{"id":"ctc_custom","type":"custom_tool_call","call_id":"call_custom","name":"apply_patch","input":""}}

                data: {"type":"response.custom_tool_call_input.delta","delta":"patch body","item_id":"ctc_custom","output_index":0,"sequence_number":2}

                data: {"type":"response.custom_tool_call_input.done","input":"patch body","item_id":"ctc_custom","output_index":0,"sequence_number":3}

                """
                + "data: {\"type\":\"response.completed\",\"sequence_number\":4,\"response\":" + terminal
                + "}\n\ndata: [DONE]\n\n";
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static MockResponse streamingResponseWithDeferredToolName(String terminalResponse) throws Exception {
        String terminal = JSON.writeValueAsString(JSON.readTree(terminalResponse));
        String body = """
                data: {"type":"response.output_item.added","output_index":0,"sequence_number":1,"item":{"id":"function_item_1","type":"function_call","status":"in_progress","arguments":"","call_id":"call_stream"}}

                data: {"type":"response.function_call_arguments.delta","delta":"{\\"id\\":\\"A-1\\"}","item_id":"function_item_1","output_index":0,"sequence_number":2}

                data: {"type":"response.function_call_arguments.done","arguments":"{\\"id\\":\\"A-1\\"}","item_id":"function_item_1","name":"lookup","output_index":0,"sequence_number":3}

                """
                + "data: {\"type\":\"response.completed\",\"sequence_number\":4,\"response\":" + terminal
                + "}\n\ndata: [DONE]\n\n";
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static String functionResponse(String responseId, String callId, String name, String arguments) {
        return """
                {
                  "id":"%s",
                  "object":"response",
                  "created_at":1,
                  "status":"completed",
                  "model":"gpt-native",
                  "output":[{
                    "id":"function_item_1",
                    "type":"function_call",
                    "status":"completed",
                    "arguments":%s,
                    "call_id":"%s",
                    "name":"%s"
                  }],
                  "parallel_tool_calls":false,
                  "tools":[],
                  "usage":{
                    "input_tokens":0,
                    "input_tokens_details":{"cached_tokens":0},
                    "output_tokens":0,
                    "output_tokens_details":{"reasoning_tokens":0},
                    "total_tokens":0
                  }
                }
                """
            .formatted(responseId, quote(arguments), callId, name);
    }

    private static String reasoningFunctionResponse(String responseId, String reasoningId, String encryptedContent,
            String callId, String name, String arguments) {
        return """
                {
                  "id":"%s",
                  "object":"response",
                  "created_at":1,
                  "status":"completed",
                  "model":"gpt-native",
                  "output":[
                    {
                      "id":"%s",
                      "type":"reasoning",
                      "summary":[],
                      "encrypted_content":"%s",
                      "status":"completed"
                    },
                    {
                      "id":"function_item_1",
                      "type":"function_call",
                      "status":"completed",
                      "arguments":%s,
                      "call_id":"%s",
                      "name":"%s"
                    }
                  ],
                  "parallel_tool_calls":false,
                  "tools":[],
                  "usage":{
                    "input_tokens":0,
                    "input_tokens_details":{"cached_tokens":0},
                    "output_tokens":0,
                    "output_tokens_details":{"reasoning_tokens":0},
                    "total_tokens":0
                  }
                }
                """
            .formatted(responseId, reasoningId, encryptedContent, quote(arguments), callId, name);
    }

    private static String textResponse(String responseId, String messageId, String text, long inputTokens,
            long outputTokens) {
        return String.format(java.util.Locale.ROOT, """
                {
                  "id":"%s",
                  "object":"response",
                  "created_at":1,
                  "status":"completed",
                  "model":"gpt-native",
                  "output":[{
                    "id":"%s",
                    "type":"message",
                    "status":"completed",
                    "role":"assistant",
                    "content":[{
                      "type":"output_text",
                      "text":%s,
                      "annotations":[],
                      "logprobs":[]
                    }]
                  }],
                  "parallel_tool_calls":false,
                  "tools":[],
                  "usage":{
                    "input_tokens":%d,
                    "input_tokens_details":{"cached_tokens":0},
                    "output_tokens":%d,
                    "output_tokens_details":{"reasoning_tokens":0},
                    "total_tokens":%d
                  }
                }
                """, responseId, messageId, quote(text), inputTokens, outputTokens, inputTokens + outputTokens);
    }

    private static String quote(String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception impossible) {
            throw new AssertionError(impossible);
        }
    }
}
