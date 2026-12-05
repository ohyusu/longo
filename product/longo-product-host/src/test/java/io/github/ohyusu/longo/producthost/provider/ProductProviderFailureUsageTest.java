package io.github.ohyusu.longo.producthost.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class ProductProviderFailureUsageTest {
    @Test
    void realDeepSeekInvalidTerminalRetainsParsedUsageThroughProductWrappers() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String stream = "data: {\"id\":\"private-response-id\",\"model\":\"deepseek-v4-flash\","
                    + "\"usage\":{\"prompt_tokens\":17,\"completion_tokens\":3},"
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"private-partial-output\"},"
                    + "\"finish_reason\":null}]}\n\ndata: [DONE]\n\n";
            try (var output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (var delegate = new DeepSeekChatCompletionsModel(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key",
                "deepseek-v4-flash", 512, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10))) {
            ProductProviderTelemetry telemetry = new ProductProviderTelemetry(Optional.of(pricing(false)));
            AgentModel retrying = new ProductProviderRetryingModel(delegate,
                    ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK), telemetry);
            AtomicInteger normalizations = new AtomicInteger();
            ProductProviderTelemetryModel model = new ProductProviderTelemetryModel(retrying, response -> {
                normalizations.incrementAndGet();
                return ProductProviderUsage.totals(response.usage());
            }, telemetry);
            List<ModelStreamEvent> events = new ArrayList<>();

            ExecutionException thrown = catchThrowableOfType(() -> model.generate(request(), context(), events::add)
                    .toCompletableFuture().get(5, TimeUnit.SECONDS), ExecutionException.class);

            assertThat(thrown).hasCauseInstanceOf(ModelExecutionException.class);
            ModelExecutionException failure = (ModelExecutionException) thrown.getCause();
            assertThat(failure.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
            assertThat(failure.errorCode()).isEqualTo("DEEPSEEK_INVALID_STREAM_RESPONSE");
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(requests).hasValue(1);
            assertThat(normalizations).hasValue(0);
            assertUnsettledUsage(telemetry, ModelUsage.tokens(17, 3));
            assertThat(telemetry.snapshot().estimatedCost()).get().satisfies(quote -> {
                assertThat(quote.decimalAmount()).isEqualTo("0.000023");
                assertThat(quote.complete()).isTrue();
            });
            assertThat(call(telemetry, 0))
                    .containsEntry("outcome", "UNSETTLED")
                    .containsEntry("inputTokens", "17")
                    .containsEntry("outputTokens", "3")
                    .containsEntry("inputTokensReported", true)
                    .containsEntry("outputTokensReported", true)
                    .containsEntry("cacheReadInputTokensReported", false)
                    .containsEntry("normalized", false)
                    .containsEntry("estimatedCostComplete", true);
            assertThat(productEvents(events)).singleElement().satisfies(event -> {
                assertThat(event.attributes())
                        .containsEntry("terminationKind", "MODEL_OUTCOME_UNKNOWN")
                        .containsEntry("inputTokens", "17")
                        .containsEntry("outputTokens", "3")
                        .containsEntry("providerResponseObserved", "true");
                assertThat(event.toString()).doesNotContain("private-response-id", "private-partial-output");
            });
            assertThat(telemetry.evidenceData()).containsEntry("providerRetryAttempts", 0);
            assertThat(telemetry.evidenceData().toString()).doesNotContain("private-response-id", "private-partial-output");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wrappedAsyncFailureAddsKnownTotalsAndEventEvidenceWithoutCalibratingTheNextRequest() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry(Optional.of(pricing(false)));
        AtomicInteger normalizations = new AtomicInteger();
        var first = instrument(() -> CompletableFuture.completedFuture(response(ModelUsage.tokens(100, 20))),
                telemetry, normalizations);
        ModelRequest measured = request();
        first.generate(measured, context(), ignored -> {}).toCompletableFuture().join();
        assertThat(telemetry.estimateTaskInputTokens(measured.messages())).isEqualTo(100);
        List<AgentMessage> appended = new ArrayList<>(measured.messages());
        appended.add(AgentMessage.assistant(MessageId.of("assistant-next"), "pending", List.of()));
        ModelUsage reported = new ModelUsage(7, 3, new BigDecimal("123.45"), true, true, true);
        ModelExecutionException failure = failure(ModelFailureKind.KNOWN_FAILURE, reported);
        CompletionException wrapped = new CompletionException(new ExecutionException(failure));
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>();
        List<ModelStreamEvent> events = new ArrayList<>();
        var result = instrument(() -> upstream, telemetry, normalizations)
                .generate(new ModelRequest(appended, List.of(), Map.of()), context(), events::add).toCompletableFuture();

        upstream.completeExceptionally(wrapped);

        assertThatThrownBy(result::join).isSameAs(wrapped);
        assertThat(telemetry.snapshot().usage()).isEqualTo(ProductProviderUsage.totals(ModelUsage.tokens(107, 23)));
        assertThat(telemetry.snapshot().latestCallUsage()).isEqualTo(ProductProviderUsage.totals(reported));
        assertThat(telemetry.snapshot().calls()).isEqualTo(2);
        assertThat(telemetry.snapshot().settledCalls()).isEqualTo(1);
        assertThat(telemetry.snapshot().unsettledCalls()).isEqualTo(1);
        assertThat(telemetry.snapshot().latestCallSettled()).isFalse();
        assertThat(telemetry.snapshot().normalizationFailures()).isZero();
        assertThat(normalizations).hasValue(1);
        assertThat(telemetry.snapshot().estimatedCost()).get().satisfies(quote -> {
            assertThat(quote.decimalAmount()).isEqualTo("0.000153");
            assertThat(quote.complete()).isTrue();
        });
        assertThat(call(telemetry, 1))
                .containsEntry("outcome", "UNSETTLED")
                .containsEntry("terminationKind", "MODEL_KNOWN_FAILURE")
                .containsEntry("inputTokens", "7")
                .containsEntry("outputTokens", "3")
                .containsEntry("estimatedCost", "0.000013");
        assertThat(productEvents(events)).singleElement().satisfies(event -> assertThat(event.attributes())
                .containsEntry("inputTokens", "7").containsEntry("outputTokens", "3")
                .containsEntry("outcome", "UNSETTLED").containsEntry("estimatedCost", "0.000013"));
        appended.add(AgentMessage.user(MessageId.of("follow-up"), "continue"));
        assertThat(telemetry.estimateTaskInputTokens(appended))
                .isEqualTo(ToolResultCompactionProjector.estimatedProviderTokens(appended))
                .isNotEqualTo(7).isNotEqualTo(100);
        assertThat(failure.usage()).isEqualTo(reported);
    }

    @Test
    void synchronousFailurePreservesPartialTotalsAndOriginalReportedFlags() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry(Optional.of(pricing(false)));
        ModelUsage partial = new ModelUsage(11, 5, new BigDecimal("99"), true, false, true);
        ModelExecutionException failure = failure(ModelFailureKind.UNKNOWN, partial);
        AtomicInteger normalizations = new AtomicInteger();
        List<ModelStreamEvent> events = new ArrayList<>();
        var model = instrument(() -> { throw failure; }, telemetry, normalizations);

        assertThatThrownBy(() -> model.generate(request(), context(), events::add)).isSameAs(failure);

        assertUnsettledUsage(telemetry, partial);
        assertThat(normalizations).hasValue(0);
        assertThat(telemetry.snapshot().estimatedCost()).get().satisfies(quote -> {
            assertThat(quote.complete()).isFalse();
            assertThat(quote.amount()).isEqualByComparingTo(BigDecimal.ZERO);
        });
        assertThat(productEvents(events)).singleElement().satisfies(event -> assertThat(event.attributes())
                .containsEntry("inputTokens", "11").containsEntry("inputTokensReported", "true")
                .containsEntry("outputTokens", "5").containsEntry("outputTokensReported", "false")
                .containsEntry("estimatedCostComplete", "false"));
    }

    @Test
    void aFailureWithoutUsageRemainsAnAccountingGapAfterLaterSuccess() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry(Optional.of(pricing(false)));
        ModelExecutionException failure = new ModelExecutionException(ModelFailureKind.UNKNOWN, "MISSING_USAGE", "missing");
        AtomicInteger normalizations = new AtomicInteger();
        var failed = instrument(() -> CompletableFuture.failedFuture(failure), telemetry, normalizations);
        assertThatThrownBy(() -> failed.generate(request(), context(), ignored -> {}).toCompletableFuture().join())
                .hasCause(failure);
        assertUnsettledUsage(telemetry, ModelUsage.unreported());

        instrument(() -> CompletableFuture.completedFuture(response(ModelUsage.tokens(13, 2))), telemetry, normalizations)
                .generate(request(), context(), ignored -> {}).toCompletableFuture().join();

        assertThat(telemetry.snapshot().usage())
                .isEqualTo(new ProductProviderUsage(13, 0, 0, 2, 0, false, false, false, false, false));
        assertThat(telemetry.snapshot().estimatedCost()).get().satisfies(quote -> {
            assertThat(quote.decimalAmount()).isEqualTo("0.000017");
            assertThat(quote.complete()).isFalse();
        });
        assertThat(call(telemetry, 0)).containsEntry("inputTokensReported", false).containsEntry("outputTokensReported", false);
    }

    @Test
    void knownFailureTotalsCannotInventMissingCacheEvidenceForCatalogPricing() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry(Optional.of(pricing(true)));
        ModelExecutionException failure = failure(ModelFailureKind.UNKNOWN, ModelUsage.tokens(7, 3));
        var model = instrument(() -> CompletableFuture.failedFuture(failure), telemetry, new AtomicInteger());

        assertThatThrownBy(() -> model.generate(request(), context(), ignored -> {}).toCompletableFuture().join())
                .hasCause(failure);

        assertUnsettledUsage(telemetry, failure.usage());
        assertThat(telemetry.snapshot().latestCallEstimatedCost()).get().satisfies(quote -> {
            assertThat(quote.complete()).isFalse();
            assertThat(quote.amount()).isEqualByComparingTo(BigDecimal.ZERO);
        });
        assertThat(call(telemetry, 0)).containsEntry("cacheReadInputTokensReported", false)
                .containsEntry("cacheWriteInputTokensReported", false).containsEntry("reasoningOutputTokensReported", false)
                .containsEntry("estimatedCostComplete", false);
    }

    @Test
    void overflowingFailureAggregationPreservesKnownSubtotalAndCompletesWithTheOriginalFailure() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AtomicInteger normalizations = new AtomicInteger();
        instrument(() -> CompletableFuture.completedFuture(response(ModelUsage.tokens(Long.MAX_VALUE - 1, 1))),
                telemetry, normalizations).generate(request(), context(), ignored -> {}).toCompletableFuture().join();
        ModelExecutionException failure = failure(ModelFailureKind.UNKNOWN, ModelUsage.tokens(9, 3));
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>();
        var result = instrument(() -> upstream, telemetry, normalizations)
                .generate(request(), context(), ignored -> {}).toCompletableFuture();

        upstream.completeExceptionally(failure);

        assertThatThrownBy(() -> result.get(1, TimeUnit.SECONDS)).hasCause(failure);
        assertThat(telemetry.snapshot().usage()).isEqualTo(
                new ProductProviderUsage(Long.MAX_VALUE - 1, 0, 0, 1, 0, false, false, false, false, false));
        assertThat(telemetry.snapshot().latestCallUsage()).isEqualTo(ProductProviderUsage.totals(failure.usage()));
        assertThat(telemetry.snapshot().calls()).isEqualTo(2);
        assertThat(telemetry.snapshot().unsettledCalls()).isEqualTo(1);
        assertThat(call(telemetry, 1)).containsEntry("inputTokens", "9").containsEntry("outputTokens", "3");
    }

    @Test
    void lateFailureUsageIsObservedOnceWithoutReplacingCallerCancellation() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AtomicInteger cancellations = new AtomicInteger();
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                cancellations.incrementAndGet();
                return false;
            }
        };
        List<ModelStreamEvent> events = new ArrayList<>();
        var result = instrument(() -> upstream, telemetry, new AtomicInteger())
                .generate(request(), context(), events::add).toCompletableFuture();
        assertThat(result.cancel(true)).isTrue();
        assertThat(telemetry.snapshot().calls()).isZero();
        ModelExecutionException failure = failure(ModelFailureKind.UNKNOWN, ModelUsage.tokens(7, 3));

        assertThat(upstream.completeExceptionally(failure)).isTrue();

        assertThat(result).isCancelled();
        assertThat(result.cancel(true)).isTrue();
        assertThat(cancellations).hasValue(1);
        assertUnsettledUsage(telemetry, failure.usage());
        assertThat(telemetry.snapshot().latestCallCancellationRequested()).isTrue();
        assertThat(call(telemetry, 0)).containsEntry("outcome", "UNSETTLED")
                .containsEntry("terminationKind", "MODEL_OUTCOME_UNKNOWN").containsEntry("cancellationRequested", true);
        assertThat(productEvents(events)).hasSize(1);
    }

    private static void assertUnsettledUsage(ProductProviderTelemetry telemetry, ModelUsage usage) {
        var snapshot = telemetry.snapshot();
        assertThat(snapshot.calls()).isEqualTo(1);
        assertThat(snapshot.settledCalls()).isZero();
        assertThat(snapshot.unsettledCalls()).isEqualTo(1);
        assertThat(snapshot.latestCallSettled()).isFalse();
        assertThat(snapshot.usage()).isEqualTo(ProductProviderUsage.totals(usage));
        assertThat(snapshot.latestCallUsage()).isEqualTo(ProductProviderUsage.totals(usage));
        assertThat(snapshot.normalizationFailures()).isZero();
    }

    private static ProductProviderTelemetryModel instrument(Supplier<CompletionStage<ModelResponse>> generate,
            ProductProviderTelemetry telemetry, AtomicInteger normalizations) {
        AgentModel delegate = new AgentModel() {
            @Override
            public String id() { return "failure-fixture"; }
            @Override
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) { return generate.get(); }
        };
        return new ProductProviderTelemetryModel(delegate, response -> {
            normalizations.incrementAndGet();
            return ProductProviderUsage.totals(response.usage());
        }, telemetry);
    }

    private static ProductModelPricingProfile pricing(boolean discountedCache) {
        return new ProductModelPricingProfile("USD", BigDecimal.ONE,
                discountedCache ? new BigDecimal("0.1") : BigDecimal.ONE, BigDecimal.ONE,
                new BigDecimal("2"), "failure-usage-v1", URI.create("https://example.com/pricing"));
    }

    private static ModelExecutionException failure(ModelFailureKind kind, ModelUsage usage) {
        return new ModelExecutionException(kind, "FIXTURE_FAILURE", "private-provider-diagnostic", null,
                Optional.of("private-response-id"), Optional.empty(), usage);
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "fixture".repeat(400))), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10), () -> false);
    }

    private static ModelResponse response(ModelUsage usage) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("assistant"), "response", List.of()),
                Optional.of("response-id"), ModelResponseStatus.COMPLETE, "stop", usage, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> call(ProductProviderTelemetry telemetry, int index) {
        return (Map<String, Object>) ((List<?>) telemetry.evidenceData().get("providerCallEvidence")).get(index);
    }

    private static List<ModelStreamEvent.ProviderEvent> productEvents(List<ModelStreamEvent> events) {
        return events.stream().filter(ModelStreamEvent.ProviderEvent.class::isInstance)
                .map(ModelStreamEvent.ProviderEvent.class::cast)
                .filter(event -> ProductProviderTelemetryModel.EVENT_CODE.equals(event.code())).toList();
    }
}
