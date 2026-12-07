package io.github.ohyusu.longo.product.provider.openai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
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
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import io.github.ohyusu.longo.producthost.provider.ProductProviderRetryPolicy;
import io.github.ohyusu.longo.producthost.provider.ProductProviderRetryingModel;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetry;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelCatalog;
import org.junit.jupiter.api.Test;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiProductProviderFactoryTest {
    @Test
    void suppliesJacksonAnnotationsRequiredByTheProductHost() throws ClassNotFoundException {
        assertThat(Class.forName("com.fasterxml.jackson.annotation.JsonSerializeAs")).isNotNull();
    }

    @Test
    void servicePackSuppliesOnlyNativeOpenAiResponses() {
        assertThat(ServiceLoader.load(ProductProviderFactory.class))
            .extracting(ProductProviderFactory::providerId)
            .containsExactly("openai");
    }

    @Test
    void declaresEndpointCapabilitiesWithoutConstructingAProviderClient() throws Exception {
        Path workspace = Files.createTempDirectory("compileflow-openai-capability-");
        try {
            ProductHostConfiguration nativeOpenAi = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY",
                            "secret", "LONGO_WORKSPACE", workspace.toString()), workspace);
            ProductHostConfiguration compatible = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_"
                            + "PROVIDER", "openai-compatible", "LONGO_MODEL", "gpt-product",
                            "OPENAI_COMPATIBLE_API_KEY", "secret", "LONGO_BASE_URL",
                            "https://gateway.example/v1", "LONGO_WORKSPACE", workspace.toString()),
                    workspace);

            assertThat(ProductModelFactory.declaredCapabilityProfile(nativeOpenAi).supportsLarkGrammarTools()).isTrue();
            assertThat(ProductModelFactory.declaredCapabilityProfile(compatible).toolInputModes())
                .containsExactly(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA);
            assertThat(ProductModelFactory.declaredCapabilityProfile(compatible).promptCacheMode())
                .isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN);
            assertThat(ProductModelFactory.declaredCapabilityProfile(compatible).contextWindowTokens()).isZero();
            assertThat(ProductModelFactory.declaredCapabilityProfile(compatible).contextWindowMode())
                .isEqualTo(ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN);

            ProductModelCatalog catalog = ProductModelCatalog.from(nativeOpenAi);
            assertThat(catalog.protocolOptions())
                .filteredOn(option -> option.model().equals("gpt-5.6-sol"))
                .isNotEmpty()
                .allSatisfy(option -> {
                    assertThat(option.capabilities().contextWindowTokens()).isEqualTo(272_000L);
                    assertThat(option.capabilities().promptCacheMode().name()).isEqualTo("KEYED_PREFIX");
                });
        } finally {
            Files.deleteIfExists(workspace);
        }
    }

    @Test
    void createsStableNativeResponsesModelIdentity() {
        ProductProviderConfiguration configuration =
                new ProductProviderConfiguration("gpt-product", "secret", Optional.empty(), Duration.ofSeconds(10),
                        1_024);

        try (ProductModelHandle model = new OpenAiProductProviderFactory().create(configuration)) {
            assertThat(model.model().id()).isEqualTo("openai:gpt-product");
            assertThat(model.capabilityProfile().contextWindowTokens()).isZero();
            assertThat(model.capabilityProfile().promptCacheMode())
                .isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.KEYED_PREFIX);
            assertThat(model.capabilityProfile().supportsLarkGrammarTools()).isTrue();
            assertThat(model.capabilityProfile().toolInputModes())
                .contains(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA,
                        ProductModelCapabilityProfile.ToolInputMode.FREEFORM_TEXT,
                        ProductModelCapabilityProfile.ToolInputMode.LARK_GRAMMAR);
            ModelResponse response = response(100, 20,
                    Map.of("openai.cached_input_tokens", "60", "openai.cache_write_input_tokens", "10",
                            "openai.reasoning_output_tokens", "8"));
            assertThat(model.usageNormalizer().normalize(response)).satisfies(usage -> {
                assertThat(usage.inputTokens()).isEqualTo(100);
                assertThat(usage.cacheReadInputTokens()).isEqualTo(60);
                assertThat(usage.cacheWriteInputTokens()).isEqualTo(10);
                assertThat(usage.reasoningOutputTokens()).isEqualTo(8);
            });
        }
    }

    @Test
    void publishesKnownContextCapacityForOpenAiModelFamilies() {
        ProductProviderConfiguration configuration =
                new ProductProviderConfiguration("gpt-5.6-sol", "secret", Optional.empty(), Duration.ofSeconds(10),
                        8_192);

        ProductModelCapabilityProfile profile = new OpenAiProductProviderFactory().capabilityProfile(configuration);

        assertThat(profile.contextWindowTokens()).isEqualTo(272_000);
        assertThat(profile.contextWindowMode()).isEqualTo(ProductModelCapabilityProfile.ContextWindowMode.SHARED);
        assertThat(profile.hasKnownContextWindow()).isTrue();
    }

    @Test
    void actualProductProviderDoesNotRetryBeforeServerMinimumOrBeyondRunDeadline() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(429)
                    .setHeader("Content-Type", "application/json")
                    .setHeader("Retry-After", "30")
                    .setBody("{\"error\":{\"message\":\"limited\",\"type\":\"rate_limit_error\"}}"));
            server.start();
            ProductProviderConfiguration configuration = new ProductProviderConfiguration("gpt-product", "secret",
                    Optional.of(server.url("/v1/").uri()), Duration.ofSeconds(10), 1_024);
            try (ProductModelHandle handle = new OpenAiProductProviderFactory().create(configuration)) {
                var telemetry = new ProductProviderTelemetry();
                var model = new ProductProviderRetryingModel(handle.model(),
                        ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.OPENAI_COMPATIBLE),
                        telemetry);
                var context = new ModelCallContext(RunId.of("rate-limited-run"), TurnId.of("rate-limited-turn"),
                        Instant.now().plusSeconds(15), () -> false);
                var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("rate-limited-user"), "work")),
                        List.of(), Map.of());
                assertThatThrownBy(() -> model.generate(request, context, ignored -> {})
                        .toCompletableFuture().get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(ModelExecutionException.class)
                        .satisfies(failure -> {
                            var cause = (ModelExecutionException) failure.getCause();
                            assertThat(cause.errorCode()).isEqualTo("OPENAI_HTTP_429");
                            assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                            assertThat(cause.retryAfter()).contains(Duration.ofSeconds(30));
                        });
                assertThat(server.getRequestCount()).isEqualTo(1);
                assertThat(telemetry.evidenceData()).containsEntry("providerRetryAttempts", 0)
                        .containsEntry("providerRetryScheduledAttempts", 0);
            }
        }
    }

    @Test
    void compatibleEndpointStreamsProgressAndUsesCompletedResponseAsAuthority() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                        """
                        data: {"type":"response.output_item.added","output_index":0,"sequence_number":1,"item":{"id":"function_item_1","type":"function_call","status":"in_progress","arguments":"","call_id":"call_compatible","name":"lookup"}}

                        data: {"type":"response.function_call_arguments.done","arguments":"{}","item_id":"function_item_1","name":"lookup","output_index":0,"sequence_number":2}

                        data: {"type":"response.completed","sequence_number":3,"response":{"id":"resp_compatible","object":"response","created_at":1,"status":"completed","model":"gpt-product","output":[{"id":"function_item_1","type":"function_call","status":"completed","arguments":"{}","call_id":"call_compatible","name":"lookup"}],"parallel_tool_calls":false,"tools":[],"usage":{"input_tokens":1,"input_tokens_details":{"cached_tokens":0},"output_tokens":1,"output_tokens_details":{"reasoning_tokens":0},"total_tokens":2}}}

                        data: [DONE]

                        """));
            server.start();
            ProductProviderConfiguration configuration = new ProductProviderConfiguration("gpt-product", "secret",
                    Optional.of(server.url("/v1/").uri()), Duration.ofSeconds(10), 1_024);

            try (ProductModelHandle model = new OpenAiProductProviderFactory().create(configuration)) {
                assertThat(model.capabilityProfile().supportsLarkGrammarTools()).isFalse();
                assertThat(model.capabilityProfile().toolInputModes())
                    .containsExactly(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA);
                List<ModelStreamEvent> events = new ArrayList<>();
                ModelResponse response = model
                    .model()
                    .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "look it up")),
                                    List.of(new ModelTool("lookup", "Look up", "{\"type\":\"object\"}")), Map.of()),
                            new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10), () -> false),
                            events::add)
                    .toCompletableFuture()
                    .join();
                assertThat(response.message().toolCalls())
                    .singleElement()
                    .satisfies(call -> {
                        assertThat(call.id().value()).isEqualTo("call_compatible");
                        assertThat(call.toolName()).isEqualTo("lookup");
                    });
                assertThat(events)
                    .anySatisfy(event -> assertThat(event)
                        .isInstanceOfSatisfying(ModelStreamEvent.ToolCallDelta.class, delta -> assertThat(delta.complete())
                            .isTrue()));
                assertThat(server.takeRequest().getBody().readUtf8()).doesNotContain("\"prompt_cache_key\"");
            }
        }
    }

    private static ModelResponse response(long input, long output, Map<String, String> metadata) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("assistant"), "done", List.of()),
                Optional.of("response"), ModelResponseStatus.COMPLETE, "completed", ModelUsage.tokens(input, output),
                metadata);
    }
}
