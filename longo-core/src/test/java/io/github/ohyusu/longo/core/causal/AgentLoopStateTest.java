package io.github.ohyusu.longo.core.causal;

import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.UsageEvidencePolicy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.core.causal.AgentLoopState.Failure;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AgentLoopStateTest {
    @Test
    void reducesOneProviderToolAndFinalSequence() {
        AgentLoopState state = start().beginProviderTurn(budget());
        ToolCall call = new ToolCall(ToolCallId.of("call-1"), "lookup", "{}");
        ModelResponse toolResponse =
                response(AgentMessage.assistant(MessageId.of("assistant-1"), "", List.of(call)), ModelUsage.tokens(3, 2));

        AgentLoopState.RecordedResponse recorded = state.recordProviderResponse(toolResponse);
        assertThat(recorded.usageAccounted().usage().inputTokens()).isEqualTo(3);
        assertThat(recorded.usageAccounted().messages()).hasSize(2);

        state = admit(recorded, budget()).reserveToolCalls(budget());
        state = state.completeToolBatch(List.of(tool(MessageId.of("tool-1"), call, "ok"))).beginProviderTurn(budget());
        ModelResponse finalResponse =
                response(AgentMessage.assistant(MessageId.of("assistant-2"), "done", List.of()), ModelUsage.tokens(4, 1));
        state = admit(state, finalResponse, budget()).complete();

        assertThat(state.phase()).isEqualTo(AgentLoopState.Phase.COMPLETED);
        assertThat(state.providerTurns()).isEqualTo(2);
        assertThat(state.toolCalls()).isEqualTo(1);
        assertThat(state.usage().inputTokens()).isEqualTo(7);
        assertThat(state.messages()).hasSize(5);
    }

    @Test
    void sealsAndRestoresACompletionToolThroughAStandardFinalAssistantTail() {
        ToolCall call = new ToolCall(ToolCallId.of("submit-call"), "submit_result", "{}");
        AgentLoopState state = admit(start().beginProviderTurn(budget()),
                response(AgentMessage.assistant(MessageId.of("submit-turn"), "", List.of(call)), ModelUsage.tokens(3, 2)),
                budget())
            .reserveToolCalls(budget())
            .completeToolBatch(List.of(tool(MessageId.of("submit-result"), call, "done")));
        AgentMessage finalMessage = AgentMessage
            .builder(MessageId.of("submit-final"), MessageRole.ASSISTANT)
            .text("done")
            .metadata(Map.of("runtime.output.kind", "tool-completion"))
            .build();

        AgentLoopState completed = state.completeAfterTool(finalMessage);
        AgentLoopState restored = AgentLoopState.restore(completed.messages(), completed.usage(),
                completed.providerTurns(), completed.toolCalls(), completed.outputCharacters(), completed.phase());

        assertThat(completed.phase()).isEqualTo(AgentLoopState.Phase.COMPLETED);
        assertThat(completed.messages().get(completed.messages().size() - 1)).isEqualTo(finalMessage);
        assertThat(restored.phase()).isEqualTo(AgentLoopState.Phase.COMPLETED);
        assertThat(restored.messages()).containsExactlyElementsOf(completed.messages());
    }

    @Test
    void accountingDoesNotAdmitWorkBeforeTheSafeBoundary() {
        AgentLoopState state = start().beginProviderTurn(budget());
        ModelResponse response =
                response(AgentMessage.assistant(MessageId.of("assistant-1"), "done", List.of()), ModelUsage.tokens(9, 4));

        AgentLoopState accounted = state.recordProviderResponse(response).usageAccounted();

        assertThat(accounted.usage().inputTokens()).isEqualTo(9);
        assertThat(accounted.messages()).hasSize(2);
        assertThat(accounted.phase()).isEqualTo(AgentLoopState.Phase.PROVIDER_PENDING);
    }

    @Test
    void rejectsReusedProviderIdentitiesWithoutPartialAdmission() {
        ToolCall first = new ToolCall(ToolCallId.of("call-1"), "lookup", "{}");
        AgentLoopState state = start().beginProviderTurn(budget());
        state = admit(state,
                response(AgentMessage.assistant(MessageId.of("assistant-1"), "", List.of(first)),
                        ModelUsage.unreported()), budget())
            .reserveToolCalls(budget())
            .completeToolBatch(List.of(tool(MessageId.of("tool-1"), first, "ok")))
            .beginProviderTurn(budget());
        ModelResponse duplicateCall = response(AgentMessage.assistant(MessageId.of("assistant-2"), "",
                        List.of(new ToolCall(first.id(), "lookup", "{}"))), ModelUsage.unreported());

        AgentLoopState.RecordedResponse recorded = state.recordProviderResponse(duplicateCall);
        AgentLoopState.AccountedResponse accounted = recorded.accountOutput(budget());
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
        AgentLoopState state = admit(start().beginProviderTurn(budget()),
                response(AgentMessage.assistant(MessageId.of("assistant-1"), "", List.of(first, second)),
                        ModelUsage.unreported()), budget())
            .reserveToolCalls(budget());
        AgentLoopState pending = state;

        assertThatThrownBy(() -> pending.completeToolBatch(List.of(tool(MessageId.of("tool-2"), second, "two"),
                tool(MessageId.of("tool-1"), first, "one"))))
            .isInstanceOf(Failure.class)
            .extracting(failure -> ((Failure) failure).reasonCode())
            .isEqualTo("runtime.invalid-tool-batch");
    }

    @Test
    void appliesBudgetsAtTheirExactTransition() {
        RunLimits noTools = RunLimits.builder().maxProviderTurns(1).maxToolCalls(0).build();
        ToolCall first = call("call-1");
        AgentLoopState pending = admit(start().beginProviderTurn(noTools),
                response(AgentMessage.assistant(MessageId.of("assistant-1"), "", List.of(first)),
                        ModelUsage.unreported()), noTools);

        assertThatThrownBy(() -> pending.reserveToolCalls(noTools))
            .isInstanceOf(Failure.class)
            .satisfies(failure -> assertThat(((Failure) failure).termination())
                .isEqualTo(RunTermination.LIMIT_REACHED))
            .extracting(failure -> ((Failure) failure).reasonCode())
            .isEqualTo("budget.tool-calls");
    }

    @Test
    void restoresDerivedIdentityAndRejectsPhaseTampering() {
        ToolCall call = call("call-1");
        AgentLoopState pending = admit(start().beginProviderTurn(budget()),
                response(AgentMessage.assistant(MessageId.of("assistant-1"), "", List.of(call)), ModelUsage.unreported()),
                budget());

        AgentLoopState restored = AgentLoopState.restore(pending.messages(), pending.usage(), pending.providerTurns(),
                pending.toolCalls(), pending.outputCharacters(), pending.phase());

        assertThat(restored.pendingToolCallIds()).containsExactly(call.id());
        assertThatThrownBy(() -> AgentLoopState.restore(pending.messages(), pending.usage(), pending.providerTurns(),
                pending.toolCalls(), pending.outputCharacters(), AgentLoopState.Phase.READY_FOR_PROVIDER))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unresolved");
    }

    @Test
    void rejectsInvalidProviderInputBeforeDispatch() {
        RunLimits tiny = RunLimits.builder().maxInputCharacters(10).build();
        ModelRequest request = new ModelRequest(List.of(AgentMessage.system(MessageId.of("system-1"),
                        "long instructions")), List.of(), Map.of(), Optional.empty());

        assertThatThrownBy(() -> AgentModelBudget.enforceInput(request, tiny))
            .isInstanceOf(Failure.class)
            .extracting(failure -> ((Failure) failure).reasonCode())
            .isEqualTo("budget.input-characters");
    }

    @Test
    void restoresOnlyStatesThatMatchTheirTranscriptBoundary() {
        AgentLoopState ready = start();

        assertThatThrownBy(() -> restore(ready, 0, 0, 0, AgentLoopState.Phase.PROVIDER_PENDING))
            .hasMessageContaining("requires at least one Provider turn");
        assertThatThrownBy(() -> restore(ready, 1, 0, 0, AgentLoopState.Phase.TOOLS_PENDING))
            .hasMessageContaining("unresolved ToolCall batch");
        assertThatThrownBy(() -> restore(ready, 1, 0, 0, AgentLoopState.Phase.FINAL_PENDING))
            .hasMessageContaining("final assistant message");
        assertThatThrownBy(() -> restore(ready, 1, -1, 0, AgentLoopState.Phase.READY_FOR_PROVIDER))
            .hasMessageContaining("non-negative");
    }

    @Test
    void rechecksEveryPersistedBudgetFactBeforeResume() {
        AgentLoopState counters = restore(start(), 2, 2, 2, AgentLoopState.Phase.READY_FOR_PROVIDER);
        assertBudgetFailure(counters, RunLimits.builder().maxProviderTurns(1).build(), "budget.provider-turns");
        assertBudgetFailure(counters, RunLimits.builder().maxToolCalls(1).build(), "budget.tool-calls");
        AgentLoopState usage = AgentLoopState.restore(start().messages(), new ModelUsage(3, 4, new BigDecimal("2.00")),
                0, 0, 2, AgentLoopState.Phase.READY_FOR_PROVIDER);
        assertBudgetFailure(usage, RunLimits.builder().maxInputTokens(2).build(), "budget.input-tokens");
        assertBudgetFailure(usage, RunLimits.builder().maxOutputTokens(3).build(), "budget.output-tokens");
        assertBudgetFailure(usage, RunLimits.builder().maxOutputCharacters(1).build(), "budget.output-characters");
        assertBudgetFailure(usage, RunLimits.builder().maxCost(BigDecimal.ONE).build(), "budget.cost");

        AgentLoopState unreported = AgentLoopState.restore(start().messages(), ModelUsage.unreported(), 0, 0, 0,
                AgentLoopState.Phase.READY_FOR_PROVIDER);
        assertBudgetFailure(unreported,
                RunLimits.builder().usageEvidencePolicy(UsageEvidencePolicy.REQUIRE_COMPLETE).build(),
                "budget.usage-unreported");
        assertBudgetFailure(unreported,
                RunLimits.builder().usageEvidencePolicy(UsageEvidencePolicy.REQUIRE_TOKEN_COUNTS).build(),
                "budget.tokens-unreported");
    }

    @Test
    void distinguishesReservedWorkFromObservedProviderUsage() {
        AgentLoopState observed = AgentLoopState.restore(start().messages(), new ModelUsage(1, 3, BigDecimal.ZERO), 1, 0,
                10, AgentLoopState.Phase.PROVIDER_PENDING);
        RunLimits budget = RunLimits.builder().maxOutputTokens(2).maxOutputCharacters(10).build();

        assertThatCode(() -> observed.enforceRestorableBudget(budget)).doesNotThrowAnyException();
        assertBudgetFailure(observed, budget, "budget.output-tokens");
    }

    @Test
    void acceptsInputsOnlyAtExplicitSafeBoundaries() {
        AgentLoopState ready = start();
        assertThat(ready.appendInputs(List.of())).isSameAs(ready);
        assertThatThrownBy(() -> ready.appendInputs(List.of(AgentMessage.assistant(MessageId.of("assistant-input"),
                "not user input", List.of()))))
            .isInstanceOf(Failure.class)
            .extracting(failure -> ((Failure) failure).reasonCode())
            .isEqualTo("runtime.transcript-invalid");
        assertThatThrownBy(() -> ready.appendInputs(List.of(AgentMessage.user(MessageId.of("user-1"), "duplicate"))))
            .isInstanceOf(Failure.class)
            .extracting(failure -> ((Failure) failure).reasonCode())
            .isEqualTo("runtime.duplicate-message-id");

        AgentLoopState finalPending = admit(ready.beginProviderTurn(budget()),
                response(AgentMessage.assistant(MessageId.of("assistant-1"), "done", List.of()), ModelUsage.zero()),
                budget());
        assertThatThrownBy(() -> finalPending.continueAfterFinal(List.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be empty");
    }

    private static AgentLoopState start() {
        return AgentLoopState.start(List.of(AgentMessage.system(MessageId.of("system-1"), "System"),
                AgentMessage.user(MessageId.of("user-1"), "Question")));
    }

    private static RunLimits budget() {
        return RunLimits.defaults();
    }

    private static ToolCall call(String id) {
        return new ToolCall(ToolCallId.of(id), "lookup", "{}");
    }

    private static AgentMessage tool(MessageId id, ToolCall call, String content) {
        ToolResult result = ToolResult.success(content);
        return AgentMessage.tool(id, call.id(), content, ToolResultFact.from(call.toolName(), result), Map.of());
    }

    private static ModelResponse response(AgentMessage message, ModelUsage usage) {
        return new ModelResponse(message, Optional.of("provider-response"), ModelResponseStatus.COMPLETE, "stop", usage,
                Map.of("provider", "test"));
    }

    private static AgentLoopState admit(AgentLoopState state, ModelResponse response, RunLimits budget) {
        return admit(state.recordProviderResponse(response), budget);
    }

    private static AgentLoopState admit(AgentLoopState.RecordedResponse recorded, RunLimits budget) {
        AgentLoopState.AccountedResponse accounted = recorded.accountOutput(budget);
        accounted.enforceBudget(budget);
        return accounted.admit();
    }

    private static AgentLoopState restore(AgentLoopState source, int providerTurns, int toolCalls, long outputCharacters,
            AgentLoopState.Phase phase) {
        return AgentLoopState.restore(source.messages(), source.usage(), providerTurns, toolCalls, outputCharacters,
                phase);
    }

    private static void assertBudgetFailure(AgentLoopState state, RunLimits budget, String reasonCode) {
        assertThatThrownBy(() -> state.enforceBudget(budget))
            .isInstanceOf(Failure.class)
            .extracting(failure -> ((Failure) failure).reasonCode())
            .isEqualTo(reasonCode);
    }
}
