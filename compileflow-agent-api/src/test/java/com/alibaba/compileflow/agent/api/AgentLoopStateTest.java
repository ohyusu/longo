package com.alibaba.compileflow.agent.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState.Failure;
import com.alibaba.compileflow.agent.api.internal.AgentModelBudget;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AgentLoopStateTest {

    @Test
    void reducesOneProviderToolAndFinalSequence() {
        AgentLoopState state = start().beginProviderTurn(budget());
        ToolCall call = new ToolCall(
                ToolCallId.of("call-1"), "lookup", "{}");
        ModelResponse toolResponse = response(
                AgentMessage.assistant(
                        MessageId.of("assistant-1"), "", List.of(call)),
                ModelUsage.tokens(3, 2));

        AgentLoopState.RecordedResponse recorded =
                state.recordProviderResponse(toolResponse);
        assertThat(recorded.usageAccounted().usage().inputTokens()).isEqualTo(3);
        assertThat(recorded.usageAccounted().messages()).hasSize(2);

        state = admit(recorded, budget()).reserveToolCalls(budget())
                .reserveExternalWrites(1, budget());
        state.requireApprovalCapacity(1, budget());
        state = state.recordApprovalRequest(budget())
                .completeToolBatch(List.of(AgentMessage.tool(
                        MessageId.of("tool-1"), call.id(), "ok")))
                .beginProviderTurn(budget());
        ModelResponse finalResponse = response(
                AgentMessage.assistant(
                        MessageId.of("assistant-2"), "done", List.of()),
                ModelUsage.tokens(4, 1));
        state = admit(state, finalResponse, budget()).complete();

        assertThat(state.phase()).isEqualTo(AgentLoopState.Phase.COMPLETED);
        assertThat(state.providerTurns()).isEqualTo(2);
        assertThat(state.toolCalls()).isEqualTo(1);
        assertThat(state.externalWrites()).isEqualTo(1);
        assertThat(state.approvalRequests()).isEqualTo(1);
        assertThat(state.usage().inputTokens()).isEqualTo(7);
        assertThat(state.messages()).hasSize(5);
    }

    @Test
    void accountingDoesNotAdmitWorkBeforeTheSafeBoundary() {
        AgentLoopState state = start().beginProviderTurn(budget());
        ModelResponse response = response(
                AgentMessage.assistant(
                        MessageId.of("assistant-1"), "done", List.of()),
                ModelUsage.tokens(9, 4));

        AgentLoopState accounted =
                state.recordProviderResponse(response).usageAccounted();

        assertThat(accounted.usage().inputTokens()).isEqualTo(9);
        assertThat(accounted.messages()).hasSize(2);
        assertThat(accounted.phase())
                .isEqualTo(AgentLoopState.Phase.PROVIDER_PENDING);
    }

    @Test
    void rejectsReusedProviderIdentitiesWithoutPartialAdmission() {
        ToolCall first = new ToolCall(
                ToolCallId.of("call-1"), "lookup", "{}");
        AgentLoopState state = start().beginProviderTurn(budget());
        state = admit(
                        state,
                        response(
                                AgentMessage.assistant(
                                        MessageId.of("assistant-1"),
                                        "",
                                        List.of(first)),
                                ModelUsage.unreported()),
                        budget())
                .reserveToolCalls(budget())
                .completeToolBatch(List.of(AgentMessage.tool(
                        MessageId.of("tool-1"), first.id(), "ok")))
                .beginProviderTurn(budget());
        ModelResponse duplicateCall = response(
                AgentMessage.assistant(
                        MessageId.of("assistant-2"),
                        "",
                        List.of(new ToolCall(
                                first.id(), "lookup", "{}"))),
                ModelUsage.unreported());

        AgentLoopState.RecordedResponse recorded =
                state.recordProviderResponse(duplicateCall);
        AgentLoopState.AccountedResponse accounted =
                recorded.accountOutput(budget());
        accounted.enforceBudget(budget());
        assertThatThrownBy(accounted::admit)
                .isInstanceOf(Failure.class)
                .extracting(failure -> ((Failure) failure).reasonCode())
                .isEqualTo("model.duplicate-tool-call-id");
        assertThat(accounted.state().messages()).hasSize(4);
    }

    @Test
    void requiresExactOrderedToolClosure() {
        ToolCall first = call("call-1");
        ToolCall second = call("call-2");
        AgentLoopState state = admit(
                        start().beginProviderTurn(budget()),
                        response(
                                AgentMessage.assistant(
                                        MessageId.of("assistant-1"),
                                        "",
                                        List.of(first, second)),
                                ModelUsage.unreported()),
                        budget())
                .reserveToolCalls(budget());
        AgentLoopState pending = state;

        assertThatThrownBy(() -> pending.completeToolBatch(List.of(
                        AgentMessage.tool(
                                MessageId.of("tool-2"), second.id(), "two"),
                        AgentMessage.tool(
                                MessageId.of("tool-1"), first.id(), "one"))))
                .isInstanceOf(Failure.class)
                .extracting(failure -> ((Failure) failure).reasonCode())
                .isEqualTo("runtime.invalid-tool-batch");
    }

    @Test
    void appliesBudgetsAtTheirExactTransition() {
        RunBudget oneTurn = RunBudget.builder()
                .maxProviderTurns(1)
                .maxToolCalls(1)
                .maxExternalWrites(0)
                .maxApprovalRequests(0)
                .build();
        ToolCall first = call("call-1");
        AgentLoopState state = admit(
                        start().beginProviderTurn(oneTurn),
                        response(
                                AgentMessage.assistant(
                                        MessageId.of("assistant-1"),
                                        "",
                                        List.of(first)),
                                ModelUsage.unreported()),
                        oneTurn)
                .reserveToolCalls(oneTurn);
        AgentLoopState pending = state;

        assertThatThrownBy(() -> pending.reserveExternalWrites(1, oneTurn))
                .isInstanceOf(Failure.class)
                .satisfies(failure -> assertThat(((Failure) failure).termination())
                        .isEqualTo(RunTermination.BUDGET_EXHAUSTED))
                .extracting(failure -> ((Failure) failure).reasonCode())
                .isEqualTo("budget.external-writes");
    }

    @Test
    void restoresDerivedIdentityAndRejectsPhaseTampering() {
        ToolCall call = call("call-1");
        AgentLoopState pending = admit(
                start().beginProviderTurn(budget()),
                response(
                        AgentMessage.assistant(
                                MessageId.of("assistant-1"),
                                "",
                                List.of(call)),
                        ModelUsage.unreported()),
                budget());

        AgentLoopState restored = AgentLoopState.restore(
                pending.messages(),
                pending.usage(),
                pending.providerTurns(),
                pending.toolCalls(),
                pending.externalWrites(),
                pending.approvalRequests(),
                pending.outputCharacters(),
                pending.phase());

        assertThat(restored.pendingToolCallIds()).containsExactly(call.id());
        assertThatThrownBy(() -> AgentLoopState.restore(
                        pending.messages(),
                        pending.usage(),
                        pending.providerTurns(),
                        pending.toolCalls(),
                        pending.externalWrites(),
                        pending.approvalRequests(),
                        pending.outputCharacters(),
                        AgentLoopState.Phase.READY_FOR_PROVIDER))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unresolved");
    }

    @Test
    void rejectsInvalidProviderInputBeforeDispatch() {
        RunBudget tiny = RunBudget.builder()
                .maxInputCharacters(10)
                .build();
        ModelRequest request = new ModelRequest(
                List.of(AgentMessage.system(
                        MessageId.of("system-1"), "long instructions")),
                List.of(),
                Map.of(),
                Optional.empty());

        assertThatThrownBy(() -> AgentModelBudget.enforceInput(request, tiny))
                .isInstanceOf(Failure.class)
                .extracting(failure -> ((Failure) failure).reasonCode())
                .isEqualTo("budget.input-characters");
    }

    @Test
    void restoresOnlyStatesThatMatchTheirTranscriptBoundary() {
        AgentLoopState ready = start();

        assertThatThrownBy(() -> restore(
                        ready, 0, 0, 0, 0, 0,
                        AgentLoopState.Phase.PROVIDER_PENDING))
                .hasMessageContaining("requires at least one Provider turn");
        assertThatThrownBy(() -> restore(
                        ready, 1, 0, 0, 0, 0,
                        AgentLoopState.Phase.TOOLS_PENDING))
                .hasMessageContaining("unresolved ToolCall batch");
        assertThatThrownBy(() -> restore(
                        ready, 1, 0, 0, 0, 0,
                        AgentLoopState.Phase.FINAL_PENDING))
                .hasMessageContaining("final assistant message");
        assertThatThrownBy(() -> restore(
                        ready, 1, -1, 0, 0, 0,
                        AgentLoopState.Phase.READY_FOR_PROVIDER))
                .hasMessageContaining("non-negative");
    }

    @Test
    void rechecksEveryPersistedBudgetFactBeforeResume() {
        AgentLoopState counters = restore(
                start(), 2, 2, 1, 1, 2,
                AgentLoopState.Phase.READY_FOR_PROVIDER);
        assertBudgetFailure(
                counters,
                RunBudget.builder().maxProviderTurns(1).build(),
                "budget.provider-turns");
        assertBudgetFailure(
                counters,
                RunBudget.builder()
                        .maxToolCalls(1)
                        .maxExternalWrites(1)
                        .maxApprovalRequests(1)
                        .build(),
                "budget.tool-calls");
        assertBudgetFailure(
                counters,
                RunBudget.builder()
                        .maxExternalWrites(0)
                        .build(),
                "budget.external-writes");
        assertBudgetFailure(
                counters,
                RunBudget.builder()
                        .maxApprovalRequests(0)
                        .build(),
                "budget.approval-requests");

        AgentLoopState usage = AgentLoopState.restore(
                start().messages(),
                new ModelUsage(3, 4, new BigDecimal("2.00")),
                0, 0, 0, 0, 2,
                AgentLoopState.Phase.READY_FOR_PROVIDER);
        assertBudgetFailure(
                usage,
                RunBudget.builder().maxInputTokens(2).build(),
                "budget.input-tokens");
        assertBudgetFailure(
                usage,
                RunBudget.builder().maxOutputTokens(3).build(),
                "budget.output-tokens");
        assertBudgetFailure(
                usage,
                RunBudget.builder().maxOutputCharacters(1).build(),
                "budget.output-characters");
        assertBudgetFailure(
                usage,
                RunBudget.builder().maxCost(BigDecimal.ONE).build(),
                "budget.cost");

        AgentLoopState unreported = AgentLoopState.restore(
                start().messages(), ModelUsage.unreported(),
                0, 0, 0, 0, 0,
                AgentLoopState.Phase.READY_FOR_PROVIDER);
        assertBudgetFailure(
                unreported,
                RunBudget.builder()
                        .usageBudgetPolicy(UsageBudgetPolicy.REQUIRE_COMPLETE)
                        .build(),
                "budget.usage-unreported");
        assertBudgetFailure(
                unreported,
                RunBudget.builder()
                        .usageBudgetPolicy(
                                UsageBudgetPolicy.REQUIRE_TOKEN_COUNTS)
                        .build(),
                "budget.tokens-unreported");
    }

    @Test
    void distinguishesReservedWorkFromObservedProviderUsage() {
        AgentLoopState observed = AgentLoopState.restore(
                start().messages(),
                new ModelUsage(1, 3, BigDecimal.ZERO),
                1, 0, 0, 0, 10,
                AgentLoopState.Phase.PROVIDER_PENDING);
        RunBudget budget = RunBudget.builder()
                .maxOutputTokens(2)
                .maxOutputCharacters(10)
                .build();

        assertThatCode(() -> observed.enforceRestorableBudget(budget))
                .doesNotThrowAnyException();
        assertBudgetFailure(observed, budget, "budget.output-tokens");
    }

    @Test
    void acceptsInputsOnlyAtExplicitSafeBoundaries() {
        AgentLoopState ready = start();
        assertThat(ready.appendInputs(List.of())).isSameAs(ready);
        assertThatThrownBy(() -> ready.appendInputs(List.of(
                        AgentMessage.assistant(
                                MessageId.of("assistant-input"),
                                "not user input",
                                List.of()))))
                .isInstanceOf(Failure.class)
                .extracting(failure -> ((Failure) failure).reasonCode())
                .isEqualTo("context.transcript-invalid");
        assertThatThrownBy(() -> ready.appendInputs(List.of(
                        AgentMessage.user(
                                MessageId.of("user-1"), "duplicate"))))
                .isInstanceOf(Failure.class)
                .extracting(failure -> ((Failure) failure).reasonCode())
                .isEqualTo("context.duplicate-message-id");

        AgentLoopState finalPending = admit(
                ready.beginProviderTurn(budget()),
                response(
                        AgentMessage.assistant(
                                MessageId.of("assistant-1"),
                                "done",
                                List.of()),
                        ModelUsage.zero()),
                budget());
        assertThatThrownBy(() -> finalPending.continueAfterFinal(List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be empty");
    }

    private static AgentLoopState start() {
        return AgentLoopState.start(List.of(
                AgentMessage.system(MessageId.of("system-1"), "System"),
                AgentMessage.user(MessageId.of("user-1"), "Question")));
    }

    private static RunBudget budget() {
        return RunBudget.defaults();
    }

    private static ToolCall call(String id) {
        return new ToolCall(ToolCallId.of(id), "lookup", "{}");
    }

    private static ModelResponse response(
            AgentMessage message, ModelUsage usage) {
        return new ModelResponse(
                message,
                Optional.of("provider-response"),
                "stop",
                usage,
                Map.of("provider", "test"));
    }

    private static AgentLoopState admit(
            AgentLoopState state,
            ModelResponse response,
            RunBudget budget) {
        return admit(state.recordProviderResponse(response), budget);
    }

    private static AgentLoopState admit(
            AgentLoopState.RecordedResponse recorded,
            RunBudget budget) {
        AgentLoopState.AccountedResponse accounted =
                recorded.accountOutput(budget);
        accounted.enforceBudget(budget);
        return accounted.admit();
    }

    private static AgentLoopState restore(
            AgentLoopState source,
            int providerTurns,
            int toolCalls,
            int writes,
            int approvals,
            long outputCharacters,
            AgentLoopState.Phase phase) {
        return AgentLoopState.restore(
                source.messages(),
                source.usage(),
                providerTurns,
                toolCalls,
                writes,
                approvals,
                outputCharacters,
                phase);
    }

    private static void assertBudgetFailure(
            AgentLoopState state,
            RunBudget budget,
            String reasonCode) {
        assertThatThrownBy(() -> state.enforceBudget(budget))
                .isInstanceOf(Failure.class)
                .extracting(failure -> ((Failure) failure).reasonCode())
                .isEqualTo(reasonCode);
    }
}
