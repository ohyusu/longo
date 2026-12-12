package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsage;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Paid, explicit gate for the exact first-party DeepSeek product path.
 */
class DeepSeekProductLiveIT {
    @TempDir
    Path workspace;

    @Test
    void liveThinkingTextBoundary(TestReporter reporter) {
        String model = model();
        List<ModelStreamEvent> events = new ArrayList<>();
        long started = System.nanoTime();
        ModelResponse response;
        ProductProviderUsage usage;
        try (ProductModelHandle handle = ProductModelFactory.create(configuration(model))) {
            response = handle
                .model()
                .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("live-text-user"),
                                        "Reply with exactly: DEEPSEEK_LIVE_OK")), List.of(), Map.of("maxTokens", 128)),
                        context("live-text"), events::add)
                .toCompletableFuture()
                .join();
            usage = handle.usageNormalizer().normalize(response);
            assertThat(handle.model().id()).isEqualTo("deepseek:" + model + ":thinking-auto");
        }

        assertThat(response.message().requireTextOnly()).contains("DEEPSEEK_LIVE_OK");
        assertThat(response.message().toolCalls()).isEmpty();
        assertFinalContinuation(model, response, events);
        assertThat(response.usage().inputTokensReported()).isTrue();
        assertThat(response.usage().outputTokensReported()).isTrue();
        assertAuthoritativeUsageSplit(usage);
        assertThat(response.metadata()).containsEntry("deepseek.reasoning_effort", "auto");
        publish(reporter, model, "thinking-text", started, response, usage, events);
    }

    @Test
    void liveThinkingToolContinuationBoundary(TestReporter reporter) {
        String model = model();
        ModelTool lookup = new ModelTool("lookup_once", "Return one deterministic conformance value",
                """
                        {"type":"object","properties":{"key":{"type":"string"}},"required":["key"],"additionalProperties":false}
                        """);
        AgentMessage user = AgentMessage.user(MessageId.of("live-tool-user"),
                "Call lookup_once once with key live, then use its result to answer.");
        List<ModelStreamEvent> events = new ArrayList<>();
        long started = System.nanoTime();
        ModelResponse toolResponse;
        ModelResponse finalResponse;
        ProductProviderUsage toolUsage;
        ProductProviderUsage finalUsage;
        try (ProductModelHandle handle = ProductModelFactory.create(configuration(model))) {
            toolResponse = handle
                .model()
                .generate(new ModelRequest(List.of(user), List.of(lookup), Map.of("maxTokens", 4096)),
                        context("live-tool-call"), events::add)
                .toCompletableFuture()
                .join();
            toolUsage = handle.usageNormalizer().normalize(toolResponse);
            assertAuthoritativeUsageSplit(toolUsage);
            assertThat(toolResponse.message().toolCalls()).hasSize(1);
            assertThat(toolResponse.message().toolCalls().get(0).toolName()).isEqualTo("lookup_once");
            assertThat(toolResponse.message().providerContinuation()).hasValueSatisfying(continuation -> {
                assertThat(continuation.providerId()).isEqualTo("deepseek");
                assertThat(continuation.modelId()).contains(model);
                assertThat(continuation.protocol()).isEqualTo("deepseek.reasoning-content/1");
                assertThat(continuation.payload()).isNotBlank();
            });

            AgentMessage result = AgentMessage.toolStructured(MessageId.of("live-tool-result"),
                    toolResponse.message().toolCalls().get(0).id(), "lookup completed",
                    "{\"value\":\"DEEPSEEK_TOOL_LOOP_OK\"}",
                    ToolResultFact.from("lookup_once", ToolResult.success("lookup completed")), Map.of());
            finalResponse = handle
                .model()
                .generate(new ModelRequest(List.of(user, toolResponse.message(), result), List.of(),
                                Map.of("maxTokens", 4096)), context("live-tool-final"), events::add)
                .toCompletableFuture()
                .join();
            finalUsage = handle.usageNormalizer().normalize(finalResponse);
        }

        assertThat(finalResponse.message().requireTextOnly()).contains("DEEPSEEK_TOOL_LOOP_OK");
        assertThat(finalResponse.message().toolCalls()).isEmpty();
        assertFinalContinuation(model, finalResponse, events);
        assertThat(events)
            .anyMatch(event -> event instanceof ModelStreamEvent.ProviderEvent provider
                    && provider.code().equals("deepseek.reasoning.started"));
        assertAuthoritativeUsageSplit(finalUsage);
        publish(reporter, model, "thinking-tool-loop", started, finalResponse, toolUsage.plus(finalUsage), events);
    }

    private static void assertFinalContinuation(String model, ModelResponse response, List<ModelStreamEvent> events) {
        int characters = Integer.parseInt(response.metadata().get("deepseek.reasoning.characters"));
        var state = response.message().providerContinuation();
        assertThat(state.isPresent()).isEqualTo(characters > 0);
        if (state.isPresent()) {
            var continuation = state.orElseThrow();
            assertThat(continuation.providerId()).isEqualTo("deepseek");
            assertThat(continuation.modelId()).contains(model);
            assertThat(continuation.protocol()).isEqualTo("deepseek.reasoning-content/1");
            String reasoning = continuation.payload();
            assertThat(reasoning.length()).isEqualTo(characters);
            assertThat(response.message().requireTextOnly().contains(reasoning)).isFalse();
            assertThat(events.stream().filter(ModelStreamEvent.OutputTextDelta.class::isInstance)
                .map(ModelStreamEvent.OutputTextDelta.class::cast)
                .map(ModelStreamEvent.OutputTextDelta::text)
                .collect(java.util.stream.Collectors.joining()).contains(reasoning)).isFalse();
            assertThat(response.toString().contains(reasoning)).isFalse();
        }
    }

    private ProductHostConfiguration configuration(String model) {
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek",
                        "LONGO_MODEL", model, "DEEPSEEK_API_KEY", requiredEnvironment("DEEPSEEK_API_KEY"),
                        "LONGO_WORKSPACE", workspace.toString(), "LONGO_MODEL_TIMEOUT_SECONDS",
                        "600", "LONGO_MAX_OUTPUT_TOKENS", "4096"), workspace);
    }

    private static ModelCallContext context(String suffix) {
        return new ModelCallContext(RunId.of("deepseek-live-" + suffix), TurnId.of("deepseek-live-turn-" + suffix), Instant
            .now()
            .plus(Duration.ofMinutes(10)), () -> false);
    }

    private static String model() {
        return environmentOrDefault("LONGO_DEEPSEEK_MODEL", "deepseek-flash");
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required");
        }
        return value;
    }

    private static String environmentOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static void assertAuthoritativeUsageSplit(ProductProviderUsage usage) {
        assertThat(usage.inputTokensReported()).isTrue();
        assertThat(usage.outputTokensReported()).isTrue();
        assertThat(usage.cacheReadInputTokensReported())
            .as("DeepSeek official responses must report the complete prompt cache hit/miss split")
            .isTrue();
        assertThat(usage.cacheReadInputTokens()).isLessThanOrEqualTo(usage.inputTokens());
    }

    private static void publish(TestReporter reporter, String model, String boundary, long started,
            ModelResponse response, ProductProviderUsage usage, List<ModelStreamEvent> events) {
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        reporter.publishEntry(Map.ofEntries(Map.entry("provider", "deepseek"), Map.entry("model", model),
                Map.entry("boundary", boundary), Map.entry("elapsedMillis", Long.toString(elapsedMillis)),
                Map.entry("inputTokens", Long.toString(usage.inputTokens())),
                Map.entry("cacheReadInputTokens", Long.toString(usage.cacheReadInputTokens())),
                Map.entry("cacheReadInputTokensReported", Boolean.toString(usage.cacheReadInputTokensReported())),
                Map.entry("outputTokens", Long.toString(usage.outputTokens())),
                Map.entry("reasoningOutputTokens", Long.toString(usage.reasoningOutputTokens())),
                Map.entry("reasoningOutputTokensReported", Boolean.toString(usage.reasoningOutputTokensReported())),
                Map.entry("streamEvents", Integer.toString(events.size())),
                Map.entry("reasoningCharacters",
                        response.metadata().getOrDefault("deepseek.reasoning.characters", "unreported"))));
        System.out.printf(Locale.ROOT,
                "DeepSeek live evidence: provider=deepseek model=%s boundary=%s elapsedMillis=%d inputTokens=%d "
                + "cacheReadInputTokens=%d cacheReadInputTokensReported=%s outputTokens=%d "
                + "reasoningOutputTokens=%d reasoningOutputTokensReported=%s streamEvents=%d%n", model, boundary,
                elapsedMillis, usage.inputTokens(), usage.cacheReadInputTokens(), usage.cacheReadInputTokensReported(),
                usage.outputTokens(), usage.reasoningOutputTokens(), usage.reasoningOutputTokensReported(),
                events.size());
    }
}
