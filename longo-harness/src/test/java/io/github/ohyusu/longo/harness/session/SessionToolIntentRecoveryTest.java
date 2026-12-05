package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.RunLimits;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.core.interpreter.CausalCommitException;
import io.github.ohyusu.longo.core.interpreter.ToolDispatchPlan;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SessionToolIntentRecoveryTest {
    private static final SessionId SESSION_ID = SessionId.of("tool_recovery");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-15T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void malformedSettledToolIdentityCannotBeRepairedIntoHistory() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentMessage proposal = intent(2);
        SessionCausalCommitter writer = committer(store, "interrupted");
        writer.commitToolIntent(proposal, new ToolDispatchPlan("11", "00"));
        ToolCall first = proposal.toolCalls().get(0);
        ToolResult result = ToolResult.success("completed");
        writer.commitToolResult(AgentMessage.tool(MessageId.of("wrong_tool"), first.id(),
                result.payload(), ToolResultFact.from("another_tool", result), Map.of()));
        List<SessionEntry> committed = entries(store);

        CausalCommitException failure = assertThrows(CausalCommitException.class,
                () -> committer(store, "recover").loadPrior(0, 10));

        assertAll(
                () -> assertThat(failure.reasonCode()).isEqualTo("session.invalid-transcript"),
                () -> assertThat(failure.outcomeUnknown()).isFalse(),
                () -> assertThat(entries(store)).containsExactlyElementsOf(committed),
                () -> assertThat(store.head(SESSION_ID).toCompletableFuture().join().version())
                        .isEqualTo(committed.size()));
    }

    @Test
    void invalidClosedPrefixCannotBeFollowedByRecoveryWrites() {
        InMemorySessionStore store = new InMemorySessionStore();
        RunId originalRun = RunId.of("interrupted");
        List<SessionEntry> committed = List.of(
                new SessionEntry(1, originalRun,
                        AgentMessage.system(MessageId.of("unexpected_system"), "not a Session fact"),
                        CLOCK.instant(), Map.of()),
                new SessionEntry(2, originalRun, intent(1), CLOCK.instant(),
                        Map.of("causalBoundary", "tool-intent",
                                "toolDispatchableCalls", "1", "toolParallelLinks", "0")));
        store.append(SESSION_ID, 0, committed).toCompletableFuture().join();

        CausalCommitException failure = assertThrows(CausalCommitException.class,
                () -> committer(store, "recover").loadPrior(0, 10));

        assertAll(
                () -> assertThat(failure.reasonCode()).isEqualTo("session.invalid-transcript"),
                () -> assertThat(failure.outcomeUnknown()).isFalse(),
                () -> assertThat(entries(store)).containsExactlyElementsOf(committed),
                () -> assertThat(store.head(SESSION_ID).toCompletableFuture().join().version())
                        .isEqualTo(committed.size()));
    }

    @Test
    void validatedRecoveryStillLosesToTheOriginalVersionCompare() {
        InMemorySessionStore persisted = new InMemorySessionStore();
        AgentMessage proposal = intent(1);
        committer(persisted, "interrupted").commitToolIntent(proposal, new ToolDispatchPlan("1", "0"));
        SessionEntry winner = new SessionEntry(2, RunId.of("other_recovery"),
                observed("winning_result", proposal.toolCalls().get(0)), CLOCK.instant(),
                Map.of("causalBoundary", "recovery-interrupted"));
        SessionStore racing = new SessionStore() {
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                return persisted.page(cursor, maximum);
            }
            public CompletionStage<SessionCommit> append(SessionId id, long version,
                    List<SessionEntry> repairs) {
                persisted.append(id, version, List.of(winner)).toCompletableFuture().join();
                return persisted.append(id, version, repairs);
            }
        };

        CausalCommitException failure = assertThrows(CausalCommitException.class,
                () -> committer(racing, "recover").loadPrior(10, 10));

        assertThat(failure.reasonCode()).isEqualTo("session.version-conflict");
        assertThat(failure.outcomeUnknown()).isFalse();
        assertThat(entries(persisted)).hasSize(2).last().isEqualTo(winner);
        assertThat(persisted.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(2);
    }

    @Test
    void incompleteOrInvalidDispatchEvidenceCannotInventToolOutcomes() {
        List<Map<String, String>> invalidEvidence = List.of(
                Map.of("causalBoundary", "tool-intent"),
                Map.of("causalBoundary", "tool-intent", "toolDispatchableCalls", "11"),
                Map.of("causalBoundary", "tool-intent", "toolParallelLinks", "00"),
                Map.of("causalBoundary", "tool-intent", "toolDispatchableCalls", "1x", "toolParallelLinks", "00"),
                Map.of("causalBoundary", "tool-intent", "toolDispatchableCalls", "1", "toolParallelLinks", "0"),
                Map.of("causalBoundary", "tool-intent", "toolDispatchableCalls", "11", "toolParallelLinks", "10"),
                Map.of("causalBoundary", "tool-intent", "toolDispatchableCalls", "10", "toolParallelLinks", "01"),
                Map.of("toolDispatchableCalls", "11", "toolParallelLinks", "00"),
                Map.of("causalBoundary", "input", "toolDispatchableCalls", "11", "toolParallelLinks", "00"));

        for (Map<String, String> evidence : invalidEvidence) {
            InMemorySessionStore store = new InMemorySessionStore();
            SessionEntry original = new SessionEntry(1, RunId.of("interrupted"), intent(2), CLOCK.instant(), evidence);
            store.append(SESSION_ID, 0, List.of(original)).toCompletableFuture().join();

            CausalCommitException failure = assertThrows(
                    CausalCommitException.class, () -> committer(store, "recover").loadPrior(10, 10));

            assertThat(failure.reasonCode()).as("evidence: %s", evidence).isEqualTo("session.invalid-transcript");
            assertThat(failure.outcomeUnknown()).isFalse();
            assertThat(entries(store)).containsExactly(original);
            assertThat(store.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        }
    }

    @Test
    void providerMetadataCannotSupplyRuntimeDispatchEvidence() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentMessage proposal = AgentMessage.builder(MessageId.of("proposal"), MessageRole.ASSISTANT)
                .toolCalls(intent(2).toolCalls())
                .metadata(Map.of("causalBoundary", "tool-intent",
                        "toolDispatchableCalls", "11", "toolParallelLinks", "00"))
                .build();
        SessionEntry original = new SessionEntry(1, RunId.of("interrupted"), proposal, CLOCK.instant(),
                Map.of("causalBoundary", "tool-intent"));
        store.append(SESSION_ID, 0, List.of(original)).toCompletableFuture().join();

        CausalCommitException failure = assertThrows(
                CausalCommitException.class, () -> committer(store, "recover").loadPrior(10, 10));

        assertThat(failure.reasonCode()).isEqualTo("session.invalid-transcript");
        assertThat(entries(store)).containsExactly(original);
    }

    @Test
    void recoveryClosesTheWholeUnsettledParallelGroupAndDoesNotRepeatIt() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentMessage intent = intent(3);
        SessionCausalCommitter writer = committer(store, "interrupted");
        writer.commitToolIntent(intent, new ToolDispatchPlan("111", "010"));

        CausalCommitException failure = assertThrows(
                CausalCommitException.class, () -> committer(store, "recover").loadPrior(10, 10));

        assertThat(failure.reasonCode()).isEqualTo("session.unresolved-tool-outcome");
        List<SessionEntry> journal = entries(store);
        assertThat(journal).hasSize(4);
        assertThat(journal.get(0).metadata()).containsAllEntriesOf(Map.of(
                "causalBoundary", "tool-intent", "toolDispatchableCalls", "111", "toolParallelLinks", "010"));
        assertRepair(journal.get(1), intent.toolCalls().get(0), ToolResult.Outcome.UNKNOWN, "TOOL_OUTCOME_UNKNOWN");
        assertRepair(journal.get(2), intent.toolCalls().get(1), ToolResult.Outcome.UNKNOWN, "TOOL_OUTCOME_UNKNOWN");
        assertRepair(journal.get(3), intent.toolCalls().get(2), ToolResult.Outcome.KNOWN_FAILURE, "TOOL_NOT_STARTED");

        List<AgentMessage> prior = committer(store, "inspect").loadPrior(10, 10);

        assertThat(prior).containsExactlyElementsOf(journal.stream().map(SessionEntry::message).toList());
        assertThat(entries(store)).containsExactlyElementsOf(journal);
    }

    @Test
    void durableResultsRemainUnchangedWhenTheRestOfTheirParallelGroupIsRecovered() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentMessage intent = intent(3);
        SessionCausalCommitter writer = committer(store, "interrupted");
        writer.commitToolIntent(intent, new ToolDispatchPlan("111", "010"));
        AgentMessage settled = success(intent.toolCalls().get(0));
        writer.commitToolResult(settled);
        List<SessionEntry> committed = entries(store);

        CausalCommitException failure = assertThrows(
                CausalCommitException.class, () -> committer(store, "recover").loadPrior(10, 10));

        assertThat(failure.reasonCode()).isEqualTo("session.unresolved-tool-outcome");
        List<SessionEntry> journal = entries(store);
        assertThat(journal).hasSize(4).startsWith(committed.toArray(SessionEntry[]::new));
        assertRepair(journal.get(2), intent.toolCalls().get(1), ToolResult.Outcome.UNKNOWN, "TOOL_OUTCOME_UNKNOWN");
        assertRepair(journal.get(3), intent.toolCalls().get(2), ToolResult.Outcome.KNOWN_FAILURE, "TOOL_NOT_STARTED");
    }

    @Test
    void theNextGroupCanBeUnknownOnlyAfterThePriorGroupDurablySettled() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentMessage intent = intent(4);
        SessionCausalCommitter writer = committer(store, "interrupted");
        writer.commitToolIntent(intent, new ToolDispatchPlan("1111", "0100"));
        writer.commitToolResult(success(intent.toolCalls().get(0)));
        writer.commitToolResult(success(intent.toolCalls().get(1)));
        List<SessionEntry> committed = entries(store);

        CausalCommitException failure = assertThrows(
                CausalCommitException.class, () -> committer(store, "recover").loadPrior(10, 10));

        assertThat(failure.reasonCode()).isEqualTo("session.unresolved-tool-outcome");
        List<SessionEntry> journal = entries(store);
        assertThat(journal).hasSize(5).startsWith(committed.toArray(SessionEntry[]::new));
        assertRepair(journal.get(3), intent.toolCalls().get(2), ToolResult.Outcome.UNKNOWN, "TOOL_OUTCOME_UNKNOWN");
        assertRepair(journal.get(4), intent.toolCalls().get(3), ToolResult.Outcome.KNOWN_FAILURE, "TOOL_NOT_STARTED");
    }

    @Test
    void explicitNonAdmissionClosesPendingProposalsWithoutInventingUnknownEffects() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentMessage intent = intent(2);
        committer(store, "interrupted").commitToolIntent(intent, ToolDispatchPlan.none(2));

        CausalCommitException failure = assertThrows(
                CausalCommitException.class, () -> committer(store, "recover").loadPrior(10, 10));

        assertThat(failure.reasonCode()).isEqualTo("session.unresolved-tool-outcome");
        List<SessionEntry> journal = entries(store);
        assertThat(journal).hasSize(3);
        assertRepair(journal.get(1), intent.toolCalls().get(0), ToolResult.Outcome.KNOWN_FAILURE, "TOOL_NOT_STARTED");
        assertRepair(journal.get(2), intent.toolCalls().get(1), ToolResult.Outcome.KNOWN_FAILURE, "TOOL_NOT_STARTED");
        assertThat(committer(store, "inspect").loadPrior(10, 10)).hasSize(3);
    }

    @Test
    void aNonDispatchableFirstCallPreventsInferringThatALaterGroupStarted() {
        InMemorySessionStore store = new InMemorySessionStore();
        AgentMessage intent = intent(2);
        committer(store, "interrupted").commitToolIntent(intent, new ToolDispatchPlan("01", "00"));

        CausalCommitException failure = assertThrows(
                CausalCommitException.class, () -> committer(store, "recover").loadPrior(10, 10));

        assertThat(failure.reasonCode()).isEqualTo("session.unresolved-tool-outcome");
        List<SessionEntry> journal = entries(store);
        assertRepair(journal.get(1), intent.toolCalls().get(0), ToolResult.Outcome.KNOWN_FAILURE, "TOOL_NOT_STARTED");
        assertRepair(journal.get(2), intent.toolCalls().get(1), ToolResult.Outcome.KNOWN_FAILURE, "TOOL_NOT_STARTED");
    }


    @ParameterizedTest
    @CsvSource({
            "0, 8", "1, 7", "2, 7", "3, 5", "4, 4",
            "5, 3", "6, 3", "7, 3", "8, 3", "16, 3"
    })
    void crossRunRawCallIdsSelectTheLargestClosedUniqueSuffix(int budget, int firstMessage) {
        List<SessionEntry> history = repeatedHistory();
        var store = new InMemorySessionStore();
        store.append(SESSION_ID, 0, history).toCompletableFuture().join();

        assertThat(committer(store, "reader").loadPrior(budget, 20))
                .containsExactlyElementsOf(history.subList(firstMessage, history.size()).stream()
                        .map(SessionEntry::message).toList());
        assertThat(entries(store)).containsExactlyElementsOf(history);
    }

    @Test
    void aLargerWindowKeepsEveryFactAfterTheLastRawIdConflict() {
        var history = new ArrayList<SessionEntry>();
        String[] ids = {"a", "b", "a", "c", "b", "d", "a"};
        for (int index = 0; index < ids.length; index++) {
            addPair(history, "run_" + index, ids[index], "pair_" + index);
        }

        assertThat(committer(readOnly(history), "reader").loadPrior(20, 20))
                .containsExactlyElementsOf(history.subList(6, history.size()).stream()
                        .map(SessionEntry::message).toList());
    }

    @Test
    void aDuplicateInTheOriginalRunCannotHideBehindOtherRunsOrTheBudget() {
        var history = new ArrayList<SessionEntry>();
        addPair(history, "original", "same", "first");
        addPair(history, "other", "same", "other");
        addPair(history, "original", "same", "duplicate");

        assertThat(assertThrows(CausalCommitException.class,
                () -> committer(readOnly(history), "reader").loadPrior(0, 20)).reasonCode())
                .isEqualTo("session.invalid-transcript");
    }

    @Test
    void aCrossRunCollisionCannotCloseAPartiallySettledOriginalBatch() {
        var history = new ArrayList<SessionEntry>();
        AgentMessage original = intent(2);
        add(history, "original", original);
        add(history, "original", observed("first_result", original.toolCalls().get(0)));
        ToolCall reused = original.toolCalls().get(0);
        add(history, "other", AgentMessage.assistant(MessageId.of("other_intent"), "", List.of(reused)));
        add(history, "other", observed("other_result", reused));

        assertThat(assertThrows(CausalCommitException.class,
                () -> committer(readOnly(history), "reader").loadPrior(2, 20)).reasonCode())
                .isEqualTo("session.invalid-transcript");
    }

    @Test
    void recoveryResultsKeepTheirOriginalOccurrenceWhenAnotherRunReusesItsId() {
        var store = new InMemorySessionStore();
        AgentMessage original = intent(1);
        committer(store, "original").commitToolIntent(original, new ToolDispatchPlan("1", "0"));
        assertThat(assertThrows(CausalCommitException.class,
                () -> committer(store, "recovery").loadPrior(10, 10)).reasonCode())
                .isEqualTo("session.unresolved-tool-outcome");
        List<SessionEntry> repaired = entries(store);
        assertThat(repaired.get(0).runId()).isEqualTo(RunId.of("original"));
        assertThat(repaired.get(1).runId()).isEqualTo(RunId.of("recovery"));
        assertThat(repaired.get(1).metadata()).containsEntry("causalBoundary", "recovery-interrupted");

        var next = committer(store, "next");
        assertThat(next.loadPrior(0, 10)).isEmpty();
        ToolCall reused = original.toolCalls().get(0);
        AgentMessage newIntent = AgentMessage.assistant(MessageId.of("new_intent"), "", List.of(reused));
        AgentMessage newResult = observed("new_result", reused);
        next.commitToolIntent(newIntent, new ToolDispatchPlan("1", "0"));
        next.commitToolResult(newResult);

        assertThat(committer(store, "reader").loadPrior(10, 10)).containsExactly(newIntent, newResult);
        assertThat(entries(store)).startsWith(repaired.toArray(SessionEntry[]::new));
    }

    @Test
    void aFixedSummarySourceCannotBeReplacedWhenTheUniqueSuffixExcludesIt() {
        List<SessionEntry> history = repeatedHistory();
        List<AgentMessage> source = history.subList(0, 4).stream().map(SessionEntry::message).toList();
        var reader = new SessionCausalCommitter(SESSION_ID, readOnly(history), RunId.of("reader"),
                CLOCK.instant().plusSeconds(30), () -> false, CLOCK,
                new SessionBoundaryInvoker(Runnable::run), source);

        assertThat(assertThrows(CausalCommitException.class, () -> reader.loadPrior(1, 20)).reasonCode())
                .isEqualTo("context.source-prefix-changed");
    }

    enum MalformedHistory { ORPHAN, OUT_OF_ORDER, DUPLICATE_MESSAGE, NON_CAUSAL_ROLE }

    @ParameterizedTest
    @EnumSource(MalformedHistory.class)
    void malformedLoadedFactsCannotHideAtZeroHistoryBudget(MalformedHistory malformed) {
        var history = new ArrayList<SessionEntry>();
        switch (malformed) {
            case ORPHAN -> add(history, "original", observed("orphan",
                    new ToolCall(ToolCallId.of("missing"), "lookup", "{}")));
            case OUT_OF_ORDER -> {
                AgentMessage original = intent(2);
                add(history, "original", original);
                add(history, "original", observed("second_first", original.toolCalls().get(1)));
                add(history, "original", observed("first_second", original.toolCalls().get(0)));
            }
            case DUPLICATE_MESSAGE -> {
                addPair(history, "original", "same", "first");
                addPair(history, "other", "same", "second");
                add(history, "other", AgentMessage.user(MessageId.of("intent_first"), "duplicate identity"));
            }
            case NON_CAUSAL_ROLE -> add(history, "original",
                    AgentMessage.system(MessageId.of("unexpected_system"), "not a Session fact"));
        }

        assertThat(assertThrows(CausalCommitException.class,
                () -> committer(readOnly(history), "reader").loadPrior(0, 20)).reasonCode())
                .isEqualTo("session.invalid-transcript");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBoundedInspectionMayStartInsideOneEarlierToolGroup(boolean duplicateMessageId) {
        var history = new ArrayList<SessionEntry>();
        addPair(history, "original", "clipped", "clipped");
        for (int index = history.size(); index < RunLimits.MAX_INPUT_MESSAGES + 2; index++) {
            add(history, "later", AgentMessage.user(MessageId.of("input_" + index), "input"));
        }

        if (duplicateMessageId) {
            int last = history.size() - 1;
            history.set(last, new SessionEntry(last + 1L, RunId.of("later"),
                    AgentMessage.user(history.get(1).message().id(), "duplicate"), CLOCK.instant(), Map.of()));
            assertThat(assertThrows(CausalCommitException.class,
                    () -> committer(readOnly(history), "reader").loadPrior(1, 1)).reasonCode())
                    .isEqualTo("session.invalid-transcript");
        } else {
            assertThat(committer(readOnly(history), "reader").loadPrior(1, 1))
                    .containsExactly(history.get(history.size() - 1).message());
        }
    }

    private static List<SessionEntry> repeatedHistory() {
        var history = new ArrayList<SessionEntry>();
        for (int number = 1; number <= 2; number++) {
            String run = "run_" + number;
            add(history, run, AgentMessage.user(MessageId.of("input_" + number), "input"));
            addPair(history, run, "same", "pair_" + number);
            add(history, run, AgentMessage.assistant(MessageId.of("final_" + number), "answer", List.of()));
        }
        return List.copyOf(history);
    }

    private static void addPair(List<SessionEntry> history, String run, String rawId, String name) {
        ToolCall call = new ToolCall(ToolCallId.of(rawId), "lookup", "{}");
        add(history, run, AgentMessage.assistant(MessageId.of("intent_" + name), "", List.of(call)));
        add(history, run, observed("result_" + name, call));
    }

    private static void add(List<SessionEntry> history, String run, AgentMessage message) {
        history.add(new SessionEntry(history.size() + 1L, RunId.of(run), message, CLOCK.instant(), Map.of()));
    }

    private static AgentMessage observed(String messageId, ToolCall call) {
        ToolResult result = ToolResult.success("observed");
        return AgentMessage.tool(MessageId.of(messageId), call.id(), result.payload(),
                ToolResultFact.from(call.toolName(), result), Map.of());
    }

    private static SessionStore readOnly(List<SessionEntry> history) {
        List<SessionEntry> exact = List.copyOf(history);
        return new SessionStore() {
            public CompletionStage<SessionHead> head(SessionId id) {
                return CompletableFuture.completedFuture(new SessionHead(id, exact.size()));
            }
            public CompletionStage<SessionPage> page(SessionCursor requested, int maximum) {
                SessionCursor cursor = requested.bind(exact.size());
                int first = Math.toIntExact(cursor.nextSequence() - 1);
                int end = Math.min(first + maximum, exact.size());
                var next = end == exact.size() ? Optional.<SessionCursor>empty()
                        : Optional.of(new SessionCursor(cursor.sessionId(), exact.size(), end + 1L));
                return CompletableFuture.completedFuture(new SessionPage(
                        new SessionHead(cursor.sessionId(), exact.size()), cursor, exact.subList(first, end), next));
            }
            public CompletionStage<SessionCommit> append(SessionId id, long version,
                    List<SessionEntry> entries) {
                throw new AssertionError("Inspection must not rewrite these original facts");
            }
        };
    }

    private static SessionCausalCommitter committer(SessionStore store, String runId) {
        return new SessionCausalCommitter(SESSION_ID, store, RunId.of(runId), CLOCK.instant().plusSeconds(30),
                () -> false, CLOCK, new SessionBoundaryInvoker(Runnable::run), List.of());
    }

    private static AgentMessage intent(int count) {
        List<ToolCall> calls = IntStream.range(0, count)
                .mapToObj(index -> new ToolCall(ToolCallId.of("call_" + index), "lookup", "{}"))
                .toList();
        return AgentMessage.assistant(MessageId.of("intent"), "", calls);
    }

    private static AgentMessage success(ToolCall call) {
        ToolResult result = ToolResult.success("completed " + call.id().value());
        return AgentMessage.tool(MessageId.of("result_" + call.id().value()), call.id(), result.payload(),
                ToolResultFact.from(call.toolName(), result), Map.of());
    }

    private static List<SessionEntry> entries(InMemorySessionStore store) {
        return store.page(SessionCursor.start(SESSION_ID), 100).toCompletableFuture().join().entries();
    }

    private static void assertRepair(SessionEntry entry, ToolCall call, ToolResult.Outcome outcome, String errorCode) {
        assertThat(entry.message().inResponseTo()).contains(call.id());
        ToolResultFact result = entry.message().toolResult().orElseThrow();
        assertThat(result.toolName()).isEqualTo(call.toolName());
        assertThat(result.outcome()).isEqualTo(outcome);
        assertThat(result.errorCode()).isEqualTo(errorCode);
        assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(entry.metadata()).containsEntry("causalBoundary", "recovery-interrupted");
    }
}
