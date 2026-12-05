package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelPricingProfile;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsage;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class ProductSessionTitleGeneratorTest {
    private static final ProductModelProfile PROFILE =
            new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "deepseek-fixture", "off", 512, ProductModelProfile.OutputBudgetMode.FIXED);
    @TempDir
    Path root;

    @Test
    void generatesOneBoundedNoToolTitleWithoutBlockingTheTaskModel() throws Exception {
        ProductSessionStore sessions = sessions("generated");
        SessionId sessionId = SessionId.of("generated-title-session");
        String prompt = "全面优化编码任务标题和侧栏展示体验";
        append(sessions, sessionId, prompt);
        AtomicReference<ModelRequest> request = new AtomicReference<>();
        AgentModel model = model((value, ignored) -> {
            request.set(value);
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "title-response"), "<title>优化编码任务标题</title>", List.of())));
        });

        try (ProductSessionTitleGenerator generator =
                new ProductSessionTitleGenerator(sessions, sessionId, () -> ProductModelHandle.borrowed(model))) {
            assertThat(generator.start(user("generated-title-request", prompt)).toCompletableFuture().join()).isTrue();
        }

        assertThat(sessions.sessions(10).get(0).title()).isEqualTo("优化编码任务标题");
        assertThat(request.get().tools()).isEmpty();
        assertThat(request.get().options()).containsEntry("maxTokens", 64);
        assertThat(request.get().messages()).hasSize(2);
        assertThat(request.get().messages().get(0).requireTextOnly())
            .contains("use the user's language", "never recast building, implementing, fixing, or changing");
        assertThat(request.get().messages().get(1).requireTextOnly()).isEqualTo("全面优化编码任务标题和侧栏展示体验");
    }

    @Test
    void exposesTheAuxiliaryCallUsageWithoutAddingItToCodingRunTotals() throws Exception {
        ProductSessionStore sessions = sessions("usage");
        SessionId sessionId = SessionId.of("generated-title-usage");
        String prompt = "修复任务用量展示";
        append(sessions, sessionId, prompt);
        AtomicReference<ModelRequest> providerRequest = new AtomicReference<>();
        AgentModel model = model((request, ignored) -> {
            providerRequest.set(request);
            return CompletableFuture.completedFuture(
                    new ModelResponse(AgentMessage.assistant(MessageId.of("usage-title-response"),
                                    "<title>修复任务用量展示</title>", List.of()), Optional.of("title-provider-response"),
                            ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(120, 8), Map.of()));
        });
        ProductModelPricingProfile pricing = new ProductModelPricingProfile("USD", BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, new BigDecimal("2"), "title-catalog-v1", URI.create("https://example.com/pricing"));
        Supplier<ProductModelHandle> titleModel = () -> observedTitleModel(model, pricing);

        try (ProductSessionTitleGenerator generator = new ProductSessionTitleGenerator(sessions, sessionId, titleModel)) {
            assertThat(generator.start(user("usage-title-request", prompt)).toCompletableFuture().join()).isTrue();
            assertThat(generator.usageDetails())
                .containsEntry("purpose", "session-title")
                .containsEntry("status", "SETTLED")
                .containsEntry("includedInRunTotals", false)
                .containsEntry("modelId", "title-model")
                .containsEntry("providerCalls", 1)
                .containsEntry("settledProviderCalls", 1)
                .containsEntry("unsettledProviderCalls", 0)
                .containsEntry("inputTokens", "120")
                .containsEntry("outputTokens", "8")
                .containsEntry("estimatedCost", "0.000136")
                .containsEntry("estimatedCostComplete", true);
        }

        assertThat(providerRequest.get().options())
            .containsExactly(Map.entry("maxTokens", 64))
            .doesNotContainKey("compileflow.product.request");
    }

    @Test
    void delayedGenerationCannotReplaceAUserRename() throws Exception {
        ProductSessionStore sessions = sessions("rename-race");
        SessionId sessionId = SessionId.of("generated-title-rename-race");
        String prompt = "修复侧栏标题";
        append(sessions, sessionId, prompt);
        CountDownLatch called = new CountDownLatch(1);
        CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        AgentModel model = model((request, ignored) -> {
            called.countDown();
            return response;
        });

        try (ProductSessionTitleGenerator generator =
                new ProductSessionTitleGenerator(sessions, sessionId, () -> ProductModelHandle.borrowed(model))) {
            CompletableFuture<Boolean> generated =
                    generator.start(user("rename-title-request", prompt)).toCompletableFuture();
            assertThat(called.await(5, TimeUnit.SECONDS)).isTrue();
            sessions.rename(sessionId, "用户保留的标题");
            response.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("late-title-response"),
                    "<title>模型延迟标题</title>", List.of())));
            assertThat(generated.join()).isFalse();
        }

        assertThat(sessions.sessions(10).get(0).title()).isEqualTo("用户保留的标题");
    }

    @Test
    void startsFromTheRoutedUserRequestBeforeTheJournalCommit() throws Exception {
        ProductSessionStore sessions = sessions("commit-race");
        SessionId sessionId = SessionId.of("generated-title-commit-race");
        sessions.prepare(sessionId);
        String prompt = "请只读分析当前项目的飞行棋键盘交互入口";
        CountDownLatch called = new CountDownLatch(1);
        AgentModel model = model((request, ignored) -> {
            called.countDown();
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "commit-race-title-response"), "<title>分析飞行棋键盘交互</title>", List.of())));
        });

        try (ProductSessionTitleGenerator generator =
                new ProductSessionTitleGenerator(sessions, sessionId, () -> ProductModelHandle.borrowed(model))) {
            CompletableFuture<Boolean> generated =
                    generator.start(user("commit-race-title-request", prompt)).toCompletableFuture();
            assertThat(called.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(generated.join()).isTrue();
            append(sessions, sessionId, prompt);
        }

        assertThat(sessions.sessions(10).get(0).title()).isEqualTo("分析飞行棋键盘交互");
    }

    @Test
    void boundsModelInputByUtf8BytesWithoutSplittingUnicode() throws Exception {
        ProductSessionStore sessions = sessions("utf8-bound");
        SessionId sessionId = SessionId.of("generated-title-utf8-bound");
        sessions.prepare(sessionId);
        String prompt = "象棋标题体验😀".repeat(1_000);
        AtomicReference<String> input = new AtomicReference<>();
        AgentModel model = model((request, ignored) -> {
            input.set(request.messages().get(1).requireTextOnly());
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "utf8-title-response"), "<title>优化象棋标题体验</title>", List.of())));
        });

        try (ProductSessionTitleGenerator generator =
                new ProductSessionTitleGenerator(sessions, sessionId, () -> ProductModelHandle.borrowed(model))) {
            assertThat(generator.start(user("utf8-title-request", prompt)).toCompletableFuture().join()).isTrue();
        }

        assertThat(input.get().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(4_096);
        assertThat(input.get().codePoints())
            .noneMatch(value -> value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE);
    }

    @Test
    void oneSlowSessionDoesNotBlockAnotherSessionTitle() throws Exception {
        ProductSessionStore sessions = sessions("cross-session-concurrency");
        SessionId slowSession = SessionId.of("generated-title-slow-session");
        SessionId fastSession = SessionId.of("generated-title-fast-session");
        sessions.prepare(slowSession);
        sessions.prepare(fastSession);
        CountDownLatch slowCalled = new CountDownLatch(1);
        CountDownLatch fastCalled = new CountDownLatch(1);
        CompletableFuture<ModelResponse> slowResponse = new CompletableFuture<>();
        AgentModel slowModel = model((request, ignored) -> {
            slowCalled.countDown();
            return slowResponse;
        });
        AgentModel fastModel = model((request, ignored) -> {
            fastCalled.countDown();
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "fast-title-response"), "<title>快速任务标题</title>", List.of())));
        });

        try (ProductSessionTitleGenerator slow =
                new ProductSessionTitleGenerator(sessions, slowSession, () -> ProductModelHandle.borrowed(slowModel));
                ProductSessionTitleGenerator fast =
                new ProductSessionTitleGenerator(sessions, fastSession, () -> ProductModelHandle.borrowed(fastModel))) {
            CompletableFuture<Boolean> slowGeneration =
                    slow.start(user("slow-title-request", "分析大型项目的完整架构")).toCompletableFuture();
            assertThat(slowCalled.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(slow.usageDetails())
                .containsEntry("status", "IN_FLIGHT")
                .containsEntry("includedInRunTotals", false)
                .containsEntry("providerCalls", 0)
                .containsEntry("inputTokensReported", false);
            CompletableFuture<Boolean> fastGeneration =
                    fast.start(user("fast-title-request", "修复侧栏标题")).toCompletableFuture();
            assertThat(fastCalled.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(fastGeneration.join()).isTrue();
            slowResponse.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("slow-title-response"),
                    "<title>大型项目架构分析</title>", List.of())));
            assertThat(slowGeneration.join()).isTrue();
        }

        append(sessions, slowSession, "分析大型项目的完整架构");
        append(sessions, fastSession, "修复侧栏标题");

        assertThat(sessions.sessions(10))
            .extracting(summary -> summary.title())
            .containsExactlyInAnyOrder("快速任务标题", "大型项目架构分析");
    }

    @Test
    void boundsConcurrentBackgroundGenerationWithoutQueueingDerivedWork() throws Exception {
        ProductSessionStore sessions = sessions("bounded-concurrency");
        CountDownLatch admitted = new CountDownLatch(4);
        AtomicInteger calls = new AtomicInteger();
        AgentModel blockedModel = model((request, ignored) -> {
            calls.incrementAndGet();
            admitted.countDown();
            return new CompletableFuture<>();
        });
        List<ProductSessionTitleGenerator> generators = new ArrayList<>();
        List<CompletableFuture<Boolean>> results = new ArrayList<>();
        try {
            for (int index = 0; index < 12; index++) {
                SessionId sessionId = SessionId.of("bounded-title-session-" + index);
                sessions.prepare(sessionId);
                ProductSessionTitleGenerator generator =
                        new ProductSessionTitleGenerator(sessions, sessionId, () -> ProductModelHandle.borrowed(
                        blockedModel));
                generators.add(generator);
                results.add(generator
                    .start(user("bounded-title-request-" + index, "生成任务标题 " + index))
                    .toCompletableFuture());
            }

            assertThat(admitted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(calls).hasValue(4);
            assertThat(results
                .stream()
                .filter(CompletableFuture::isDone)
                .filter(result -> !result.join())
                .count()).isEqualTo(8);
        } finally {
            generators.forEach(ProductSessionTitleGenerator::close);
        }
    }

    private ProductSessionStore sessions(String suffix) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-" + suffix));
        return new ProductSessionStore(root.resolve("sessions-" + suffix), workspace, PROFILE);
    }

    @Test
    void closingWhileProviderReturnsItsFutureCancelsTheLateCall() throws Exception {
        ProductSessionStore sessions = sessions("late-call");
        SessionId sessionId = SessionId.of("late-call-session");
        append(sessions, sessionId, "保留原始任务标题");
        String originalTitle = sessions.sessions(10).get(0).title();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        response.whenComplete((value, failure) -> {
            if (response.isCancelled()) {
                cancelled.countDown();
            }
        });
        AgentModel model = model((request, context) -> {
            entered.countDown();
            await(release);
            return response;
        });
        try (ProductSessionTitleGenerator generator =
                new ProductSessionTitleGenerator(sessions, sessionId, () -> ProductModelHandle.borrowed(model))) {
            generator.start(user("late-call-request", "保留原始任务标题"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            generator.close();
            release.countDown();
            assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(generator.usageDetails())
                .containsEntry("status", "UNSETTLED")
                .containsEntry("includedInRunTotals", false)
                .containsEntry("inputTokensReported", false)
                .containsEntry("outputTokensReported", false);
            assertThat(sessions.sessions(10).get(0).title()).isEqualTo(originalTitle);
        } finally {
            release.countDown();
            response.cancel(true);
        }
    }

    @Test
    void closingWhileFactoryIsOpeningDoesNotDispatchANewTitleCall() throws Exception {
        ProductSessionStore sessions = sessions("late-factory");
        SessionId sessionId = SessionId.of("late-factory-session");
        sessions.prepare(sessionId);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch handleClosed = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = model((request, context) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "factory-title-response"), "迟到标题", List.of())));
        });
        try (ProductSessionTitleGenerator generator = new ProductSessionTitleGenerator(sessions, sessionId, () -> {
            entered.countDown();
            await(release);
            return ProductModelHandle.owned(model, handleClosed::countDown);
        })) {
            generator.start(user("factory-title-request", "保留原始任务标题"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            generator.close();
            release.countDown();
            assertThat(handleClosed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(calls).hasValue(0);
        } finally {
            release.countDown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test release timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    @Test
    void deadlineCancelsTheProviderWithoutPoisoningItsFutureAndKeepsTheProvisionalTitle() throws Exception {
        ProductSessionStore sessions = sessions("deadline");
        SessionId sessionId = SessionId.of("deadline-title-session");
        append(sessions, sessionId, "保留原始任务标题");
        String original = sessions.sessions(10).get(0).title();
        CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        AgentModel model = model((request, context) -> {
            calls.incrementAndGet();
            return response;
        });
        try (ProductSessionTitleGenerator generator = new ProductSessionTitleGenerator(sessions, sessionId,
                () -> ProductModelHandle.owned(model, closed::incrementAndGet), Clock.systemUTC(), Duration.ofMillis(40))) {
            assertThat(generator
                .start(user("deadline-title-request", "保留原始任务标题"))
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS))
                .isFalse();
            assertThat(response.isCancelled()).isTrue();
            assertThat(calls).hasValue(1);
            assertThat(closed).hasValue(1);
            assertThat(generator.usageDetails())
                .containsEntry("status", "UNSETTLED")
                .containsEntry("providerCalls", 1)
                .containsEntry("unsettledProviderCalls", 1)
                .containsEntry("terminationKind", "CALLER_CANCELLED")
                .containsEntry("inputTokensReported", false)
                .containsEntry("outputTokensReported", false);
            assertThat(response.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("expired-title"),
                    "过期标题", List.of()))))
                .isFalse();
            assertThat(sessions.sessions(10).get(0).title()).isEqualTo(original);
        }
    }

    private static void append(ProductSessionStore sessions, SessionId sessionId, String prompt) {
        sessions.prepare(sessionId);
        sessions
            .append(sessionId, 0,
                    List.of(new SessionEntry(1, RunId.of("title-run"),
                                    AgentMessage.user(MessageId.of("title-user"), prompt),
                                    Instant.parse("2026-08-29T00:00:00Z"), Map.of()),
                            new SessionEntry(2, RunId.of("title-run"),
                                    AgentMessage.assistant(MessageId.of("title-answer"), "done", List.of()),
                                    Instant.parse("2026-08-29T00:00:01Z"), Map.of())))
            .toCompletableFuture()
            .join();
    }

    private static AgentMessage user(String id, String prompt) {
        return AgentMessage.user(MessageId.of(id), prompt);
    }

    private static AgentModel model(Generation generation) {
        return new AgentModel() {
            @Override
            public String id() {
                return "title-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return generation.generate(request, context);
            }
        };
    }

    private static ProductModelHandle observedTitleModel(AgentModel model, ProductModelPricingProfile pricing) {
        return ProductModelHandle.owned(model, response -> ProductProviderUsage.totals(response.usage()), ProductModelCapabilityProfile.unknown(), Optional.of(
                pricing), () -> {});
    }

    @FunctionalInterface
    private interface Generation {
        CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context);
    }
}
