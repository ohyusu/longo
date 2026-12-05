package io.github.ohyusu.longo.producthost.context;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.session.ProductToolExchangeCheckpointState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class ToolExchangeCheckpointIdentityTest {
    @Test
    void changedIsolatedSurrogateInAnOmittedResultInvalidatesTheStoredCheckpoint() {
        assertChangedResultInvalidates("verified-\uD800", "verified-\uD801");
    }

    @Test
    void changedAsciiResultAlsoInvalidatesTheStoredCheckpoint() {
        assertChangedResultInvalidates("verified-a", "verified-b");
    }

    @Test
    void aNewRunReusesTheCheckpointOnlyWithTheSameSystemInstructionsAndJournal() {
        var store = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        List<AgentMessage> original = history("verified");
        AgentMessage saved = checkpoint(project(68_096, original, store));
        var resumed = new ArrayList<>(original);
        resumed.set(0, AgentMessage.system(MessageId.of("next-run-system"), original.get(0).requireTextOnly()));
        resumed.add(AgentMessage.user(MessageId.of("follow-up"), "Continue checking the changes"));
        assertThat(checkpoint(project(1_000_000, resumed, store))).isEqualTo(saved);

        resumed.set(0, AgentMessage.system(MessageId.of("next-run-system"), "Different instructions"));
        assertThat(project(1_000_000, resumed, store)).isEqualTo(resumed);
    }

    @Test
    void anExactPrefixStillReusesTheCheckpointForAsciiAndIsolatedSurrogateText() {
        for (String marker : List.of("verified-a", "verified-\uD800")) {
            var store = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
            List<AgentMessage> canonical = history(marker);
            List<AgentMessage> first = project(68_096, canonical, store);
            ProductToolExchangeCheckpointState saved = store.load().orElseThrow();
            AgentMessage checkpoint = checkpoint(first);

            List<AgentMessage> reused = project(1_000_000, canonical, store);

            assertThat(saved.omittedMessageIds()).contains("tool-0");
            assertThat(checkpoint.requireTextOnly()).contains(marker);
            assertThat(reused).isEqualTo(first);
            assertThat(checkpoint(reused)).isEqualTo(checkpoint);
            assertThat(store.load()).contains(saved);
        }
    }

    @Test
    void continuationModelPresenceCannotCollideWithItsFormerSentinel() {
        for (boolean initiallyPresent : List.of(false, true)) {
            var store = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
            List<AgentMessage> canonical = withFirstModel(history("verified"),
                    initiallyPresent ? Optional.of("<absent>") : Optional.empty());
            project(68_096, canonical, store);
            ProductToolExchangeCheckpointState saved = store.load().orElseThrow();
            assertThat(saved.omittedMessageIds()).contains("assistant-0");

            List<AgentMessage> changed = withFirstModel(canonical,
                    initiallyPresent ? Optional.empty() : Optional.of("<absent>"));
            assertThat(changed.get(3).providerContinuation())
                .isNotEqualTo(canonical.get(3).providerContinuation());

            List<AgentMessage> withoutPressure = project(1_000_000, changed, store);

            assertThat(withoutPressure).isEqualTo(changed);
            assertThat(withoutPressure.stream().anyMatch(ToolExchangeCheckpointIdentityTest::isCheckpoint))
                .isFalse();
            assertThat(store.load()).contains(saved);

            project(68_096, changed, store);
            ProductToolExchangeCheckpointState rebuilt = store.load().orElseThrow();
            assertThat(rebuilt.revision()).isEqualTo(saved.revision() + 1);
            assertThat(rebuilt.sourceSha256()).isNotEqualTo(saved.sourceSha256());
        }
    }

    @Test
    void legacyV2CheckpointRemainsStoredUntilItCanBeSafelyRebuilt() {
        List<AgentMessage> canonical = history("verified");
        var currentStore = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        project(68_096, canonical, currentStore);
        ProductToolExchangeCheckpointState current = currentStore.load().orElseThrow();
        assertThat(current.sourceMessageCount()).isEqualTo(27);
        assertThat(current.omittedMessageIds()).containsExactly(
                "assistant-0", "tool-0", "assistant-1", "tool-1",
                "assistant-2", "tool-2", "assistant-3", "tool-3");
        // Captured from the previous v2 projection of the exact history above.
        String legacySourceSha256 = "f48be76762af36a8292da5eae0adf93226b82b4aac7ac9cef102ed168e48ee83";
        ProductToolExchangeCheckpointState legacy = new ProductToolExchangeCheckpointState(
                1, current.revision(), current.sourceMessageCount(), legacySourceSha256,
                current.omittedMessageIds(), current.summary(), current.sourceTokens(), current.projectedTokens());
        var legacyStore = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        assertThat(legacyStore.compareAndSet(0, legacy)).isTrue();

        List<AgentMessage> withoutPressure = project(1_000_000, canonical, legacyStore);

        assertThat(withoutPressure).isEqualTo(canonical);
        assertThat(legacyStore.load()).contains(legacy);

        List<AgentMessage> rebuilt = project(68_096, canonical, legacyStore);
        ProductToolExchangeCheckpointState next = legacyStore.load().orElseThrow();
        assertThat(next.revision()).isEqualTo(legacy.revision() + 1);
        assertThat(next.sourceSha256()).isEqualTo(current.sourceSha256()).isNotEqualTo(legacySourceSha256);
        assertThat(next.formatVersion()).isEqualTo(ProductToolExchangeCheckpointState.CURRENT_FORMAT_VERSION);
        assertThat(checkpoint(rebuilt).requireTextOnly()).isEqualTo(current.summary());
    }

    private static List<AgentMessage> withFirstModel(List<AgentMessage> canonical, Optional<String> modelId) {
        List<AgentMessage> messages = new ArrayList<>(canonical);
        messages.set(3, AgentMessage.assistantWithContinuation(MessageId.of("assistant-0"), "",
                List.of(new ToolCall(ToolCallId.of("call-0"), "run_command", "{\"path\":\"file\"}")),
                new ProviderContinuation("deepseek", modelId, "reasoning-content/1",
                        "reasoning-0-" + "r".repeat(4_000))));
        return List.copyOf(messages);
    }

    private static void assertChangedResultInvalidates(String originalMarker, String replacementMarker) {
        var store = RevisionedProjectionStateStore.inMemory(ProductToolExchangeCheckpointState::revision);
        List<AgentMessage> canonical = history(originalMarker);
        List<AgentMessage> first = project(68_096, canonical, store);
        ProductToolExchangeCheckpointState saved = store.load().orElseThrow();
        assertThat(saved.omittedMessageIds()).contains("tool-0");
        assertThat(checkpoint(first).requireTextOnly()).contains(originalMarker);

        List<AgentMessage> changed = new ArrayList<>(canonical);
        AgentMessage replacement = result(0, replacementMarker);
        changed.set(4, replacement);
        List<AgentMessage> exactChanged = List.copyOf(changed);
        assertThat(exactChanged.get(4).toolResultPayload().orElseThrow().requireTextOnly())
            .isNotEqualTo(canonical.get(4).toolResultPayload().orElseThrow().requireTextOnly());

        List<AgentMessage> withoutPressure = project(1_000_000, exactChanged, store);

        assertThat(withoutPressure.stream().anyMatch(ToolExchangeCheckpointIdentityTest::isCheckpoint))
            .as("changed canonical UTF-16 text must invalidate prior omission authority even without pressure")
            .isFalse();
        assertThat(withoutPressure.get(4)).isSameAs(replacement);
        assertThat(store.load()).contains(saved);

        List<AgentMessage> rebuilt = project(68_096, exactChanged, store);
        ProductToolExchangeCheckpointState next = store.load().orElseThrow();
        assertThat(next.revision()).isEqualTo(saved.revision() + 1);
        assertThat(next.sourceSha256()).isNotEqualTo(saved.sourceSha256());
        assertThat(checkpoint(rebuilt).requireTextOnly())
            .contains(replacementMarker)
            .doesNotContain(originalMarker);
    }

    private static List<AgentMessage> project(long window, List<AgentMessage> canonical,
            RevisionedProjectionStateStore<ProductToolExchangeCheckpointState> store) {
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.MAX)
            .conversation(canonical)
            .runLimits(RunLimits.defaults())
            .providerTurnNumber(1)
            .build();
        return new ToolExchangeCheckpointProjector(window, 4_096, store)
            .project(canonical, context).toCompletableFuture().join();
    }

    private static List<AgentMessage> history(String firstMarker) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system"));
        messages.add(AgentMessage.user(MessageId.of("user"), "Verify the changed workspace"));
        messages.add(AgentMessage.assistant(MessageId.of("note"), "Inspect the results", List.of()));
        for (int index = 0; index < 12; index++) {
            String tool = index == 0 ? "run_command" : "read_file";
            messages.add(AgentMessage.assistantWithContinuation(MessageId.of("assistant-" + index), "",
                    List.of(new ToolCall(ToolCallId.of("call-" + index), tool, "{\"path\":\"file\"}")),
                    new ProviderContinuation("deepseek", Optional.of("fixture-model"), "reasoning-content/1",
                            "reasoning-" + index + "-" + "r".repeat(4_000))));
            messages.add(result(index, index == 0 ? firstMarker : "read-" + index));
        }
        return List.copyOf(messages);
    }

    private static AgentMessage result(int index, String marker) {
        String tool = index == 0 ? "run_command" : "read_file";
        String body = marker + "-" + "x".repeat(4_000);
        return AgentMessage.tool(MessageId.of("tool-" + index), ToolCallId.of("call-" + index), body,
                ToolResultFact.from(tool, ToolResult.success(body)), Map.of());
    }

    private static AgentMessage checkpoint(List<AgentMessage> messages) {
        return messages.stream().filter(ToolExchangeCheckpointIdentityTest::isCheckpoint).findFirst().orElseThrow();
    }

    private static boolean isCheckpoint(AgentMessage message) {
        return "tool-exchange-checkpoint".equals(message.metadata().get("context.kind"));
    }
}
