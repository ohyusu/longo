package io.github.ohyusu.longo.producthost.context;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.session.ProductToolExchangeCheckpointState;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ToolExchangeCheckpointProjectorTest {
    @Test
    @Timeout(10)
    void checkpointsTenThousandSettledExchangesWithoutQuadraticHistoryRescans() {
        List<AgentMessage> canonical = transcript(10_000, 64, true);
        ToolExchangeCheckpointProjector projector = new ToolExchangeCheckpointProjector(20_000, 10_000L);

        List<AgentMessage> effective = transform(projector, canonical, ModelUsage.unreported(), RunLimits.defaults(), 1);

        AgentTranscript.effectiveModelContext(effective);
        assertThat(effective)
            .filteredOn(message -> message.role() == MessageRole.CONTEXT)
            .singleElement()
            .satisfies(message -> assertThat(message.requireTextOnly())
                .contains("Dropped exchanges: 9956.")
                .contains("other=9860"));
        assertThat(ToolResultCompactionProjector.estimatedProviderTokens(effective)).isLessThanOrEqualTo(10_000);
        assertThat(effective)
            .anyMatch(message -> message.id().value().equals("assistant-9999"))
            .anyMatch(message -> message.id().value().equals("tool-9999-0"));
    }

    @Test
    void dropsOnlyOldCompleteExchangesAndRetainsProtocolValidRecentTail() {
        List<AgentMessage> canonical = transcript(12, 4_000);
        ToolExchangeCheckpointProjector projector = new ToolExchangeCheckpointProjector(14_000, 8_000L);

        List<AgentMessage> effective = transform(projector, canonical, ModelUsage.unreported(), RunLimits.defaults(), 1);

        AgentTranscript.effectiveModelContext(effective);
        assertThat(effective)
            .filteredOn(message -> message.role() == MessageRole.CONTEXT)
            .singleElement()
            .satisfies(message -> assertThat(message.requireTextOnly())
                .contains("deterministic history checkpoint")
                .contains("id=call-3")
                .contains("path=src/File3.java")
                .contains("canonical Session remains exact"));
        assertThat(effective)
            .noneMatch(message -> message.id().value().equals("assistant-0"))
            .noneMatch(message -> message.id().value().equals("tool-0-0"));
        assertThat(effective)
            .anyMatch(message -> message.id().value().equals("assistant-4"))
            .anyMatch(message -> message.id().value().equals("tool-4-0"))
            .anyMatch(message -> message.id().value().equals("user"))
            .anyMatch(message -> message.id().value().equals("assistant-note"));
        assertThat(canonical).hasSize(27);
        assertThat(canonical.get(3).providerContinuation()).isPresent();
    }

    @Test
    void preservesEveryCallResultPairInMultiCallBatches() {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system"));
        messages.add(AgentMessage.user(MessageId.of("user"), "change code"));
        appendExchange(messages, 0, 2, 5_000);
        for (int index = 1; index < 12; index++) {
            appendExchange(messages, index, 1, 2_000);
        }

        List<AgentMessage> effective = transform(new ToolExchangeCheckpointProjector(12_000, 7_000L),
                List.copyOf(messages), ModelUsage.unreported(), RunLimits.defaults(), 1);

        AgentTranscript.effectiveModelContext(effective);
        assertThat(effective)
            .noneMatch(message -> message.id().value().equals("assistant-0"))
            .noneMatch(message -> message.id().value().equals("tool-0-0"))
            .noneMatch(message -> message.id().value().equals("tool-0-1"));
        assertThat(effective
            .stream()
            .filter(message -> message.role() == MessageRole.TOOL)
            .count()).isEqualTo(8);
    }

    @Test
    void cumulativeBudgetCanCheckpointBeforeTheModelContextWatermark() {
        List<AgentMessage> canonical = transcript(12, 1_500);
        RunLimits limits = RunLimits.builder().maxInputTokens(50_000).maxProviderTurns(16).build();

        List<AgentMessage> effective = transform(new ToolExchangeCheckpointProjector(100_000, 75_000L), canonical,
                ModelUsage.tokens(48_000, 1_000), limits, 8);

        assertThat(ToolResultCompactionProjector.estimatedProviderTokens(canonical)).isLessThan(100_000);
        assertThat(effective)
            .filteredOn(message -> message.role() == MessageRole.CONTEXT)
            .hasSize(1);
        assertThat(effective.size()).isLessThan(canonical.size());
    }

    @Test
    void elevatedTurnPressureCheckpointsAtTheDynamicTargetInsteadOfWaitingForTheHighWatermark() {
        List<AgentMessage> canonical = transcript(12, 8_000);
        ToolExchangeCheckpointProjector projector = new ToolExchangeCheckpointProjector(50_000L, 30_000L);
        RunLimits limits = RunLimits.builder().maxProviderTurns(32).build();

        List<AgentMessage> beforePressure = transform(projector, canonical, ModelUsage.unreported(), limits, 15);
        List<AgentMessage> underPressure = transform(projector, canonical, ModelUsage.unreported(), limits, 16);

        assertThat(ToolResultCompactionProjector.estimatedProviderTokens(canonical)).isBetween(30_001L, 50_000L);
        assertThat(beforePressure).isSameAs(canonical);
        assertThat(underPressure)
            .filteredOn(message -> message.role() == MessageRole.CONTEXT)
            .hasSize(1);
        assertThat(projector.mayProject(canonical, context(canonical, ModelUsage.unreported(), limits, 16))).isTrue();
    }

    @Test
    void conservativelyAdvertisesExactRecoveryOnTheFirstElevatedTurn() {
        List<AgentMessage> canonical = transcript(10, 100);
        ToolExchangeCheckpointProjector projector = new ToolExchangeCheckpointProjector(50_000L, 30_000L);
        RunLimits limits = RunLimits.builder().maxProviderTurns(32).build();
        HarnessStepContext context = context(canonical, ModelUsage.unreported(), limits, 16);

        assertThat(projector.project(canonical, context).toCompletableFuture().join()).isSameAs(canonical);
        assertThat(projector.mayProject(canonical, context)).isTrue();
    }

    @Test
    void leavesConversationIdentityUntouchedWithoutPressure() {
        List<AgentMessage> canonical = transcript(10, 100);

        List<AgentMessage> effective = transform(new ToolExchangeCheckpointProjector(100_000, 75_000L), canonical,
                ModelUsage.unreported(), RunLimits.defaults(), 1);

        assertThat(effective).isSameAs(canonical);
    }

    @Test
    void reusesOneFrozenCheckpointAndAppendsTheExactCanonicalTail() {
        List<AgentMessage> canonical = transcript(12, 4_000);
        RevisionedProjectionStateStore<ProductToolExchangeCheckpointState> stateStore =
                RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        ToolExchangeCheckpointProjector projector = new ToolExchangeCheckpointProjector(14_000, 8_000L, stateStore);

        List<AgentMessage> first = transform(projector, canonical, ModelUsage.unreported(), RunLimits.defaults(), 1);
        ProductToolExchangeCheckpointState firstState = stateStore.load().orElseThrow();
        AgentMessage firstCheckpoint = checkpoint(first);
        List<AgentMessage> expanded = new ArrayList<>(canonical);
        expanded.add(AgentMessage.user(MessageId.of("follow-up"), "verify the retained change"));
        expanded.add(AgentMessage.assistant(MessageId.of("follow-up-answer"), "verification passed", List.of()));

        List<AgentMessage> second =
                transform(projector, List.copyOf(expanded), ModelUsage.unreported(), RunLimits.defaults(), 2);

        AgentTranscript.effectiveModelContext(second);
        assertThat(checkpoint(second)).isEqualTo(firstCheckpoint);
        assertThat(stateStore.load().orElseThrow()).isEqualTo(firstState);
        assertThat(second.subList(second.size() - 2, second.size()))
            .containsExactly(expanded.get(expanded.size() - 2), expanded.get(expanded.size() - 1));
    }

    @Test
    void rejectsAStoredCheckpointWhenAnyCanonicalPrefixFactChanges() {
        List<AgentMessage> canonical = transcript(12, 4_000);
        RevisionedProjectionStateStore<ProductToolExchangeCheckpointState> stateStore =
                RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        ToolExchangeCheckpointProjector projector = new ToolExchangeCheckpointProjector(14_000, 8_000L, stateStore);
        transform(projector, canonical, ModelUsage.unreported(), RunLimits.defaults(), 1);
        ProductToolExchangeCheckpointState stored = stateStore.load().orElseThrow();
        List<AgentMessage> changed = new ArrayList<>(canonical);
        changed.set(1, AgentMessage.user(MessageId.of("user"), "a different canonical request"));
        ToolExchangeCheckpointProjector noPressure =
                new ToolExchangeCheckpointProjector(1_000_000, 750_000L, stateStore);

        List<AgentMessage> effective =
                transform(noPressure, List.copyOf(changed), ModelUsage.unreported(), RunLimits.defaults(), 2);

        assertThat(effective).containsExactlyElementsOf(changed);
        assertThat(effective)
            .noneMatch(message -> message.metadata().get("context.kind") != null
                    && message.metadata().get("context.kind").equals("tool-exchange-checkpoint"));
        assertThat(stateStore.load()).contains(stored);
    }

    @Test
    void retainsUnknownExchangeBeyondTheCheckpointDetailLimitInProviderMaterialization() {
        List<AgentMessage> canonical = historyWithUnknownExchange();
        ToolExchangeCheckpointProjector projector = new ToolExchangeCheckpointProjector(20_000L, 10_000L);

        List<AgentMessage> effective = materialize(projector, canonical);

        AgentTranscript.effectiveModelContext(effective);
        assertThat(Integer.parseInt(checkpoint(effective).metadata().get("context.omitted-messages")))
            .isGreaterThan(64 * 2);
        assertThat(effective)
            .noneMatch(message -> message.id().value().equals("assistant-1"))
            .noneMatch(message -> message.id().value().equals("tool-1-0"));
        assertThat(effective).contains(canonical.get(3), canonical.get(4));
        assertThat(effective)
            .filteredOn(message -> message.inResponseTo().map(ToolCallId::value).orElse("").equals("call-unknown"))
            .singleElement()
            .satisfies(message -> assertThat(message.toolResult().orElseThrow().outcome())
                .isEqualTo(ToolResult.Outcome.UNKNOWN));
    }

    @Test
    void rebuildsSavedCheckpointThatOmittedAnUnknownExchangeBeforeProviderMaterialization() {
        List<AgentMessage> canonical = historyWithUnknownExchange();
        var generated = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        materialize(new ToolExchangeCheckpointProjector(20_000L, 10_000L, generated), canonical);
        ProductToolExchangeCheckpointState checkpoint = generated.load().orElseThrow();
        // A previously published checkpoint can have a valid canonical digest while
        // omitting UNKNOWN. Retain its real source identity and older summary.
        LinkedHashSet<String> olderOmissions = new LinkedHashSet<>(checkpoint.omittedMessageIds());
        olderOmissions.add(canonical.get(3).id().value());
        olderOmissions.add(canonical.get(4).id().value());
        ProductToolExchangeCheckpointState older = new ProductToolExchangeCheckpointState(
                checkpoint.formatVersion(), checkpoint.revision(), checkpoint.sourceMessageCount(),
                checkpoint.sourceSha256(), List.copyOf(olderOmissions), checkpoint.summary(),
                checkpoint.sourceTokens(), checkpoint.projectedTokens());
        var restored = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        assertThat(restored.compareAndSet(0, older)).isTrue();

        List<AgentMessage> effective =
                materialize(new ToolExchangeCheckpointProjector(20_000L, 10_000L, restored), canonical);

        AgentTranscript.effectiveModelContext(effective);
        assertThat(effective).contains(canonical.get(3), canonical.get(4));
        assertThat(effective)
            .noneMatch(message -> message.id().value().equals("assistant-1"))
            .noneMatch(message -> message.id().value().equals("tool-1-0"));
        ProductToolExchangeCheckpointState rebuilt = restored.load().orElseThrow();
        assertThat(rebuilt.revision()).isEqualTo(older.revision() + 1);
        assertThat(rebuilt.omittedMessageIds()).doesNotContain(
                canonical.get(3).id().value(), canonical.get(4).id().value());
    }

    private static List<AgentMessage> historyWithUnknownExchange() {
        List<AgentMessage> canonical = new ArrayList<>(transcript(160, 1_024));
        ToolCallId unresolved = ToolCallId.of("call-unknown");
        canonical.set(3, AgentMessage.assistant(MessageId.of("assistant-0"), "",
                List.of(new ToolCall(unresolved, "run_command", "{\"command\":\"publish-change\"}"))));
        canonical.set(4, AgentMessage.tool(MessageId.of("tool-0-0"), unresolved,
                "The external outcome and cleanup are UNKNOWN. " + "u".repeat(1_024),
                new ToolResultFact("run_command", ToolResult.Outcome.UNKNOWN, ToolResult.Disposition.STOP,
                        "command.outcome-unknown"), Map.of()));
        canonical.add(5, AgentMessage.user(MessageId.of("recovery-turn"),
                "Inspect the prior external outcome without repeating it."));
        return List.copyOf(canonical);
    }

    private static List<AgentMessage> materialize(ToolExchangeCheckpointProjector projector,
            List<AgentMessage> canonical) {
        Agent agent = Agent.builder().id("agent").instructions("system")
            .model(new ScriptedModel("provider-view")).build();
        HarnessStepContext context = HarnessStepContext
            .builder(agent.id(), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60))
            .conversation(canonical)
            .providerTurnNumber(1)
            .runLimits(RunLimits.defaults())
            .build();
        return AgentHarness.builder().contextProjector(projector).build()
            .materializeStep(agent, context).toCompletableFuture().join().effectiveConversation();
    }

    private static AgentMessage checkpoint(List<AgentMessage> messages) {
        return messages
            .stream()
            .filter(message -> "tool-exchange-checkpoint".equals(message.metadata().get("context.kind")))
            .findFirst()
            .orElseThrow();
    }

    private static List<AgentMessage> transcript(int exchanges, int payloadCharacters) {
        return transcript(exchanges, payloadCharacters, false);
    }

    private static List<AgentMessage> transcript(int exchanges, int payloadCharacters, boolean distinctToolNames) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system"));
        messages.add(AgentMessage.user(MessageId.of("user"), "change code"));
        messages.add(AgentMessage.assistant(MessageId.of("assistant-note"), "I will inspect the code", List.of()));
        for (int index = 0; index < exchanges; index++) {
            appendExchange(messages, index, 1, payloadCharacters, distinctToolNames ? "read_file_" + index : "read_file");
        }
        return List.copyOf(messages);
    }

    private static void appendExchange(List<AgentMessage> messages, int exchange, int calls, int payloadCharacters) {
        appendExchange(messages, exchange, calls, payloadCharacters, "read_file");
    }

    private static void appendExchange(List<AgentMessage> messages, int exchange, int calls, int payloadCharacters,
            String toolName) {
        List<ToolCall> batch = new ArrayList<>();
        for (int offset = 0; offset < calls; offset++) {
            ToolCallId callId = ToolCallId.of("call-" + exchange + '-' + offset);
            batch.add(new ToolCall(callId, toolName, "{\"path\":\"src/File" + exchange + ".java\"}"));
        }
        messages.add(AgentMessage.assistantWithContinuation(MessageId.of("assistant-" + exchange), "", batch,
                new ProviderContinuation("deepseek", Optional.of("deepseek-v4"), "reasoning-content/1",
                        "reasoning-" + exchange + '-' + "r".repeat(payloadCharacters))));
        for (int offset = 0; offset < calls; offset++) {
            ToolCall call = batch.get(offset);
            messages.add(AgentMessage.tool(MessageId.of("tool-" + exchange + '-' + offset), call.id(),
                    "content-" + exchange + '-' + "x".repeat(payloadCharacters),
                    new ToolResultFact(toolName, ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                    Map.of()));
        }
    }

    private static List<AgentMessage> transform(ToolExchangeCheckpointProjector projector, List<AgentMessage> messages,
            ModelUsage usage, RunLimits limits, int providerTurn) {
        HarnessStepContext context = context(messages, usage, limits, providerTurn);
        return projector.project(messages, context).toCompletableFuture().join();
    }

    private static HarnessStepContext context(List<AgentMessage> messages, ModelUsage usage, RunLimits limits,
            int providerTurn) {
        return HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.parse("2026-08-27T00:00:00Z"))
            .conversation(messages)
            .providerTurnNumber(providerTurn)
            .cumulativeUsage(usage)
            .runLimits(limits)
            .build();
    }
}
