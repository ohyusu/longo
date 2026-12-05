package io.github.ohyusu.longo.durable.postgres;

import java.util.ArrayList;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.harness.session.SessionId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class PostgresDurableAgentHistoryTest {
    private static final ProcessRunId RUN = new ProcessRunId(UUID.randomUUID().toString());
    private static final AgentMessage INPUT = AgentMessage.user(MessageId.of("input"), "Work");
    private static final ToolCall FIRST = new ToolCall(ToolCallId.of("first"), "read", "{}");
    private static final ToolCall SECOND = new ToolCall(ToolCallId.of("second"), "ask", "{}");

    @Test
    void closedToolBatchIsRetainedExactly() {
        var call = AgentMessage.assistant(MessageId.of("call"), "Checking", List.of(FIRST));
        var result = tool("result", FIRST);
        var answer = AgentMessage.assistant(MessageId.of("answer"), "Done", List.of());
        assertThat(
                read(List.of(fact(RUN, 2, List.of(call)), fact(RUN, 3, List.of(result)), fact(RUN, 4, List.of(answer)))))
            .containsExactly(INPUT, call, result, answer);
    }

    @Test
    void cancelledOpenToolBatchDropsOnlyModelViewWithoutInventingResults() {
        var earlier = AgentMessage.assistant(MessageId.of("earlier"), "Starting", List.of());
        var open = AgentMessage.assistant(MessageId.of("open"), "", List.of(FIRST, SECOND));
        var result = tool("first_result", FIRST);
        var emission = fact(RUN, 2, List.of(earlier, open, result));
        byte[] canonical = emission.payload().bytes();
        assertThat(read(List.of(emission))).containsExactly(INPUT, earlier);
        assertThat(emission.payload().bytes()).isEqualTo(canonical);
    }

    @Test
    void openTailCannotHideAnEarlierMalformedToolSequence() {
        var open = AgentMessage.assistant(MessageId.of("open"), "", List.of(FIRST, SECOND));
        assertProtocolFailure(() -> read(List.of(fact(RUN, 2, List.of(open, tool("wrong_order", SECOND))))));
        assertProtocolFailure(() -> read(List.of(fact(RUN, 2, List.of(open, INPUT)))));
    }

    @Test
    void typedInputAndAcceptedOffsetsMustMatchExactly() {
        assertProtocolFailure(() -> read(List.of(fact(RUN, 3, List.of()))));
        assertProtocolFailure(() -> read(List.of(fact(new ProcessRunId(UUID.randomUUID().toString()), 2, List.of()))));
        assertThatThrownBy(() -> PostgresDurableAgentHistory.inputFact(List.of(AgentMessage.assistant(MessageId.of(
                                "not_user"), "", List.of())), 0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stateOnlyAcceptedFactsDoNotCreateMessages() {
        assertThat(read(List.of(fact(RUN, 2, List.of()), fact(RUN, 2, List.of())))).containsExactly(INPUT);
        assertThat(read(List.of())).containsExactly(INPUT);
    }

    @Test
    void boundedTailNeverContainsOrphanToolResults() {
        var call = AgentMessage.assistant(MessageId.of("call"), "", List.of(FIRST));
        var result = tool("result", FIRST);
        var answer = AgentMessage.assistant(MessageId.of("answer"), "Done", List.of());
        var closed = List.of(INPUT, call, result, answer);
        assertThat(PostgresDurableAgentHistory.closedSuffix(closed, 2)).containsExactly(answer);
        assertThat(PostgresDurableAgentHistory.closedSuffix(closed, 3)).containsExactly(call, result, answer);
        assertThat(PostgresDurableAgentHistory.closedSuffix(closed, 0)).isEmpty();
    }

    @Test
    void snapshotValidatesAcrossRunBoundariesAndDefensivelyCopies() {
        var values = new ArrayList<>(List.of(INPUT));
        var snapshot = new DurableAgentInvocationHistory(SessionId.of("session"), 7, values);
        values.clear();
        assertThat(snapshot.messages()).containsExactly(INPUT);
        assertThatThrownBy(() -> new DurableAgentInvocationHistory(SessionId.of("session"), 7, List.of(INPUT, INPUT)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Duplicate");
    }

    @Test
    void unsupportedInputSchemaIsNotSilentlyPromotedToUserIntent() {
        var arbitrary = new DurableStore.Emission("app.notification/v1", new DurableStore.Envelope("notice".getBytes()));
        assertProtocolFailure(() -> PostgresDurableAgentHistory.closedRun(RUN, arbitrary, List.of()));
    }

    @Test
    void validMessageIdsCannotCollideWithTheReadersValidationSystemMessage() {
        var first = AgentMessage.user(MessageId.of("postgres_history_validation_0"), "one");
        var second = AgentMessage.user(MessageId.of("postgres_history_validation_1"), "two");
        var input = PostgresDurableAgentHistory.inputFact(List.of(first, second), 0);
        assertThat(PostgresDurableAgentHistory.closedRun(RUN, input, List.of())).containsExactly(first, second);
        assertThat(new DurableAgentInvocationHistory(SessionId.of("session"), 1, List.of(first, second)).messages())
            .containsExactly(first, second);
    }


    @Test
    void selectedSummaryRetainsItsExactWindowAfterOlderHistoryAndProjectsToFourMessages() {
        var source = summarySource();
        var history = summaryHistory(source);
        var selected = PostgresDurableAgentHistory.selectForInput(history, 2, java.util.Optional.of(source));
        assertThat(selected.sessionId()).isEqualTo(history.sessionId());
        assertThat(selected.snapshotHead()).isEqualTo(history.snapshotHead());
        assertThat(selected.messages()).containsExactlyElementsOf(history.messages().subList(2, history.messages().size()));
        var projected = projectSummary(source, selected);
        assertThat(projected).hasSize(4);
        assertThat(projected.get(0).id()).isEqualTo(MessageId.of("current_system"));
        assertThat(projected.get(1).role()).isEqualTo(io.github.ohyusu.longo.api.message.MessageRole.CONTEXT);
        assertThat(projected.get(2)).isEqualTo(history.messages().get(history.messages().size() - 1));
        assertThat(projected.get(3).id()).isEqualTo(MessageId.of("current_input"));
        io.github.ohyusu.longo.core.causal.AgentModelBudget.enforceInput(
                new io.github.ohyusu.longo.api.model.ModelRequest(projected, List.of(), Map.of()),
                io.github.ohyusu.longo.api.RunLimits.builder().maxInputMessages(4).build());
    }

    @Test
    void noSelectedSummaryKeepsTheOrdinaryCausalTailBudget() {
        var history = summaryHistory(summarySource());
        var selected = PostgresDurableAgentHistory.selectForInput(history, 2, java.util.Optional.empty());
        assertThat(selected.messages()).containsExactlyElementsOf(
                history.messages().subList(history.messages().size() - 2, history.messages().size()));
        assertThat(selected.snapshotHead()).isEqualTo(history.snapshotHead());
    }

    @Test
    void selectedSummaryRejectsChangedMessageContentEvenWhenItsIdentityStillMatches() {
        var source = summarySource();
        var history = summaryHistory(source);
        var changed = new ArrayList<>(history.messages());
        changed.set(3, AgentMessage.assistant(source.get(2).id(), "Changed original content", List.of()));
        var snapshot = new DurableAgentInvocationHistory(history.sessionId(), history.snapshotHead(), changed);
        assertThatThrownBy(() -> PostgresDurableAgentHistory.selectForInput(snapshot, 2, java.util.Optional.of(source)))
            .isInstanceOf(PostgresDurableAgentHistory.SummarySourceUnavailableException.class);
    }

    @Test
    void selectedSummaryCannotRestoreSourceOutsideTheBoundedSnapshot() {
        var source = summarySource();
        var history = summaryHistory(source);
        var bounded = new DurableAgentInvocationHistory(history.sessionId(), history.snapshotHead(),
                PostgresDurableAgentHistory.closedSuffix(history.messages(), 3));
        assertThatThrownBy(() -> PostgresDurableAgentHistory.selectForInput(bounded, 2, java.util.Optional.of(source)))
            .isInstanceOf(PostgresDurableAgentHistory.SummarySourceUnavailableException.class);
    }

    @Test
    void sourceSelectionKeepsOriginalOmittedMessagesForTheExistingProjectionOwner() {
        var source = summarySource();
        var history = summaryHistory(source);
        var selected = PostgresDurableAgentHistory.selectForInput(history, 2, java.util.Optional.of(source));
        assertThat(selected.messages()).contains(source.get(2));
        var postOmission = new ArrayList<>(source);
        postOmission.remove(2);
        assertThatThrownBy(() -> PostgresDurableAgentHistory.selectForInput(
                history, 2, java.util.Optional.of(postOmission)))
            .isInstanceOf(PostgresDurableAgentHistory.SummarySourceUnavailableException.class);
    }

    @Test
    void malformedOriginalSummarySourceRemainsAnIntegrityFailure() {
        var source = summarySource();
        assertProtocolFailure(() -> PostgresDurableAgentHistory.selectForInput(
                summaryHistory(source), 2, java.util.Optional.of(List.of(source.get(0)))));
    }

    @Test
    void selectedSummaryDoesNotRelaxTheFinalProviderInputBudget() {
        var source = summarySource();
        var history = summaryHistory(source);
        var extended = new ArrayList<>(history.messages());
        extended.add(AgentMessage.user(MessageId.of("later_input"), "Retain this later input"));
        extended.add(AgentMessage.assistant(MessageId.of("later_answer"), "Retain this later answer", List.of()));
        var selected = PostgresDurableAgentHistory.selectForInput(
                new DurableAgentInvocationHistory(history.sessionId(), history.snapshotHead(), extended),
                2, java.util.Optional.of(source));
        var projected = projectSummary(source, selected);
        assertThat(projected).hasSize(6);
        assertThatThrownBy(() -> io.github.ohyusu.longo.core.causal.AgentModelBudget.enforceInput(
                new io.github.ohyusu.longo.api.model.ModelRequest(projected, List.of(), Map.of()),
                io.github.ohyusu.longo.api.RunLimits.builder().maxInputMessages(4).build()))
            .isInstanceOfSatisfying(io.github.ohyusu.longo.core.causal.AgentLoopState.Failure.class,
                    failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-messages"));
    }

    @Test
    void summarySourceWindowDoesNotAuthorizeChangedSystemInstructions() {
        var source = summarySource();
        var selected = PostgresDurableAgentHistory.selectForInput(
                summaryHistory(source), 2, java.util.Optional.of(source));
        var current = new ArrayList<AgentMessage>();
        current.add(AgentMessage.system(MessageId.of("current_system"), "Changed instructions"));
        current.addAll(selected.messages());
        current.add(AgentMessage.user(MessageId.of("current_input"), "Continue"));
        assertThatThrownBy(() -> summaryCandidate(source).project(current, MessageId.of("summary"), Map.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("prefix");
    }

    @Test
    void duplicateCompleteSourceWindowsCannotReachSummarySelection() {
        var source = summarySource().subList(1, summarySource().size());
        var repeated = new ArrayList<>(source);
        repeated.addAll(source);
        assertThatThrownBy(() -> new DurableAgentInvocationHistory(SessionId.of("summary_session"), 42, repeated))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate");
    }

    private static List<AgentMessage> summarySource() {
        return List.of(AgentMessage.system(MessageId.of("source_system"), "Original instructions"),
                AgentMessage.user(MessageId.of("source_user_1"), "First retained input"),
                AgentMessage.assistant(MessageId.of("source_answer_1"), "First retained answer", List.of()),
                AgentMessage.user(MessageId.of("source_user_2"), "Second retained input"),
                AgentMessage.assistant(MessageId.of("source_answer_2"), "Second retained answer", List.of()),
                AgentMessage.user(MessageId.of("source_user_3"), "Original current input"));
    }

    @Test
    void independentlyClosedRunsMayReuseCallIdsBeforeSelectingOneProviderSuffix() {
        var first = originalRun("first", new ProcessRunId("00000000-0000-0000-0000-000000000001"));
        var second = originalRun("second", new ProcessRunId("00000000-0000-0000-0000-000000000002"));
        var all = new ArrayList<>(first);
        all.addAll(second);
        var maximal = new ArrayList<>(List.of(first.get(3)));
        maximal.addAll(second);
        for (int budget : List.of(5, 8, 10)) {
            var snapshot = new DurableAgentInvocationHistory(SessionId.of("reused_calls"), 4,
                    PostgresDurableAgentHistory.closedSuffix(all, budget));
            assertThat(snapshot.messages()).containsExactlyElementsOf(maximal);
        }
        assertThat(PostgresDurableAgentHistory.closedSuffix(all, 4)).containsExactlyElementsOf(second);
        assertThat(all).hasSize(8);
    }

    @Test
    void reusedCallSuffixCannotResurrectAnOlderSelectedSummarySource() {
        var first = originalRun("first", new ProcessRunId("00000000-0000-0000-0000-000000000001"));
        var second = originalRun("second", new ProcessRunId("00000000-0000-0000-0000-000000000002"));
        var all = new ArrayList<>(first);
        all.addAll(second);
        var source = new ArrayList<>(List.of(AgentMessage.system(MessageId.of("source_system"), "Instructions")));
        source.addAll(first);
        var snapshot = new DurableAgentInvocationHistory(SessionId.of("reused_calls"), 4,
                PostgresDurableAgentHistory.closedSuffix(all, 10));
        assertThatThrownBy(() -> PostgresDurableAgentHistory.selectForInput(snapshot, 1, java.util.Optional.of(source)))
                .isInstanceOf(PostgresDurableAgentHistory.SummarySourceUnavailableException.class);
    }

    @Test
    void aSameRunDuplicateRemainsInvalidBeforeAnyMergedHistorySelection() {
        var first = originalRun("first", RUN);
        var second = originalRun("second", new ProcessRunId("00000000-0000-0000-0000-000000000002"));
        var repeated = new ArrayList<>(first.subList(1, first.size()));
        repeated.addAll(second);
        assertProtocolFailure(() -> PostgresDurableAgentHistory.closedRun(RUN,
                PostgresDurableAgentHistory.inputFact(List.of(first.get(0)), 0),
                List.of(fact(RUN, 2, repeated))));
    }

    @Test
    void duplicateMessageAcrossLoadedRunsCannotBeHiddenByAUniqueSmallSuffix() {
        var first = originalRun("first", RUN);
        var second = new ArrayList<>(originalRun("second", new ProcessRunId("00000000-0000-0000-0000-000000000002")));
        second.set(0, AgentMessage.user(first.get(0).id(), "Changed original input"));
        var all = new ArrayList<>(first);
        all.addAll(second);
        assertThatThrownBy(() -> PostgresDurableAgentHistory.closedSuffix(all, 4))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate message ID");
    }

    private static List<AgentMessage> originalRun(String prefix, ProcessRunId run) {
        var input = AgentMessage.user(MessageId.of(prefix + "_input"), "Original " + prefix);
        var call = AgentMessage.assistant(MessageId.of(prefix + "_call"), "", List.of(FIRST));
        var result = tool(prefix + "_result", FIRST);
        var answer = AgentMessage.assistant(MessageId.of(prefix + "_answer"), "Done " + prefix, List.of());
        return PostgresDurableAgentHistory.closedRun(run, PostgresDurableAgentHistory.inputFact(List.of(input), 0),
                List.of(fact(run, 2, List.of(call, result, answer))));
    }

    private static DurableAgentInvocationHistory summaryHistory(List<AgentMessage> source) {
        var messages = new ArrayList<AgentMessage>();
        messages.add(AgentMessage.user(MessageId.of("older_input"), "Older input outside the Summary source"));
        messages.add(AgentMessage.assistant(MessageId.of("older_answer"), "Older answer outside the Summary source", List.of()));
        messages.addAll(source.subList(1, source.size()));
        messages.add(AgentMessage.assistant(MessageId.of("source_final_answer"), "Original response after the source cut", List.of()));
        return new DurableAgentInvocationHistory(SessionId.of("summary_session"), 42, messages);
    }

    private static io.github.ohyusu.longo.harness.context.ContextSummaryCandidate summaryCandidate(
            List<AgentMessage> source) {
        return io.github.ohyusu.longo.harness.context.ContextSummaryCandidate.fromResponse(source,
                io.github.ohyusu.longo.api.model.ModelResponse.completed(
                        AgentMessage.assistant(MessageId.of("summary_response"), "Original summary", List.of())), 256);
    }

    private static List<AgentMessage> projectSummary(List<AgentMessage> source, DurableAgentInvocationHistory history) {
        var current = new ArrayList<AgentMessage>();
        current.add(AgentMessage.system(MessageId.of("current_system"), "Original instructions"));
        current.addAll(history.messages());
        current.add(AgentMessage.user(MessageId.of("current_input"), "Continue"));
        return summaryCandidate(source).project(current, MessageId.of("summary"), Map.of());
    }

    private static List<AgentMessage> read(List<DurableStore.Emission> emissions) {
        return PostgresDurableAgentHistory.closedRun(RUN, PostgresDurableAgentHistory.inputFact(List.of(INPUT), 0),
                emissions);
    }

    private static AgentMessage tool(String id, ToolCall call) {
        return AgentMessage.tool(MessageId.of(id), call.id(), "real result",
                ToolResultFact.from(call.toolName(), ToolResult.success("real result")), Map.of());
    }

    private static DurableStore.Emission fact(ProcessRunId run, int from, List<AgentMessage> messages) {
        return new DurableStore.Emission(DurableAgentEmissionSource.SCHEMA,
                new DurableStore.Envelope(JsonMapper
                    .builder()
                    .build()
                    .writeValueAsBytes(Map.of("schemaVersion", 1, "runId", run.value(), "sourceFrame", "frame",
                            "fromMessage", from, "toMessage", from + messages.size(), "messages",
                            AgentObservationCodec.encodeMessages(messages), "usage", Map.of(), "phase", "MODEL", "outcome",
                            Map.of()))));
    }

    private static void assertProtocolFailure(Runnable work) {
        assertThatThrownBy(work::run)
            .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> assertThat(failure.failure())
                .isEqualTo(Failure.PROTOCOL_CONFLICT));
    }
}
