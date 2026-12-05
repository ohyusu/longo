package io.github.ohyusu.longo.durable;

import java.util.ArrayList;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class DurableAgentSessionBindingTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SessionId SESSION = SessionId.of("durable-session");
    private static final RunId RUN = RunId.of(UUID.randomUUID().toString());

    @Test
    void legalValidationLookingMessageIdsDoNotCollideWithInternalHistoryValidation() {
        var sessions = new InMemorySessionStore();
        List<AgentMessage> history = List.of(AgentMessage.user(MessageId.of("durable_session_history_validation"),
                        "First"), AgentMessage.user(MessageId.of("durable_history_validation_0"), "Second"),
                AgentMessage.user(MessageId.of("durable_history_validation_1"), "Third"));
        var entries = new ArrayList<SessionEntry>();
        for (int index = 0; index < history.size(); index++) {
            entries.add(new SessionEntry(index + 1L, RUN, history.get(index), NOW, Map.of()));
        }
        sessions.append(SESSION, 0, entries).toCompletableFuture().join();
        assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 10).priorMessages())
            .containsExactlyElementsOf(history);
        assertThat(new DurableAgentSessionBinding(SESSION, sessions, history.size(), history).priorMessages())
            .containsExactlyElementsOf(history);
        assertThatThrownBy(() -> new DurableAgentSessionBinding(SESSION, sessions, 2,
                List.of(history.get(0), history.get(0))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Duplicate message ID");
    }

    @Test
    void committedPrefixesProjectIdempotentlyAfterAppendAcknowledgementLoss() {
        var retained = new InMemorySessionStore();
        var prior = AgentMessage.user(MessageId.of("prior"), "Earlier");
        retained
            .append(SESSION, 0, List.of(new SessionEntry(1, RunId.of("previous"), prior, NOW, Map.of())))
            .toCompletableFuture()
            .join();
        AtomicBoolean lose = new AtomicBoolean(true);
        SessionStore unreliable = new SessionStore() {
            public CompletionStage<SessionHead> head(SessionId id) {
                return retained.head(id);
            }

            public CompletionStage<SessionPage> page(SessionCursor cursor, int limit) {
                return retained.page(cursor, limit);
            }

            public CompletionStage<SessionCommit> append(SessionId id, long version, List<SessionEntry> entries) {
                SessionCommit committed = retained.append(id, version, entries).toCompletableFuture().join();
                return lose.getAndSet(false)
                        ? CompletableFuture.failedFuture(new IllegalStateException("lost ACK"))
                        : CompletableFuture.completedFuture(committed);
            }
        };
        var binding = new DurableAgentSessionBinding(SESSION, unreliable, 1, List.of(prior));
        var input = AgentMessage.user(MessageId.of("input"), "Next");
        List<AgentMessage> transcript =
                List.of(AgentMessage.system(MessageId.of("system"), "Instructions"), prior, input);
        assertThatThrownBy(() -> binding.project(RUN, transcript, NOW)).isInstanceOf(IllegalStateException.class);
        binding.project(RUN, transcript, NOW);
        binding.project(RUN, transcript, NOW);
        assertThat(retained.head(SESSION).toCompletableFuture().join().version()).isEqualTo(2);
        assertThat(retained
            .page(SessionCursor.start(SESSION), 10)
            .toCompletableFuture()
            .join()
            .entries()
            .get(1)
            .runId())
            .isEqualTo(RUN);
        assertThatThrownBy(() -> binding.project(RunId.of(UUID.randomUUID().toString()), transcript, NOW))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("conflicts");
    }

    @Test
    void unfinishedToolBatchStaysInProcessEvidenceUntilItHasARealResult() {
        var sessions = new InMemorySessionStore();
        var binding = new DurableAgentSessionBinding(SESSION, sessions, 0, List.of());
        var system = AgentMessage.system(MessageId.of("system"), "Instructions");
        var input = AgentMessage.user(MessageId.of("input"), "Next");
        var call = new ToolCall(ToolCallId.of("question"), "ask_user", "{}");
        var intent = AgentMessage.assistant(MessageId.of("intent"), "", List.of(call));
        binding.project(RUN, List.of(system, input, intent), NOW);
        assertThat(sessions.head(SESSION).toCompletableFuture().join().version()).isEqualTo(1);
        assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 10).priorMessages()).containsExactly(input);
        var answer = AgentMessage.tool(MessageId.of("answer"), call.id(), "real answer",
                ToolResultFact.from("ask_user", ToolResult.success("real answer")), Map.of());
        binding.project(RUN, List.of(system, input, intent, answer), NOW);
        assertThat(sessions.head(SESSION).toCompletableFuture().join().version()).isEqualTo(3);
        assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 10).priorMessages())
            .containsExactly(input, intent, answer);
    }

    @Test
    void captureFollowsBoundPagesAtTheOriginalHeadWhileLaterAppendsContinue() {
        var retained = new InMemorySessionStore();
        var first = AgentMessage.user(MessageId.of("paged_first"), "One");
        var second = AgentMessage.assistant(MessageId.of("paged_second"), "Two", List.of());
        var third = AgentMessage.user(MessageId.of("paged_third"), "Three");
        retained.append(SESSION, 0, List.of(new SessionEntry(1, RUN, first, NOW, Map.of()),
                new SessionEntry(2, RUN, second, NOW, Map.of()),
                new SessionEntry(3, RUN, third, NOW, Map.of()))).toCompletableFuture().join();
        var pages = new PagedStore(retained);
        pages.afterFirst = () -> retained.append(SESSION, 3, List.of(new SessionEntry(4, RUN,
                AgentMessage.user(MessageId.of("later_append"), "Later"), NOW, Map.of()))).toCompletableFuture().join();
        var binding = DurableAgentSessionBinding.capture(SESSION, pages, 3);
        assertThat(binding.baseVersion()).isEqualTo(3);
        assertThat(binding.priorMessages()).containsExactly(first, second, third);
        assertThat(pages.cursors).containsExactly(new SessionCursor(SESSION, 3, 1),
                new SessionCursor(SESSION, 3, 2), new SessionCursor(SESSION, 3, 3));
        assertThat(retained.head(SESSION).toCompletableFuture().join().version()).isEqualTo(4);
    }

    @Test
    void boundedHistoryKeepsAToolGroupThatCrossesStorePages() {
        var retained = new InMemorySessionStore();
        var input = AgentMessage.user(MessageId.of("paged_input"), "Read");
        var call = new ToolCall(ToolCallId.of("paged_read"), "read", "{}");
        var intent = AgentMessage.assistant(MessageId.of("paged_call"), "", List.of(call));
        var result = AgentMessage.tool(MessageId.of("paged_result"), call.id(), "Original",
                ToolResultFact.from("read", ToolResult.success("Original")), Map.of());
        var answer = AgentMessage.assistant(MessageId.of("paged_answer"), "Done", List.of());
        retained.append(SESSION, 0, List.of(new SessionEntry(1, RUN, input, NOW, Map.of()),
                new SessionEntry(2, RUN, intent, NOW, Map.of()), new SessionEntry(3, RUN, result, NOW, Map.of()),
                new SessionEntry(4, RUN, answer, NOW, Map.of()))).toCompletableFuture().join();
        var pages = new PagedStore(retained);
        assertThat(DurableAgentSessionBinding.capture(SESSION, pages, 3).priorMessages())
                .containsExactly(intent, result, answer);
        assertThat(pages.cursors).hasSize(3);
    }

    @Test
    void projectionReconcilesAllOriginalPagesBeforeDeclaringThePrefixComplete() {
        var retained = new InMemorySessionStore();
        var prior = AgentMessage.user(MessageId.of("paged_prior"), "Earlier");
        var input = AgentMessage.user(MessageId.of("paged_input"), "Next");
        var answer = AgentMessage.assistant(MessageId.of("paged_answer"), "Done", List.of());
        retained.append(SESSION, 0, List.of(new SessionEntry(1, RunId.of("previous"), prior, NOW, Map.of()),
                new SessionEntry(2, RUN, input, NOW, Map.of()),
                new SessionEntry(3, RUN, answer, NOW, Map.of()))).toCompletableFuture().join();
        var pages = new PagedStore(retained);
        var binding = new DurableAgentSessionBinding(SESSION, pages, 1, List.of(prior));
        binding.project(RUN, List.of(AgentMessage.system(MessageId.of("system"), "Instructions"), prior, input, answer), NOW);
        assertThat(pages.cursors).containsExactly(new SessionCursor(SESSION, 3, 2), new SessionCursor(SESSION, 3, 3));
        assertThat(pages.appends).isZero();
        assertThat(retained.head(SESSION).toCompletableFuture().join().version()).isEqualTo(3);
    }

    @Test
    void conflictingLaterProjectionPageNeverAuthorizesAnotherAppend() {
        var retained = new InMemorySessionStore();
        var prior = AgentMessage.user(MessageId.of("paged_prior"), "Earlier");
        var input = AgentMessage.user(MessageId.of("paged_input"), "Next");
        var original = AgentMessage.assistant(MessageId.of("paged_answer"), "Original", List.of());
        var changed = AgentMessage.assistant(original.id(), "Changed", List.of());
        retained.append(SESSION, 0, List.of(new SessionEntry(1, RunId.of("previous"), prior, NOW, Map.of()),
                new SessionEntry(2, RUN, input, NOW, Map.of()),
                new SessionEntry(3, RUN, original, NOW, Map.of()))).toCompletableFuture().join();
        var pages = new PagedStore(retained);
        var binding = new DurableAgentSessionBinding(SESSION, pages, 1, List.of(prior));
        assertThatThrownBy(() -> binding.project(RUN,
                List.of(AgentMessage.system(MessageId.of("system"), "Instructions"), prior, input, changed), NOW))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("conflicts");
        assertThat(pages.cursors).hasSize(2);
        assertThat(pages.appends).isZero();
        assertThat(retained.head(SESSION).toCompletableFuture().join().version()).isEqualTo(3);
    }

    @Test
    void separateProjectedRunsMayReuseRawCallIdsWithoutPoisoningLargerHistoryWindows() {
        var sessions = new InMemorySessionStore();
        var first = historyGroup("first");
        var second = historyGroup("second");
        var binding = DurableAgentSessionBinding.capture(SESSION, sessions, 10);
        binding.project(RunId.of("first_run"), historyTranscript(binding, first, "first_system"), NOW);
        var later = DurableAgentSessionBinding.capture(SESSION, sessions, 1);
        assertThat(later.priorMessages()).containsExactly(first.get(3));
        later.project(RunId.of("second_run"), historyTranscript(later, second, "second_system"), NOW);
        var original = sessions.page(SessionCursor.start(SESSION), 10).toCompletableFuture().join().entries();
        var maximal = new ArrayList<>(List.of(first.get(3)));
        maximal.addAll(second);
        for (int budget : List.of(5, 8, 10)) {
            assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, budget).priorMessages())
                    .containsExactlyElementsOf(maximal);
        }
        assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 4).priorMessages())
                .containsExactlyElementsOf(second);
        assertThat(sessions.page(SessionCursor.start(SESSION), 10).toCompletableFuture().join().entries())
                .containsExactlyElementsOf(original).hasSize(8);
    }

    @Test
    void sameDeclaringRunCannotHideRepeatedCallIdsBehindSuffixSelection() {
        var sessions = new InMemorySessionStore();
        var messages = new ArrayList<>(historyGroup("first"));
        messages.addAll(historyGroup("second"));
        var entries = new ArrayList<SessionEntry>();
        for (int index = 0; index < messages.size(); index++) {
            entries.add(new SessionEntry(index + 1L, RUN, messages.get(index), NOW, Map.of()));
        }
        sessions.append(SESSION, 0, entries).toCompletableFuture().join();
        assertThatThrownBy(() -> DurableAgentSessionBinding.capture(SESSION, sessions, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("call ID");
    }

    @Test
    void recoveryToolCommittedByAnotherRunStillClosesItsOriginalDeclaration() {
        var sessions = new InMemorySessionStore();
        var first = historyGroup("first");
        var later = historyGroup("later");
        var original = RunId.of("original_run");
        var recovery = RunId.of("recovery_run");
        var next = RunId.of("next_run");
        var unknown = ToolResult.unknown("TOOL_OUTCOME_UNKNOWN", "Original dispatch outcome unknown");
        var repaired = AgentMessage.tool(MessageId.of("repaired"), first.get(1).toolCalls().get(0).id(),
                unknown.payload(), ToolResultFact.from("read", unknown), Map.of());
        var entries = new ArrayList<>(List.of(new SessionEntry(1, original, first.get(0), NOW, Map.of()),
                new SessionEntry(2, original, first.get(1), NOW, Map.of()),
                new SessionEntry(3, recovery, repaired, NOW, Map.of("causalBoundary", "recovery-interrupted"))));
        for (int index = 0; index < later.size(); index++) {
            entries.add(new SessionEntry(index + 4L, next, later.get(index), NOW, Map.of()));
        }
        sessions.append(SESSION, 0, entries).toCompletableFuture().join();
        assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 10).priorMessages())
                .containsExactlyElementsOf(later);
        assertThat(sessions.page(SessionCursor.start(SESSION), 10).toCompletableFuture().join().entries().get(2))
                .isEqualTo(entries.get(2));
    }

    @Test
    void leadingToolMayBeRemovedOnlyWhenTheReadReallyStartsInsideABoundedTail() {
        var sessions = new InMemorySessionStore();
        var group = historyGroup("valid");
        var binding = DurableAgentSessionBinding.capture(SESSION, sessions, 10);
        binding.project(RUN, historyTranscript(binding, group, "system"), NOW);
        assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 2).priorMessages())
                .containsExactly(group.get(3));
        var malformed = new InMemorySessionStore();
        malformed.append(SESSION, 0, List.of(new SessionEntry(1, RUN, group.get(2), NOW, Map.of()),
                new SessionEntry(2, RUN, group.get(3), NOW, Map.of()))).toCompletableFuture().join();
        assertThatThrownBy(() -> DurableAgentSessionBinding.capture(SESSION, malformed, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no pending call");
    }

    @Test
    void aDiscardedPartialLeadingToolCannotHideDuplicateLoadedMessageIdentity() {
        var result = historyGroup("partial").get(2);
        var duplicate = AgentMessage.user(result.id(), "Different message with the same identity");
        SessionStore source = new SessionStore() {
            public CompletionStage<SessionHead> head(SessionId id) {
                return CompletableFuture.completedFuture(new SessionHead(id, 3));
            }
            public CompletionStage<SessionPage> page(SessionCursor cursor, int limit) {
                return CompletableFuture.completedFuture(new SessionPage(new SessionHead(SESSION, 3), cursor,
                        List.of(new SessionEntry(2, RUN, result, NOW, Map.of()),
                                new SessionEntry(3, RUN, duplicate, NOW, Map.of())), Optional.empty()));
            }
            public CompletionStage<SessionCommit> append(SessionId id, long version, List<SessionEntry> entries) {
                throw new AssertionError("History selection cannot write");
            }
        };
        assertThatThrownBy(() -> DurableAgentSessionBinding.capture(SESSION, source, 2))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate message ID");
    }

    private static List<AgentMessage> historyGroup(String prefix) {
        var call = new ToolCall(ToolCallId.of("reused_raw_id"), "read", "{}");
        return List.of(AgentMessage.user(MessageId.of(prefix + "_input"), "Read"),
                AgentMessage.assistant(MessageId.of(prefix + "_call"), "", List.of(call)),
                AgentMessage.tool(MessageId.of(prefix + "_result"), call.id(), "Original " + prefix,
                        ToolResultFact.from("read", ToolResult.success("Original " + prefix)), Map.of()),
                AgentMessage.assistant(MessageId.of(prefix + "_final"), "Done " + prefix, List.of()));
    }

    private static List<AgentMessage> historyTranscript(DurableAgentSessionBinding binding,
            List<AgentMessage> delta, String systemId) {
        var transcript = new ArrayList<>(List.of(AgentMessage.system(MessageId.of(systemId), "Instructions")));
        transcript.addAll(binding.priorMessages());
        transcript.addAll(delta);
        return List.copyOf(transcript);
    }

    /** A valid Store may return fewer than maxEntries and provide the next immutable cursor. */
    private static final class PagedStore implements SessionStore {
        private final InMemorySessionStore retained;
        final List<SessionCursor> cursors = new ArrayList<>();
        Runnable afterFirst = () -> {};
        int appends;
        PagedStore(InMemorySessionStore retained) { this.retained = retained; }
        public CompletionStage<SessionHead> head(SessionId id) { return retained.head(id); }
        public CompletionStage<SessionPage> page(SessionCursor cursor, int limit) {
            cursors.add(cursor);
            return retained.page(cursor, Math.min(1, limit)).thenApply(page -> {
                if (cursors.size() == 1) afterFirst.run();
                return page;
            });
        }
        public CompletionStage<SessionCommit> append(SessionId id, long version, List<SessionEntry> entries) {
            appends++;
            return retained.append(id, version, entries);
        }
    }

    @Test
    void historyBindingDigestIsStableAcrossJvmMapIterationOrders() throws Exception {
        String expected = HistoryDigestProbe.binding().historyDigest();
        for (int attempt = 0; attempt < 2; attempt++) {
            try (OwnedProcess owned = new OwnedProcess(new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                    System.getProperty("java.class.path"), HistoryDigestProbe.class.getName())
                    .redirectErrorStream(true)
                    .start())) {
                Process child = owned.process();
                if (!child.waitFor(15, TimeUnit.SECONDS)) {
                    throw new AssertionError("History digest child did not terminate");
                }
                assertThat(child.exitValue()).isZero();
                assertThat(new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip()).isEqualTo(
                        expected);
            }
        }
    }

    private record OwnedProcess(Process process) implements AutoCloseable {
        @Override
        public void close() throws InterruptedException {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                throw new AssertionError("History digest child did not terminate during cleanup");
            }
        }
    }

    public static final class HistoryDigestProbe {
        private static DurableAgentSessionBinding binding() {
            Map<String, String> metadata =
                    Map.of("a", "1", "b", "2", "c", "3", "d", "4", "e", "5", "f", "6", "g", "7", "h", "8", "i", "9", "j",
                            "10");
            var prior =
                    AgentMessage
                .builder(MessageId.of("prior"), MessageRole.USER)
                .text("Earlier")
                .metadata(metadata)
                .build();
            return new DurableAgentSessionBinding(SESSION, new InMemorySessionStore(), 1, List.of(prior));
        }

        public static void main(String[] arguments) {
            System.out.println(binding().historyDigest());
        }
    }

    @Test
    void restartRetainsSessionContextAndProjectsTerminalTranscriptWithoutDuplicatingHistory() {
        var sessions = new InMemorySessionStore();
        var prior = AgentMessage.user(MessageId.of("prior"), "Earlier");
        sessions
            .append(SESSION, 0, List.of(new SessionEntry(1, RunId.of("previous"), prior, NOW, Map.of())))
            .toCompletableFuture()
            .join();
        var binding = DurableAgentSessionBinding.capture(SESSION, sessions, 10);
        AtomicReference<SessionId> seen = new AtomicReference<>();
        ContextContributor context = new ContextContributor() {
            public ContributionIdentity identity() {
                return ContributionIdentity.of("session-check", "1");
            }

            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                seen.set(context.sessionId().orElseThrow());
                return CompletableFuture.completedFuture(List.of());
            }
        };
        var model = new ScriptedModel("session-model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "Done", List.of())));
        var agent = Agent.builder().id("session-agent").version("1").instructions("Answer").model(model).build();
        var deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(CLOCK).contextContributor(context).build(), "a".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "b".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)), binding);
        var evidence = new TestEvidenceStore();
        var first = new DurableAgentProcessActions(digest -> Optional.of(deployment), evidence, CLOCK);
        var request = AgentRequest.text("Next");
        var initial = first.initial(DurableAgentProcess.initialFrame(deployment, request, RUN, NOW));
        first.projectSession(initial);
        var restarted = new DurableAgentProcessActions(digest -> Optional.of(deployment), evidence, CLOCK);
        var provider = restarted.materialize(initial, "session-step");
        assertThat(seen.get()).isEqualTo(SESSION);
        var done = restarted.provider(provider, "session-provider");
        assertThat(done.done()).isTrue();
        restarted.finish(done);
        restarted.finish(done);
        var entries = sessions.page(SessionCursor.start(SESSION), 10).toCompletableFuture().join().entries();
        assertThat(entries).hasSize(3);
        assertThat(entries.get(0).runId()).isEqualTo(RunId.of("previous"));
        assertThat(entries.subList(1, 3)).allSatisfy(entry -> assertThat(entry.runId()).isEqualTo(RUN));
        assertThat(DurableAgentStateCodec
            .decode(restarted.frame(done).agentState(), request.limits())
            .messages()
            .subList(1, 4))
            .extracting(AgentMessage::id)
            .containsExactly(prior.id(), request.messages().get(0).id(), MessageId.of("answer"));
    }
}
