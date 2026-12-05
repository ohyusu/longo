package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.core.model.InMemoryModelAttemptStore;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetryModel;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsageNormalizer;
import io.github.ohyusu.longo.producthost.session.ProductConversationCompactionState;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises the actual Product Host / SessionAgentRunner automatic-summary path.
 * The only Provider is a deterministic local model, with the real physical-attempt
 * accounting wrapper retained so cost admission is independently observable.
 */
class ProductConversationCompactionBudgetTest {
    @TempDir
    Path workspace;

    @TempDir
    Path runtimeRoot;

    @Test
    void automaticSummaryAndTaskContributeToTheSameRuntimeUsage() {
        Observation observed = run(true, RunLimits.defaults());

        assertThat(observed.outcome().runtimeResult().termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(observed.requests()).hasSize(2);
        assertThat(observed.requests().get(0).tools()).isEmpty();
        assertThat(observed.logicalRequests()).hasSize(2);
        assertThat(observed.logicalRequests().get(0).options())
                .containsEntry(ProductProviderTelemetryModel.PURPOSE_OPTION, "conversation-compaction");
        assertThat(observed.contexts()).allSatisfy(context ->
                assertThat(context.runId()).isEqualTo(observed.outcome().runtimeResult().runId()));
        assertThat(observed.checkpoint()).isPresent();

        // Existing physical maxCost accounting already observes both calls.
        assertThat(observed.physicalDecisionCost()).isEqualByComparingTo("0.05");
        // Cumulative Runtime facts must describe the same original Run.
        assertThat(observed.outcome().runtimeResult().usage().inputTokens()).isEqualTo(22);
        assertThat(observed.outcome().runtimeResult().usage().outputTokens()).isEqualTo(5);
        assertThat(observed.outcome().runtimeResult().usage().cost()).isEqualByComparingTo("0.05");
        assertThat(observed.outcome().runtimeResult().usage().complete()).isTrue();
    }

    @Test
    void overBudgetSummaryIsObservedButCannotPublishOrTriggerTheTaskCall() {
        Observation observed = run(true, RunLimits.builder().maxInputTokens(10).build());

        assertThat(observed.outcome().runtimeResult().termination()).isEqualTo(RunTermination.LIMIT_REACHED);
        assertThat(observed.outcome().runtimeResult().terminalFailure()).get()
                .satisfies(failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-tokens"));
        assertThat(observed.requests()).hasSize(1);
        assertThat(observed.requests().get(0).tools()).isEmpty();
        assertThat(observed.checkpoint()).isEmpty();
        assertThat(observed.outcome().runtimeResult().usage().inputTokens()).isEqualTo(17);
        assertThat(observed.outcome().runtimeResult().usage().outputTokens()).isEqualTo(3);
        assertThat(observed.physicalDecisionCost()).isEqualByComparingTo("0.02");
    }

    @Test
    void automaticSummaryConsumesTheLastOriginalRunProviderSlot() {
        Observation observed = run(true, RunLimits.builder().maxProviderTurns(1).build());

        assertThat(observed.outcome().runtimeResult().termination()).isEqualTo(RunTermination.LIMIT_REACHED);
        assertThat(observed.outcome().runtimeResult().terminalFailure()).get()
                .satisfies(failure -> assertThat(failure.reasonCode()).isEqualTo("budget.provider-turns"));
        assertThat(observed.requests()).hasSize(1);
        assertThat(observed.requests().get(0).tools()).isEmpty();
        assertThat(observed.outcome().runtimeResult().usage().inputTokens()).isEqualTo(17);
        assertThat(observed.outcome().runtimeResult().usage().outputTokens()).isEqualTo(3);
        assertThat(observed.physicalDecisionCost()).isEqualByComparingTo("0.02");
    }

    @Test
    void shortSessionStillUsesOneTaskCallAndItsOriginalUsage() {
        Observation observed = run(false, RunLimits.builder().maxProviderTurns(1).maxInputTokens(10).build());

        assertThat(observed.outcome().runtimeResult().termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(observed.requests()).hasSize(1);
        assertThat(observed.logicalRequests()).hasSize(1);
        assertThat(observed.logicalRequests().get(0).options())
                .doesNotContainKey(ProductProviderTelemetryModel.PURPOSE_OPTION);
        assertThat(observed.checkpoint()).isEmpty();
        assertThat(observed.outcome().runtimeResult().usage().inputTokens()).isEqualTo(5);
        assertThat(observed.outcome().runtimeResult().usage().outputTokens()).isEqualTo(2);
        assertThat(observed.outcome().runtimeResult().usage().cost()).isEqualByComparingTo("0.03");
        assertThat(observed.physicalDecisionCost()).isEqualByComparingTo("0.03");
    }

    @Test
    void automaticSummaryPublishesCompleteOriginalCallUsageBeforeTheTerminalEvent() {
        Observation observed = run(true, RunLimits.defaults());
        List<AgentEvent> usage = usageEvents(observed);

        assertThat(usage).hasSize(2);
        assertThat(usage).allSatisfy(event -> {
            assertThat(event.runId()).isEqualTo(observed.outcome().runtimeResult().runId());
            assertThat(event.turnId()).isPresent();
            assertThat(event.attributes()).containsEntry("inputTokensReported", "true")
                    .containsEntry("outputTokensReported", "true")
                    .containsEntry("modelCallStarted", "true");
        });
        assertThat(usage.stream().mapToLong(event -> Long.parseLong(event.attributes().get("inputTokens"))).sum())
                .isEqualTo(observed.outcome().runtimeResult().usage().inputTokens()).isEqualTo(22);
        assertThat(usage.stream().mapToLong(event -> Long.parseLong(event.attributes().get("outputTokens"))).sum())
                .isEqualTo(observed.outcome().runtimeResult().usage().outputTokens()).isEqualTo(5);
        AgentEvent terminal = observed.events().get(observed.events().size() - 1);
        assertThat(terminal.code()).isEqualTo(AgentEventCodes.RUN_COMPLETED);
        assertThat(terminal.attributes()).containsEntry("eventProjectionComplete", "true");
        assertThat(usage).allSatisfy(event -> assertThat(event.sequence()).isLessThan(terminal.sequence()));
        assertThat(observed.events().stream().filter(event -> event.code().equals(AgentEventCodes.MODEL_RESPONSE_OBSERVED)))
                .hasSize(1);
    }

    @Test
    void overBudgetSummaryStillPublishesObservedUsageBeforeTheFailureEvent() {
        Observation observed = run(true, RunLimits.builder().maxInputTokens(10).build());
        assertThat(usageEvents(observed)).singleElement().satisfies(event -> {
            assertThat(event.attributes()).containsEntry("inputTokens", "17")
                    .containsEntry("outputTokens", "3")
                    .containsEntry("inputTokensReported", "true")
                    .containsEntry("outputTokensReported", "true");
            assertThat(event.sequence()).isLessThan(observed.events().get(observed.events().size() - 1).sequence());
        });
        assertThat(observed.events().get(observed.events().size() - 1).code()).isEqualTo(AgentEventCodes.RUN_FAILED);
        assertThat(observed.events()).noneMatch(event -> event.code().equals(AgentEventCodes.MODEL_RESPONSE_OBSERVED));
    }

    private static List<AgentEvent> usageEvents(Observation observed) {
        return observed.events().stream().filter(event -> event.code().value().equals("model.usage-observed")).toList();
    }

    private Observation run(boolean longHistory, RunLimits limits) {
        Path sessions = runtimeRoot.resolve("sessions");
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-pro",
                "DEEPSEEK_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", sessions.toString()), workspace);
        SessionId sessionId = SessionId.of("summary-budget-session");
        ProductSessionStore seeded = new ProductSessionStore(sessions, workspace, configuration.modelProfile());
        seeded.prepare(sessionId);
        if (longHistory) {
            seedLongHistory(seeded, sessionId);
        }

        ScriptedModel script = new ScriptedModel("product-summary-budget-fixture");
        if (longHistory) {
            script.enqueue(response("summary",
                    "## Goal\nContinue the same task.\n## Verified\nPrior checks are recorded.\n"
                            + "## Next\nHandle the latest request.",
                    17, 3, "0.02"));
        }
        script.enqueue(response("task", "Continued in the same task", 5, 2, "0.03"));
        List<ModelCallContext> contexts = new CopyOnWriteArrayList<>();
        AgentModel raw = new AgentModel() {
            @Override
            public String id() {
                return script.id();
            }

            @Override
            public ModelCapabilities capabilities() {
                return script.capabilities();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                contexts.add(context);
                return script.generate(request, context, sink);
            }
        };
        Clock clock = Clock.systemUTC();
        InMemoryModelAttemptStore attempts = new InMemoryModelAttemptStore(clock);
        ModelAttemptPolicy policy = new ModelAttemptPolicy("product-summary-budget",
                ModelAttemptPolicy.CostMode.STRICT, true, Duration.ofSeconds(5), 1, Set.of());
        // Record the logical envelope before physical telemetry removes the Product-only purpose option.
        List<ModelRequest> logicalRequests = new CopyOnWriteArrayList<>();
        AccountedAgentModel accounted = new AccountedAgentModel(raw, attempts, policy,
                request -> {
                    logicalRequests.add(request);
                    return new ModelAttemptCost(BigDecimal.ONE, true);
                }, clock);
        LongoCodeProductHost host = new LongoCodeProductHost(configuration,
                selected -> ProductModelHandle.owned(accounted, instrument -> {
                    var assembled = accounted.decorateProvider(instrument);
                    return new ProductModelHandle.Invocation(assembled, Optional.of(assembled));
                }, ProductProviderUsageNormalizer.totalsOnly(),
                        ProductModelFactory.builtInCapabilityProfile(selected), Optional.empty(), () -> {}),
                ProductModelFactory::builtInCapabilityProfile, Optional.empty());
        CodeRunOutcome outcome;
        CompletableFuture<List<AgentEvent>> events = new CompletableFuture<>();
        try (CodeTask task = host.open(CodeTaskRequest.normal(
                ProductConversationCompactionBudgetTest::rejectApproval, sessionId))) {
            var running = task.start(AgentRequest.text("Continue after context pressure")
                    .withLimits(limits.toBuilder().maxDuration(Duration.ofSeconds(30)).build()));
            running.events().subscribe(new Flow.Subscriber<>() {
                private final List<AgentEvent> collected = new ArrayList<>();
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(AgentEvent event) { collected.add(event); }
                @Override public void onError(Throwable failure) { events.completeExceptionally(failure); }
                @Override public void onComplete() { events.complete(List.copyOf(collected)); }
            });
            outcome = running.await();
        }
        return new Observation(outcome, script.requests(), List.copyOf(logicalRequests), List.copyOf(contexts),
                seeded.conversationCompaction(sessionId),
                attempts.usage(outcome.runtimeResult().runId().value()).decisionCost(),
                events.orTimeout(5, TimeUnit.SECONDS).join());
    }

    private static void seedLongHistory(ProductSessionStore store, SessionId sessionId) {
        List<SessionEntry> history = new ArrayList<>();
        for (int turn = 0; turn < 8; turn++) {
            RunId run = RunId.of("seed-run-" + turn);
            history.add(new SessionEntry(history.size() + 1L, run,
                    AgentMessage.user(MessageId.of("seed-user-" + turn),
                            "Earlier request " + turn + ": " + "修".repeat(50_000)),
                    Instant.parse("2026-08-28T00:00:00Z").plusSeconds(turn * 2L), Map.of()));
            history.add(new SessionEntry(history.size() + 1L, run,
                    AgentMessage.assistant(MessageId.of("seed-answer-" + turn),
                            "Earlier result " + turn + ": " + "证".repeat(50_000), List.of()),
                    Instant.parse("2026-08-28T00:00:01Z").plusSeconds(turn * 2L), Map.of()));
        }
        store.append(sessionId, 0, history).toCompletableFuture().join();
    }

    private static ModelResponse response(String id, String text, long input, long output, String cost) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(id), text, List.of()), Optional.empty(),
                ModelResponseStatus.COMPLETE, "stop",
                new ModelUsage(input, output, new BigDecimal(cost), true, true, true), Map.of());
    }

    private static CompletableFuture<ApprovalDecision> rejectApproval(ApprovalRequest ignored) {
        return CompletableFuture.completedFuture(new ApprovalDecision(
                ApprovalDecision.Outcome.REJECTED, "test", "No effect expected", Instant.now()));
    }

    private record Observation(CodeRunOutcome outcome, List<ModelRequest> requests, List<ModelRequest> logicalRequests,
            List<ModelCallContext> contexts, Optional<ProductConversationCompactionState> checkpoint,
            BigDecimal physicalDecisionCost, List<AgentEvent> events) {}
}
