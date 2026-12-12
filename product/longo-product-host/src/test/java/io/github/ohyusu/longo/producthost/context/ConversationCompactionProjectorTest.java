package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.core.model.InMemoryModelAttemptStore;
import io.github.ohyusu.longo.core.model.ModelAttemptBudgetException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.session.ProductConversationCompactionState;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetryModel;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ConversationCompactionProjectorTest {
    @Test
    void auxiliaryCompactionUsesTheSameRunBudgetBeforeProviderDispatch() {
        var ledger = new InMemoryModelAttemptStore(Clock.systemUTC());
        var policy = new ModelAttemptPolicy("compaction-budget",
                ModelAttemptPolicy.CostMode.STRICT, true,
                Duration.ofSeconds(5), 1, Set.of());
        ledger.reserve(
                new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity("r"
                                + "un", "prior", 1), "a".repeat(64), policy,
                        new ModelAttemptCost(new BigDecimal("0.4"),
                                true), new BigDecimal("0.5"), Instant.now().plusSeconds(5)));
        var raw = new ScriptedModel("no-budget-for-summary");
        var model = new AccountedAgentModel(raw, ledger, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.2"),
                        true), Clock.systemUTC());
        var projector = new ConversationCompactionProjector(1_000, 500, 200, model, RevisionedProjectionStateStore.inMemory(
                ProductConversationCompactionState::revision), ignored -> {});
        var canonical = transcript(8, 320);
        var context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60))
            .conversation(canonical)
            .runLimits(RunLimits.builder().maxCost(new BigDecimal("0.5")).build())
            .build();
        assertThatThrownBy(() -> projector.project(canonical, context).toCompletableFuture().join())
            .hasRootCauseInstanceOf(ModelAttemptBudgetException.class);
        assertThat(raw.requests()).isEmpty();
        assertThat(ledger.usage("run").decisionCost()).isEqualByComparingTo("0.4");
    }

    @Test
    void capsRecentHistoryBelowTheCompactionTarget() {
        assertThat(ConversationCompactionProjector.autoRetainRecent(1_000_000, 131_072)).isEqualTo(160_000);
        assertThat(ConversationCompactionProjector.autoRetainRecent(256_000, 131_072)).isEqualTo(37_463);
    }

    @Test
    void keepsUncertainToolCallsAndTheirResultsAcrossSummaryAndReload() {
        List<AgentMessage> canonical = new ArrayList<>(transcript(8, 320));
        var id = ToolCallId.of("call-unknown");
        var call = AgentMessage.assistant(MessageId.of("uncertain-call"), "",
                List.of(new ToolCall(id, "test_probe", "{}")));
        var result = AgentMessage.tool(MessageId.of("uncertain-result"), id, "Cleanup is UNKNOWN",
                new ToolResultFact("test_probe", ToolResult.Outcome.UNKNOWN, ToolResult.Disposition.STOP,
                        "probe.outcome-unknown"), Map.of());
        canonical.addAll(2, List.of(call, result));
        ScriptedModel model = new ScriptedModel("summary-model").enqueue(ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("summary-response"), "Continue the task.", List.of())));
        var store = RevisionedProjectionStateStore.<ProductConversationCompactionState>inMemory(
                ProductConversationCompactionState::revision);
        for (int i = 0; i < 2; i++) {
            var projector = new ConversationCompactionProjector(1_300, 950, 200, model, store, receipt -> {});
            var visible = transform(projector, canonical);
            AgentTranscript.effectiveModelContext(visible);
            assertThat(visible).containsSequence(call, result);
        }
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void summarizesCompletedOldTurnsOnceAndReusesTheDurableProjectionWithoutChangingCanonicalHistory() {
        List<AgentMessage> canonical = transcript(8, 320);
        ScriptedModel model = new ScriptedModel("summary-model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("summary-response"),
                    "## Goal\nKeep the same task.\n## Verified\nOld checks passed.\n## Next\nContinue the latest edit.",
                    List.of())));
        RevisionedProjectionStateStore<ProductConversationCompactionState> store =
                RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        List<ToolResultCompactionProjector.ProjectionReceipt> receipts = new ArrayList<>();
        ConversationCompactionProjector projector =
                new ConversationCompactionProjector(1_000, 500, 200, model, store, receipts::add);

        List<AgentMessage> first = transform(projector, canonical);
        List<AgentMessage> second = transform(projector, canonical);

        AgentTranscript.effectiveModelContext(first);
        assertThat(canonical).hasSize(17);
        assertThat(model.requests())
            .singleElement()
            .satisfies(request -> {
                assertThat(request.tools()).isEmpty();
                assertThat(request.options())
                    .containsEntry(ProductProviderTelemetryModel.PURPOSE_OPTION, "conversation-compaction")
                    .containsEntry("maxTokens", 4_096);
                assertThat(request.messages().get(request.messages().size() - 1).requireTextOnly())
                    .contains("factual handoff summary")
                    .contains("Do not claim success without evidence");
            });
        assertThat(first).isEqualTo(second);
        assertThat(first)
            .filteredOn(message -> message.role() == MessageRole.CONTEXT)
            .singleElement()
            .satisfies(message -> assertThat(message.requireTextOnly())
                .contains("Longo conversation handoff")
                .contains("Old checks passed"));
        assertThat(first)
            .anyMatch(message -> message.id().value().equals("user-7"))
            .anyMatch(message -> message.id().value().equals("assistant-7"))
            .noneMatch(message -> message.id().value().equals("user-0"));
        assertThat(store.load())
            .get()
            .extracting(ProductConversationCompactionState::sourceMessageCount)
            .isEqualTo(canonical.size());
        assertThat(receipts)
            .hasSize(2)
            .allMatch(receipt -> receipt.status().equals("APPLIED"));
    }

    @Test
    void legacySummaryStillRequiresItsOriginalSystemIdAndUpgradePreservesSourceChecks() {
        List<AgentMessage> original = transcript(8, 320);
        var store = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        var legacy = new ProductConversationCompactionState(1, 1, original.size(),
                ToolResultCompactionProjector.conversationSha256(original), List.of("user-0", "assistant-0"),
                "Legacy handoff", 1500, 900);
        assertThat(store.compareAndSet(0, legacy)).isTrue();
        var noPressure = new ConversationCompactionProjector(20_000, 10_000, 200,
                new ScriptedModel("must-not-summarize"), store, ignored -> {});
        assertThat(transform(noPressure, original)).anyMatch(message -> message.requireTextOnly().equals("Legacy handoff"));
        var resumed = new ArrayList<>(original);
        resumed.set(0, AgentMessage.system(MessageId.of("new-run-system"), original.get(0).requireTextOnly()));
        assertThat(transform(noPressure, resumed)).isEqualTo(resumed);
        assertThat(store.load()).contains(legacy);

        var model = new ScriptedModel("upgrade").enqueue(ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("summary"), "Keep the original goal.", List.of())));
        transform(new ConversationCompactionProjector(1_000, 500, 200, model, store, ignored -> {}), resumed);
        ProductConversationCompactionState upgraded = store.load().orElseThrow();
        assertThat(upgraded.formatVersion()).isEqualTo(ProductConversationCompactionState.CURRENT_FORMAT_VERSION);
        assertThat(upgraded.revision()).isEqualTo(2);
        assertThat(transform(noPressure, original)).anyMatch(message -> message.role() == MessageRole.CONTEXT);

        resumed.set(0, AgentMessage.builder(MessageId.of("new-run-system"), MessageRole.SYSTEM)
                .content(original.get(0).content()).metadata(Map.of("policy", "changed")).build());
        assertThat(transform(noPressure, resumed)).isEqualTo(resumed);
        resumed.set(0, original.get(0));
        resumed.set(1, AgentMessage.user(MessageId.of("other-user"), original.get(1).requireTextOnly()));
        assertThat(transform(noPressure, resumed)).isEqualTo(resumed);
    }

    @Test
    void providerCalibratedPressureControlsWhetherAutomaticSummarySpendIsJustified() {
        List<AgentMessage> canonical = transcript(8, 320);
        ScriptedModel skippedModel = new ScriptedModel("skipped-summary");
        ConversationCompactionProjector skipped = new ConversationCompactionProjector(1_000, 500, 200, skippedModel,
                RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision), ignored -> {},
                ignored -> 900);

        assertThat(transform(skipped, canonical)).isSameAs(canonical);
        assertThat(skippedModel.requests()).isEmpty();

        ScriptedModel requiredModel = new ScriptedModel("required-summary")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("summary-response"),
                    "## Goal\nKeep the same task.\n## Next\nContinue.", List.of())));
        ConversationCompactionProjector required = new ConversationCompactionProjector(1_000, 500, 200, requiredModel,
                RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision), ignored -> {},
                messages -> messages == canonical
                ? 1_100
                : ToolResultCompactionProjector.estimatedProviderTokens(messages));

        assertThat(transform(required, canonical)).isNotSameAs(canonical);
        assertThat(requiredModel.requests()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(value = ModelResponseStatus.class, names = {"UNKNOWN", "INCOMPLETE"})
    void surfacesUnfinishedSummaryWithoutRetryingOrPublishingPartialState(ModelResponseStatus status) {
        List<AgentMessage> canonical = transcript(8, 320);
        ScriptedModel model = new ScriptedModel("unfinished-summary")
            .enqueue(
                    new ModelResponse(AgentMessage.assistant(MessageId.of("unfinished-response"), "partial", List.of()),
                            Optional.empty(), status, "provider-status", ModelUsage.unreported(),
                            Map.of()));
        RevisionedProjectionStateStore<ProductConversationCompactionState> store =
                RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        ConversationCompactionProjector projector =
                new ConversationCompactionProjector(1_000, 500, 200, model, store, ignored -> {});

        assertThatThrownBy(() -> transform(projector, canonical))
            .isInstanceOf(CompletionException.class)
            .hasRootCauseInstanceOf(ModelExecutionException.class)
            .rootCause()
            .satisfies(failure -> {
                ModelExecutionException modelFailure = (ModelExecutionException) failure;
                boolean unknown = status == ModelResponseStatus.UNKNOWN;
                assertThat(modelFailure.kind()).isEqualTo(unknown ? ModelFailureKind.UNKNOWN : ModelFailureKind.KNOWN_FAILURE);
                assertThat(modelFailure.errorCode()).isEqualTo(unknown
                        ? "product.context-compaction-unknown" : "product.context-compaction-incomplete");
            });
        assertThat(model.requests()).hasSize(1);
        assertThat(store.load()).isEmpty();
    }

    @Test
    void refusesToSplitTheOnlyActiveTurnAndDoesNotSpendACompactionCall() {
        List<AgentMessage> canonical = List.of(AgentMessage.system(MessageId.of("system"), "system"),
                AgentMessage.user(MessageId.of("only-user"), "x".repeat(8_000)));
        ScriptedModel model = new ScriptedModel("unused-summary");
        ConversationCompactionProjector projector = new ConversationCompactionProjector(1_000, 500, 200, model, RevisionedProjectionStateStore.inMemory(
                ProductConversationCompactionState::revision), ignored -> {});

        assertThatThrownBy(() -> transform(projector, canonical))
            .isInstanceOf(CompletionException.class)
            .hasRootCauseInstanceOf(ModelExecutionException.class)
            .hasMessageContaining("no completed older turn");
        assertThat(model.requests()).isEmpty();
    }

    private static List<AgentMessage> transcript(int turns, int characters) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system"));
        for (int turn = 0; turn < turns; turn++) {
            messages.add(AgentMessage.user(MessageId.of("user-" + turn),
                    "request-" + turn + '-' + "u".repeat(characters)));
            messages.add(AgentMessage.assistant(MessageId.of("assistant-" + turn),
                    "answer-" + turn + '-' + "a".repeat(characters), List.of()));
        }
        return List.copyOf(messages);
    }

    @Test
    void cancellationBeforeSummarySettlementCannotPublishAPersistedCheckpoint() {
        List<AgentMessage> canonical = transcript(8, 320);
        var pending = new CompletableFuture<ModelResponse>();
        var store = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        var receipts = new ArrayList<ToolResultCompactionProjector.ProjectionReceipt>();
        var projector = new ConversationCompactionProjector(1_000, 500, 200, model(pending), store, receipts::add);
        AtomicBoolean cancelled = new AtomicBoolean();
        var context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60))
            .conversation(canonical)
            .cancellationToken(cancelled::get)
            .build();
        var result = projector.project(canonical, context).toCompletableFuture();
        cancelled.set(true);
        pending.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("summary"), "Keep the goal.",
                List.of())));
        assertThat(store.load()).isEmpty();
        assertThat(receipts).isEmpty();
        assertThat(result.isCompletedExceptionally()).isTrue();
    }

    private static AgentModel model(CompletableFuture<ModelResponse> response) {
        return model(response, () -> {});
    }

    private static AgentModel model(CompletableFuture<ModelResponse> response, Runnable beforeReturn) {
        return new AgentModel() {
            public String id() {
                return "summary-fixture";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                beforeReturn.run();
                return response;
            }
        };
    }

    @Test
    void closingCancelsOwnedCallsIncludingALateReturnedFuture() {
        var pending = new CompletableFuture<ModelResponse>();
        var owner = new AtomicReference<ConversationCompactionProjector>();
        var store = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        var projector = new ConversationCompactionProjector(1_000, 500, 200, model(pending, () -> owner.get().close()), store, ignored -> {});
        owner.set(projector);
        var canonical = transcript(8, 320);
        var result = projector.project(canonical, context(canonical)).toCompletableFuture();
        assertThat(pending.isCancelled()).isTrue();
        assertThat(result.isCompletedExceptionally()).isTrue();
        assertThat(store.load()).isEmpty();
    }

    @Test
    void aProviderIgnoringCancellationCannotPublishAfterItsOwnerCloses() {
        var pending = new CompletableFuture<ModelResponse>() {
            @Override
            public boolean cancel(boolean interrupt) {
                return false;
            }
        };
        var store = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        var projector = new ConversationCompactionProjector(1_000, 500, 200, model(pending), store, ignored -> {});
        var canonical = transcript(8, 320);
        var result = projector.project(canonical, context(canonical)).toCompletableFuture();
        projector.close();
        pending.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("late"), "Keep the task.",
                List.of())));
        assertThat(result.isCompletedExceptionally()).isTrue();
        assertThat(store.load()).isEmpty();
    }

    @Test
    void cancellingTheProjectionDirectlyCancelsItsOwnedProviderCall() {
        var pending = new CompletableFuture<ModelResponse>();
        var projector = new ConversationCompactionProjector(1_000, 500, 200, model(pending), RevisionedProjectionStateStore.inMemory(
                ProductConversationCompactionState::revision), ignored -> {});
        var canonical = transcript(8, 320);
        var result = projector.project(canonical, context(canonical)).toCompletableFuture();
        assertThat(result.cancel(true)).isTrue();
        assertThat(pending.isCancelled()).isTrue();
    }

    @Test
    void anExpiredOrAlreadyCancelledProjectionDoesNotSpendAModelCall() {
        var model = new ScriptedModel("unused");
        var projector = new ConversationCompactionProjector(1_000, 500, 200, model, RevisionedProjectionStateStore.inMemory(
                ProductConversationCompactionState::revision), ignored -> {});
        var canonical = transcript(8, 320);
        for (boolean cancelled : new boolean[] {true, false}) {
            var context = HarnessStepContext
                .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"),
                        cancelled ? Instant.now().plusSeconds(60) : Instant.EPOCH)
                .conversation(canonical)
                .cancellationToken(() -> cancelled)
                .build();
            assertThatThrownBy(() -> projector.project(canonical, context))
                .isInstanceOf(AgentCancellationException.class);
        }
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void elapsedDeadlineRejectsSummaryBeforeCheckpointPublication() {
        Instant start = Instant.parse("2026-09-10T00:00:00Z");
        var now = new AtomicReference<>(start);
        Clock clock = new Clock() {
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            public Clock withZone(ZoneId zone) {
                return this;
            }

            public Instant instant() {
                return now.get();
            }
        };
        var pending = new CompletableFuture<ModelResponse>();
        var store = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        var projector =
                new ConversationCompactionProjector(1_000, 500, 200, model(pending), store, ignored -> {}, clock);
        var canonical = transcript(8, 320);
        var context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), start.plusSeconds(1))
            .conversation(canonical)
            .build();
        var result = projector.project(canonical, context).toCompletableFuture();
        now.set(start.plusSeconds(1));
        pending.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("late"), "Keep the task.",
                List.of())));
        assertThat(result.isCompletedExceptionally()).isTrue();
        assertThat(store.load()).isEmpty();
    }

    private static HarnessStepContext context(List<AgentMessage> messages) {
        return HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60))
            .conversation(messages)
            .build();
    }

    private static List<AgentMessage> transform(ConversationCompactionProjector projector, List<AgentMessage> messages) {
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60))
            .sessionId(SessionId.of("session"))
            .conversation(messages)
            .runLimits(RunLimits.defaults())
            .build();
        return projector.project(messages, context).toCompletableFuture().join();
    }
}
