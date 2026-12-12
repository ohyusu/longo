package io.github.ohyusu.longo.producthost.provider;

import org.assertj.core.api.Assertions;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class ProductModelFactoryTest {
    @TempDir
    Path workspace;

    @Test
    void officialDeepSeekModelsUseTheSharedOccurrenceTimePricingCatalog() {
        ProductHostConfiguration flash = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER",
                        "deepseek", "LONGO_MODEL", "deepseek-flash", "DEEPSEEK_API_KEY", "recorded-key"),
                workspace);
        ProductHostConfiguration legacyFlash = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_"
                        + "PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY",
                        "recorded-key"), workspace);
        ProductHostConfiguration pro = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER",
                        "deepseek", "LONGO_MODEL", "deepseek-v4-pro", "DEEPSEEK_API_KEY", "recorded-key"),
                workspace);

        assertThat(ProductModelFactory.builtInPricingProfile(flash))
            .get()
            .satisfies(profile -> {
                assertThat(profile.currency()).isEqualTo("USD");
                assertThat(profile.inputPerMillion()).isEqualByComparingTo("0.30");
                assertThat(profile.cacheReadPerMillion()).isEqualByComparingTo("0.006");
                assertThat(profile.outputPerMillion()).isEqualByComparingTo("1.20");
                assertThat(profile.rateMode()).isEqualTo("SCHEDULED_MAXIMUM");
            });
        assertThat(ProductModelFactory.builtInPricingProfile(legacyFlash))
            .isEqualTo(ProductModelFactory.builtInPricingProfile(flash));
        assertThat(ProductModelFactory.builtInPricingProfile(pro))
            .get()
            .satisfies(profile -> {
                assertThat(profile.inputPerMillion()).isEqualByComparingTo("1.32");
                assertThat(profile.cacheReadPerMillion()).isEqualByComparingTo("0.044");
                assertThat(profile.outputPerMillion()).isEqualByComparingTo("3.96");
                assertThat(profile.rateMode()).isEqualTo("SCHEDULED_MAXIMUM");
            });
        assertThat(ProductModelFactory.builtInCapabilityProfile(flash).contextWindowTokens()).isEqualTo(1_000_000L);
        assertThat(ProductModelFactory.builtInCapabilityProfile(legacyFlash))
            .isEqualTo(ProductModelFactory.builtInCapabilityProfile(flash));
        assertThat(ProductModelFactory.builtInCapabilityProfile(pro).contextWindowTokens()).isEqualTo(1_000_000L);
    }

    @Test
    void officialDeepSeekPricingUsesOccurrenceTimeWithExactUtcBoundaries() {
        ProductHostConfiguration flash = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER",
                        "deepseek", "LONGO_MODEL", "deepseek-flash", "DEEPSEEK_API_KEY", "recorded-key"),
                workspace);
        ProductModelPricingProfile pricing = ProductModelFactory.builtInPricingProfile(flash).orElseThrow();
        ProductProviderUsage oneMillionUncached =
                new ProductProviderUsage(1_000_000, 0, 0, 0, 0, true, true, true, true, true);

        assertThat(pricing.quote(oneMillionUncached, Instant.parse("2026-09-07T00:59:59Z"))).satisfies(quote -> {
            assertThat(quote.decimalAmount()).isEqualTo("0.15");
            assertThat(quote.rateBand()).isEqualTo("off_peak");
            assertThat(quote.ratedAt()).isEqualTo("2026-09-07T00:59:59Z");
        });
        assertThat(pricing.quote(oneMillionUncached, Instant.parse("2026-09-07T01:00:00Z")))
            .extracting(ProductCostQuote::decimalAmount, ProductCostQuote::rateBand)
            .containsExactly("0.3", "peak");
        assertThat(pricing.quote(oneMillionUncached, Instant.parse("2026-09-07T04:00:00Z")))
            .extracting(ProductCostQuote::decimalAmount, ProductCostQuote::rateBand)
            .containsExactly("0.15", "off_peak");
        assertThat(pricing.quote(oneMillionUncached, Instant.parse("2026-09-07T06:00:00Z")))
            .extracting(ProductCostQuote::decimalAmount, ProductCostQuote::rateBand)
            .containsExactly("0.3", "peak");
        assertThat(pricing.quote(oneMillionUncached, Instant.parse("2026-09-07T10:00:00Z")))
            .extracting(ProductCostQuote::decimalAmount, ProductCostQuote::rateBand)
            .containsExactly("0.15", "off_peak");
        assertThat(pricing.quote(oneMillionUncached, Instant.parse("2026-09-12T02:00:00Z")))
            .extracting(ProductCostQuote::decimalAmount, ProductCostQuote::rateBand)
            .containsExactly("0.15", "off_peak");
    }

    @Test
    void customDeepSeekEndpointNeverInheritsOfficialCapabilitiesOrPricing() {
        ProductHostConfiguration custom = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER",
                        "deepseek", "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "recorded-key",
                        "LONGO_BASE_URL", "https://gateway.example/v1"), workspace);

        assertThat(ProductModelFactory.builtInPricingProfile(custom)).isEmpty();
        assertThat(ProductModelFactory.builtInCapabilityProfile(custom).contextWindowTokens()).isZero();
        assertThat(ProductModelFactory.builtInCapabilityProfile(custom).contextWindowMode())
            .isEqualTo(ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN);
        assertThat(ProductModelFactory.builtInCapabilityProfile(custom).promptCacheMode())
            .isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN);
    }

    @Test
    void explicitOfficialDeepSeekEndpointRetainsOfficialCapabilitiesAndPricing() {
        ProductHostConfiguration official = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER",
                        "deepseek", "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "recorded-key",
                        "LONGO_BASE_URL", "https://api.deepseek.com/v1"), workspace);

        assertThat(ProductModelFactory.builtInPricingProfile(official)).isPresent();
        assertThat(ProductModelFactory.builtInCapabilityProfile(official).contextWindowTokens()).isEqualTo(1_000_000L);
        assertThat(ProductModelFactory.builtInCapabilityProfile(official).contextWindowMode())
            .isEqualTo(ProductModelCapabilityProfile.ContextWindowMode.SHARED);
        assertThat(ProductModelFactory.builtInCapabilityProfile(official).promptCacheMode())
            .isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.AUTOMATIC_PREFIX);
    }

    @Test
    void unknownDeepSeekModelNeverInheritsAnotherModelsCapabilities() {
        ProductHostConfiguration unknown = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER",
                        "deepseek", "LONGO_MODEL", "deepseek-compatible-custom", "DEEPSEEK_API_KEY",
                        "recorded-key"), workspace);

        assertThat(ProductModelFactory.builtInPricingProfile(unknown)).isEmpty();
        assertThat(ProductModelFactory.builtInCapabilityProfile(unknown).hasKnownContextWindow()).isFalse();
        assertThat(ProductModelFactory.builtInCapabilityProfile(unknown).promptCacheMode())
            .isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN);
    }

    @Test
    void deepSeekPreservesThinkingPrivatelyAcrossTheIndexedToolLoop() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_deepseek_tool","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"inspect "},"finish_reason":null}]}

                            data: {"id":"chatcmpl_deepseek_tool","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"reasoning_content":"carefully"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_deepseek_tool","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_read","type":"function","function":{"name":"read_file","arguments":"{\\\"path\\\":\\\"pom.xml\\\"}"}}]},"finish_reason":null}]}

                            data: {"id":"chatcmpl_deepseek_tool","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                            data: {"id":"chatcmpl_deepseek_tool","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-pro","choices":[],"usage":{"prompt_tokens":17,"completion_tokens":9,"total_tokens":26,"prompt_cache_hit_tokens":11,"prompt_cache_miss_tokens":6,"completion_tokens_details":{"reasoning_tokens":7}}}

                            data: [DONE]

                            """));
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_deepseek_final","object":"chat.completion.chunk","created":1786320001,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"verify"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_deepseek_final","object":"chat.completion.chunk","created":1786320001,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"content":"done"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_deepseek_final","object":"chat.completion.chunk","created":1786320001,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                            data: {"id":"chatcmpl_deepseek_final","object":"chat.completion.chunk","created":1786320001,"model":"deepseek-v4-pro","choices":[],"usage":{"prompt_tokens":30,"completion_tokens":4,"total_tokens":34}}

                            data: [DONE]

                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "non-secret-recorded-deepseek-key", "LONGO_BASE_URL",
                            server.url("/v1").toString(), "LONGO_WORKSPACE", workspace.toString(),
                            "LONGO_SESSION_DIRECTORY", workspace.resolve("sessions").toString()), workspace);

            ModelResponse toolResponse;
            ModelResponse finalResponse;
            ProductProviderUsage toolUsage;
            List<ModelStreamEvent> events = new ArrayList<>();
            AgentMessage user = AgentMessage.user(MessageId.of("deepseek-user"), "Read pom.xml, then answer.");
            ModelTool readFile = new ModelTool("read_file", "Read one file",
                    """
                            {"type":"object","properties":{"path":{"type":"string"}},"required":["path"],"additionalProperties":false}
                            """);
            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                assertThat(handle.model().id()).isEqualTo("deepseek:deepseek-v4-pro:thinking-auto");
                assertThat(handle.capabilityProfile().contextWindowTokens()).isZero();
                assertThat(handle.capabilityProfile().contextWindowMode())
                    .isEqualTo(ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN);
                assertThat(handle.capabilityProfile().promptCacheMode())
                    .isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN);
                toolResponse = handle
                    .model()
                    .generate(new ModelRequest(List.of(user), List.of(readFile), Map.of("maxTokens", 64)),
                            new ModelCallContext(RunId.of("deepseek-run"), TurnId.of("deepseek-turn"), Instant
                                .now()
                                .plusSeconds(30), () -> false), events::add)
                    .toCompletableFuture()
                    .join();
                toolUsage = handle.usageNormalizer().normalize(toolResponse);
                AgentMessage toolResult = AgentMessage.toolStructured(MessageId.of("deepseek-tool-result"),
                        ToolCallId.of("call_read"), "file read", "{\"content\":\"project\"}",
                        ToolResultFact.from("read_file", ToolResult.success("file read")), Map.of());
                finalResponse = handle
                    .model()
                    .generate(new ModelRequest(List.of(user, toolResponse.message(), toolResult), List.of(),
                                    Map.of("maxTokens", 64)),
                            new ModelCallContext(RunId.of("deepseek-run"), TurnId.of("deepseek-turn-2"), Instant
                                .now()
                                .plusSeconds(30), () -> false), events::add)
                    .toCompletableFuture()
                    .join();
            }

            assertThat(toolResponse.message().requireTextOnly()).isEmpty();
            assertThat(toolResponse.message().toolCalls())
                .containsExactly(
                        new ToolCall(ToolCallId.of("call_read"), "read_file", "{\"path\":\"pom.xml\"}",
                                Map.of("deepseek.index", "0")));
            assertThat(toolResponse.message().providerContinuation()).hasValueSatisfying(continuation -> {
                assertThat(continuation.providerId()).isEqualTo("deepseek");
                assertThat(continuation.modelId()).contains("deepseek-v4-pro");
                assertThat(continuation.protocol()).isEqualTo("deepseek.reasoning-content/1");
                assertThat(continuation.payload()).isEqualTo("inspect carefully");
                assertThat(continuation.toString()).doesNotContain("inspect carefully");
            });
            assertThat(toolResponse.usage().inputTokens()).isEqualTo(17);
            assertThat(toolResponse.usage().outputTokens()).isEqualTo(9);
            assertThat(toolResponse.metadata())
                .containsEntry("deepseek.cache_hit_tokens", "11")
                .containsEntry("deepseek.cache_miss_tokens", "6")
                .containsEntry("deepseek.reasoning_tokens", "7");
            assertThat(toolUsage).satisfies(usage -> {
                assertThat(usage.inputTokens()).isEqualTo(17);
                assertThat(usage.cacheReadInputTokens()).isEqualTo(11);
                assertThat(usage.cacheReadInputTokensReported()).isTrue();
                assertThat(usage.cacheWriteInputTokensReported()).isFalse();
                assertThat(usage.reasoningOutputTokens()).isEqualTo(7);
            });
            assertThat(finalResponse.message().requireTextOnly()).isEqualTo("done");
            assertThat(finalResponse.message().providerContinuation()).hasValueSatisfying(continuation -> {
                assertThat(continuation.providerId()).isEqualTo("deepseek");
                assertThat(continuation.modelId()).contains("deepseek-v4-pro");
                assertThat(continuation.protocol()).isEqualTo("deepseek.reasoning-content/1");
                assertThat(continuation.payload()).isEqualTo("verify");
                assertThat(continuation.toString()).doesNotContain("verify");
            });
            assertThat(streamFields(events)).doesNotContain("inspect carefully", "verify");
            assertThat(events.toString()).doesNotContain("inspect carefully", "verify");

            RecordedRequest first = server.takeRequest();
            RecordedRequest second = server.takeRequest();
            String firstBody = first.getBody().readUtf8();
            String secondBody = second.getBody().readUtf8();
            assertThat(first.getPath()).isEqualTo("/v1/chat/completions");
            assertThat(first.getHeader("Accept")).isEqualTo("text/event-stream");
            assertThat(first.getHeader("Content-Type")).isEqualTo("application/json; charset=utf-8");
            assertThat(first.getHeader("Authorization")).isEqualTo("Bearer non-secret-recorded-deepseek-key");
            assertThat(firstBody)
                .contains("\"model\":\"deepseek-v4-pro\"")
                .contains("\"stream\":true")
                .contains("\"stream_options\":{\"include_usage\":true}")
                .contains("\"thinking\":{\"type\":\"enabled\"}")
                .doesNotContain("\"reasoning_effort\"")
                .contains("\"name\":\"read_file\"")
                .doesNotContain("\"parallel_tool_calls\"")
                .doesNotContain("\"tool_choice\"")
                .doesNotContain("non-secret-recorded-deepseek-key")
                .doesNotContain("inspect carefully");
            assertThat(second.getPath()).isEqualTo("/v1/chat/completions");
            assertThat(secondBody)
                .contains("\"reasoning_content\":\"inspect carefully\"")
                .contains("\"tool_call_id\":\"call_read\"")
                .doesNotContain("\"tools\"")
                .doesNotContain("\"parallel_tool_calls\"")
                .doesNotContain("\"tool_choice\"")
                .doesNotContain("non-secret-recorded-deepseek-key");
        }
    }

    @Test
    void deepSeekReplaysAnExplicitlyOmittedThinkingContinuation() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_missing_reasoning","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"reasoning_content":"","tool_calls":[{"index":0,"id":"call_missing","type":"function","function":{"name":"read_file","arguments":"{}"}}]},"finish_reason":null}]}

                            data: {"id":"chatcmpl_missing_reasoning","object":"chat.completion.chunk","created":1786320000,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                            data: [DONE]

                            """));
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_after_omission","object":"chat.completion.chunk","created":1786320001,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"content":"done"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_after_omission","object":"chat.completion.chunk","created":1786320001,"model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                            data: [DONE]

                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of(
                                                "user-unsupported-tool-choice"), "Reply.")), List.of(),
                                Map.of("toolChoice", "none")), new ModelCallContext(RunId.of(
                                "run-unsupported-tool-choice"), TurnId.of("turn-unsupported-tool-choice"), Instant
                            .now()
                            .plusSeconds(30), () -> false), ignored -> {})
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        ModelExecutionException modelFailure = (ModelExecutionException) failure.getCause();
                        assertThat(modelFailure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(modelFailure.errorCode()).isEqualTo("DEEPSEEK_INVALID_REQUEST");
                    });
                AgentMessage user = AgentMessage.user(MessageId.of("user-omitted-reasoning"), "Read a file.");
                ModelResponse toolResponse = handle
                    .model()
                    .generate(new ModelRequest(List.of(user),
                            List.of(new ModelTool("read_file", "Read one file", "{\"type\":\"object\"}")), Map.of()), new ModelCallContext(RunId.of(
                            "run-omitted-reasoning"), TurnId.of("turn-omitted-reasoning"), Instant
                        .now()
                        .plusSeconds(30), () -> false), ignored -> {})
                    .toCompletableFuture()
                    .join();
                assertThat(toolResponse.message().providerContinuation()).hasValueSatisfying(continuation -> {
                    assertThat(continuation.protocol()).isEqualTo("deepseek.reasoning-content-omitted/1");
                    assertThat(continuation.payload()).isEqualTo("provider-omitted");
                });
                assertThat(toolResponse.metadata()).containsEntry("deepseek.reasoning.omitted", "true");

                AgentMessage toolResult = AgentMessage.toolStructured(MessageId.of("omitted-tool-result"),
                        ToolCallId.of("call_missing"), "file read", "{\"content\":\"project\"}",
                        ToolResultFact.from("read_file", ToolResult.success("file read")), Map.of());
                ModelResponse finalResponse = handle
                    .model()
                    .generate(new ModelRequest(List.of(user, toolResponse.message(), toolResult), List.of(), Map.of()), new ModelCallContext(RunId.of(
                            "run-omitted-reasoning"), TurnId.of("turn-after-omitted-reasoning"), Instant
                        .now()
                        .plusSeconds(30), () -> false), ignored -> {})
                    .toCompletableFuture()
                    .join();
                assertThat(finalResponse.message().requireTextOnly()).isEqualTo("done");
            }
            assertThat(server.getRequestCount()).isEqualTo(2);
            server.takeRequest();
            assertThat(server.takeRequest().getBody().readUtf8())
                .contains("\"reasoning_content\":\"\"")
                .contains("\"tool_call_id\":\"call_missing\"");
        }
    }

    @Test
    void deepSeekClassifiesRateLimitAsRetryableAfterDispatch() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(429)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                            {"error":{"message":"busy","type":"rate_limit_error","code":"rate_limit"}}
                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user-rate-limit"), "Reply.")),
                                List.of(), Map.of()), new ModelCallContext(RunId.of("run-rate-limit"), TurnId.of(
                                "turn-rate-limit"), Instant.now().plusSeconds(30), () -> false), ignored -> {})
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        ModelExecutionException modelFailure = (ModelExecutionException) failure.getCause();
                        assertThat(modelFailure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(modelFailure.errorCode()).isEqualTo("DEEPSEEK_HTTP_429");
                    });
            }
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void deepSeekFailsBeforeDispatchForInvalidProtocolInputs() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);
            AgentMessage incomplete = AgentMessage.assistant(MessageId.of("assistant-missing-continuation"), "",
                    List.of(new ToolCall(ToolCallId.of("call-missing"), "read_file", "{}")));

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user-invalid-tool-name"),
                                        "Reply.")),
                                List.of(
                                        new ModelTool("invalid.tool", "Invalid DeepSeek tool name",
                                                "{\"type\":\"object\"}")), Map.of()), new ModelCallContext(RunId.of(
                                "run-invalid-tool-name"), TurnId.of("turn-invalid-tool-name"), Instant
                            .now()
                            .plusSeconds(30), () -> false), ignored -> {})
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        ModelExecutionException modelFailure = (ModelExecutionException) failure.getCause();
                        assertThat(modelFailure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(modelFailure.errorCode()).isEqualTo("DEEPSEEK_INVALID_REQUEST");
                    });
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(incomplete), List.of(), Map.of()), new ModelCallContext(RunId.of(
                                "run-missing"), TurnId.of("turn-missing"), Instant.now().plusSeconds(30), () -> false), ignored -> {})
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        ModelExecutionException modelFailure = (ModelExecutionException) failure.getCause();
                        assertThat(modelFailure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(modelFailure.errorCode()).isEqualTo("DEEPSEEK_INVALID_REQUEST");
                    });
            }
            assertThat(server.getRequestCount()).isZero();
        }
    }

    @Test
    void deepSeekDecodesFragmentedUtf8AndCrlfSseExactly() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            String wire =
                    "data: {\"id\":\"chatcmpl_utf8\",\"model\":\"deepseek-v4-pro\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"私密思考🙂\"},\"finish_reason\":null}]}\r\n\r\n"
                    + "data: {\"id\":\"chatcmpl_utf8\",\"model\":\"deepseek-v4-pro\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你好，世界🙂\"},\"finish_reason\":null}]}\r\n\r\n"
                    + "data: {\"id\":\"chatcmpl_utf8\",\"model\":\"deepseek-v4-pro\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\r\n\r\n"
                    + "data: [DONE]\r\n\r\n";
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setChunkedBody(wire, 1));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            List<ModelStreamEvent> events = new ArrayList<>();
            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                ModelResponse response = handle
                    .model()
                    .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("utf8-user"), "Reply in UTF-8.")),
                                    List.of(), Map.of()),
                            new ModelCallContext(RunId.of("utf8-run"), TurnId.of("utf8-turn"), Instant
                                .now()
                                .plusSeconds(30), () -> false), events::add)
                    .toCompletableFuture()
                    .join();
                assertThat(response.message().requireTextOnly()).isEqualTo("你好，世界🙂");
                assertThat(response.metadata()).containsEntry("deepseek.reasoning.characters",
                        Integer.toString("私密思考🙂".length()));
                String visible = events.stream()
                        .filter(ModelStreamEvent.OutputTextDelta.class::isInstance)
                        .map(ModelStreamEvent.OutputTextDelta.class::cast)
                        .map(ModelStreamEvent.OutputTextDelta::text)
                        .collect(java.util.stream.Collectors.joining());
                assertThat(visible).isEqualTo("你好，世界🙂");
                assertThat(streamFields(events)).doesNotContain("私密思考🙂");
                assertThat(events.toString()).doesNotContain("你好，世界🙂", "私密思考🙂");
            }
        }
    }

    private static String streamFields(List<ModelStreamEvent> events) {
        StringBuilder fields = new StringBuilder();
        for (ModelStreamEvent event : events) {
            if (event instanceof ModelStreamEvent.OutputTextDelta text) {
                fields.append(text.text());
            } else if (event instanceof ModelStreamEvent.ToolCallDelta call) {
                fields.append(call.callId()).append(call.toolName()).append(call.argumentsDelta());
            } else if (event instanceof ModelStreamEvent.ProviderEvent provider) {
                fields.append(provider.code()).append(provider.attributes());
            }
        }
        return fields.toString();
    }

    @Test
    void deepSeekRejectsMalformedUtf8BeforeAdmittingOutput() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            Buffer wire = utf8VisibleContentFrame(new byte[] {(byte) 0xc3, 0x28});
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(wire));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);
            List<ModelStreamEvent> events = new ArrayList<>();

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("bad-utf8-user"), "Reply.")),
                                        List.of(), Map.of()),
                                new ModelCallContext(RunId.of("bad-utf8-run"), TurnId.of("bad-utf8-turn"), Instant
                                    .now()
                                    .plusSeconds(30), () -> false), events::add)
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).errorCode())
                        .isEqualTo("DEEPSEEK_INVALID_STREAM_RESPONSE"));
            }
            assertThat(events).isEmpty();
        }
    }

    @Test
    void deepSeekAdmitsALiteralReplacementCharacterInTheSameJsonFrame() throws Exception {
        String content = "\uFFFD(";
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(utf8VisibleContentFrame(content.getBytes(StandardCharsets.UTF_8))));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                    "LONGO_PROVIDER", "deepseek",
                    "LONGO_MODEL", "deepseek-v4-pro",
                    "DEEPSEEK_API_KEY", "recorded-key",
                    "LONGO_BASE_URL", server.url("/v1").toString()), workspace);

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                ModelResponse response = handle.model()
                    .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("literal-replacement-user"),
                                    "Reply.")), List.of(), Map.of()),
                            new ModelCallContext(RunId.of("literal-replacement-run"),
                                    TurnId.of("literal-replacement-turn"), Instant.now().plusSeconds(30),
                                    () -> false), ignored -> {})
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
                assertThat(response.status()).isEqualTo(ModelResponseStatus.COMPLETE);
                assertThat(response.message().requireTextOnly()).isEqualTo(content);
            }
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    private static Buffer utf8VisibleContentFrame(byte[] content) {
        return new Buffer()
            .writeUtf8("data: {\"id\":\"chatcmpl_bad_utf8\",\"model\":\"deepseek-v4-pro\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"")
            .write(content)
            .writeUtf8("\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n");
    }

    @Test
    void deepSeekRejectsAStreamWithoutTheDoneSentinel() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_truncated","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"content":"not admitted"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_truncated","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("truncated-user"), "Reply.")),
                                List.of(), Map.of()), new ModelCallContext(RunId.of("truncated-run"), TurnId.of(
                                "truncated-turn"), Instant.now().plusSeconds(30), () -> false), ignored -> {})
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).errorCode())
                        .isEqualTo("DEEPSEEK_INVALID_STREAM_RESPONSE"));
            }
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void deepSeekRejectsDuplicateJsonFieldsBeforeAdmittingOutput() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_duplicate","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"content":"first","content":"second"},"finish_reason":"stop"}]}

                            data: [DONE]

                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);
            List<ModelStreamEvent> events = new ArrayList<>();

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("duplicate-user"), "Reply.")),
                                        List.of(), Map.of()),
                                new ModelCallContext(RunId.of("duplicate-run"), TurnId.of("duplicate-turn"), Instant
                                    .now()
                                    .plusSeconds(30), () -> false), events::add)
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).errorCode())
                        .isEqualTo("DEEPSEEK_INVALID_STREAM_RESPONSE"));
            }
            assertThat(events).isEmpty();
        }
    }

    @Test
    void deepSeekClassifiesReasoningOnlyOutputExhaustionAsKnownFailure() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_reasoning_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"reasoning_content":"still thinking"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_reasoning_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"length"}],"usage":{"prompt_tokens":20,"completion_tokens":256,"total_tokens":276,"completion_tokens_details":{"reasoning_tokens":256}}}

                            data: [DONE]

                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("reasoning-length-user"),
                                        "Reply.")), List.of(), Map.of("maxTokens", 256)), new ModelCallContext(RunId.of(
                                "reasoning-length-run"), TurnId.of("reasoning-length-turn"), Instant
                            .now()
                            .plusSeconds(30), () -> false), ignored -> {})
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        ModelExecutionException modelFailure = (ModelExecutionException) failure.getCause();
                        assertThat(modelFailure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(modelFailure.errorCode()).isEqualTo("DEEPSEEK_OUTPUT_LIMIT_EXHAUSTED");
                        assertThat(modelFailure.providerResponseId()).contains("chatcmpl_reasoning_length");
                        assertThat(modelFailure.getMessage())
                            .contains("finishReason=length")
                            .contains("reasoningCharacters=14")
                            .contains("visibleCharacters=0");
                    });
            }
        }
    }

    @Test
    void deepSeekPreservesVisibleIncompleteResponseEvidence() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_visible_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"reasoning_content":"brief"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_visible_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"content":"partial answer"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_visible_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"length"}],"usage":{"prompt_tokens":12,"completion_tokens":16,"total_tokens":28}}

                            data: [DONE]

                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            ModelResponse response;
            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                response = handle
                    .model()
                    .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("visible-length-user"), "Reply.")),
                            List.of(), Map.of("maxTokens", 16)), new ModelCallContext(RunId.of("visible-length-run"), TurnId.of(
                            "visible-length-turn"), Instant.now().plusSeconds(30), () -> false), ignored -> {})
                    .toCompletableFuture()
                    .join();
            }

            assertThat(response.status()).isEqualTo(ModelResponseStatus.INCOMPLETE);
            assertThat(response.finishReason()).isEqualTo("length");
            assertThat(response.message().requireTextOnly()).isEqualTo("partial answer");
            assertThat(response.usage().outputTokens()).isEqualTo(16);
            assertThat(response.metadata()).containsEntry("deepseek.reasoning.characters", "5");
        }
    }

    @Test
    void deepSeekKeepsTruncatedToolArgumentsNonExecutableAndReplayable() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_tool_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"reasoning_content":"inspect"},"finish_reason":null}]}

                            data: {"id":"chatcmpl_tool_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_partial","type":"function","function":{"name":"read_file","arguments":"{\\\"path\\\":\\\"pom"}}]},"finish_reason":null}]}

                            data: {"id":"chatcmpl_tool_length","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{},"finish_reason":"length"}],"usage":{"prompt_tokens":18,"completion_tokens":32,"total_tokens":50}}

                            data: [DONE]

                            """));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            ModelResponse response;
            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                response = handle
                    .model()
                    .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("tool-length-user"),
                                    "Read pom.xml.")),
                            List.of(new ModelTool("read_file", "Read one file", "{\"type\":\"object\"}")),
                            Map.of("maxTokens", 32)), new ModelCallContext(RunId.of("tool-length-run"), TurnId.of(
                            "tool-length-turn"), Instant.now().plusSeconds(30), () -> false), ignored -> {})
                    .toCompletableFuture()
                    .join();
            }

            assertThat(response.status()).isEqualTo(ModelResponseStatus.INCOMPLETE);
            assertThat(response.message().toolCalls())
                .singleElement()
                .satisfies(call -> {
                    assertThat(call.id().value()).isEqualTo("call_partial");
                    assertThat(call.toolName()).isEqualTo("read_file");
                    assertThat(call.input().raw()).isEqualTo("{\"path\":\"pom");
                });
            assertThat(response.message().providerContinuation()).isPresent();
        }
    }

    @Test
    void deepSeekDeadlineCancelsAStalledResponseBody() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                            data: {"id":"chatcmpl_delayed","model":"deepseek-v4-pro","choices":[{"index":0,"delta":{"content":"too late"},"finish_reason":"stop"}]}

                            data: [DONE]

                            """)
                .setBodyDelay(5, TimeUnit.SECONDS));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                            "DEEPSEEK_API_KEY", "recorded-key", "LONGO_BASE_URL",
                            server.url("/v1").toString()), workspace);

            long started = System.nanoTime();
            try (ProductModelHandle handle = ProductModelFactory.create(configuration)) {
                Assertions
                    .assertThatThrownBy(() -> handle
                        .model()
                        .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("delayed-user"), "Reply.")),
                                List.of(), Map.of()), new ModelCallContext(RunId.of("delayed-run"), TurnId.of(
                                "delayed-turn"), Instant.now().plusMillis(250), () -> false), ignored -> {})
                        .toCompletableFuture()
                        .join())
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                        .isEqualTo(ModelFailureKind.UNKNOWN));
            }
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }
}
