package io.github.ohyusu.longo.durable.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.context.ContextNativeTestScope;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentInteractions;
import io.github.ohyusu.longo.durable.protocol.DurableAgentOutcome;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Native preparation provenance shared by the two write branches, without claiming database qualification. */
class ManagedOperationPreparationTest {
    private static final String RUN = "00000000-0000-0000-0000-000000000001";
    private static final String OTHER_RUN = "00000000-0000-0000-0000-000000000002";
    private static final String EFFECT = "00000000-0000-0000-0000-000000000003";
    private static final String DEADLINE_TEXT = "2026-10-25T00:05:00.000000Z";
    private static final Instant DEADLINE = Instant.parse(DEADLINE_TEXT);
    private static final ToolCall REFUND = new ToolCall(ToolCallId.of("refund-call"), "refund", "{\"orderId\":\"one\"}");
    private static final ToolCall WORKSPACE =
            new ToolCall(ToolCallId.of("workspace-call"), "workspace_edit", "{\"path\":\"notes.txt\"}");
    private static final String OCCURRENCE_ERROR = "Preparation does not identify the admitted native occurrence";

    @Test
    void acceptsTheOriginalRefundAndWorkspaceCallsInsideTheirNativeOccurrence() {
        for (ToolCall call : List.of(REFUND, WORKSPACE)) {
            for (int interactions : List.of(1, DurableAgentInteractions.LIMIT)) {
                var pending = frame(RUN, call, interactions, approval(call));
                ContextNativeTestScope.run(RUN, EFFECT, () -> {
                    assertThat(ManagedOperationEvidence.nativePreparation(pending, call, capture()))
                            .isSameAs(EffectInvocation.current().orElseThrow());
                    return null;
                });
            }
        }
        assertThat(EffectInvocation.current()).isEmpty();
    }

    @Test
    void rejectsMissingAuthorityBeforeInspectingPendingApproval() {
        var pending = frame(RUN, REFUND, 0, Map.of("toolCall", "malformed"));
        var context = new DurableEffectContext(EFFECT, DEADLINE);
        assertThatThrownBy(() -> ManagedOperationEvidence.nativePreparation(pending, REFUND, context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Native preparation authority missing");
    }

    @Test
    void rejectsAnAuthorityRetainedAfterItsNativeScopeEnds() {
        DurableEffectContext retained = ContextNativeTestScope.run(RUN, EFFECT, ManagedOperationPreparationTest::capture);
        assertThatThrownBy(() -> ManagedOperationEvidence.nativePreparation(
                frame(RUN, REFUND, 1, approval(REFUND)), REFUND, retained))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(OCCURRENCE_ERROR);
    }

    @Test
    void rejectsAnEarlierAuthorityEvenWhenTheNewAttemptHasTheSameRunAndEffect() {
        DurableEffectContext retained = ContextNativeTestScope.run(RUN, EFFECT, ManagedOperationPreparationTest::capture);
        ContextNativeTestScope.run(RUN, EFFECT, () -> {
            assertThatThrownBy(() -> ManagedOperationEvidence.nativePreparation(
                    frame(RUN, REFUND, 1, approval(REFUND)), REFUND, retained))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage(OCCURRENCE_ERROR);
            return null;
        });
    }

    @Test
    void rejectsAnotherRunBeforeDecodingItsApprovalPayload() {
        ContextNativeTestScope.run(OTHER_RUN, EFFECT, () -> {
            assertThatThrownBy(() -> ManagedOperationEvidence.nativePreparation(
                    frame(RUN, REFUND, 1, Map.of("toolCall", "malformed")), REFUND, capture()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage(OCCURRENCE_ERROR);
            return null;
        });
    }

    @Test
    void requiresThePendingApprovalAndItsReservedInteractionBeforeDecoding() {
        ContextNativeTestScope.run(RUN, EFFECT, () -> {
            for (DurableAgentFrame pending : List.of(
                    frame(RUN, REFUND, 1, Map.of()),
                    frame(RUN, REFUND, 0, Map.of("toolCall", "malformed")))) {
                assertThatThrownBy(() -> ManagedOperationEvidence.nativePreparation(pending, REFUND, capture()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage(OCCURRENCE_ERROR);
            }
            return null;
        });
    }

    @Test
    void rejectsMalformedSourceEvidenceAfterNativeProvenanceIsEstablished() {
        ContextNativeTestScope.run(RUN, EFFECT, () -> {
            assertThatThrownBy(() -> ManagedOperationEvidence.nativePreparation(
                    frame(RUN, REFUND, 1, Map.of("toolCall", "malformed")), REFUND, capture()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("toolCall must be a Map");
            return null;
        });
    }

    @Test
    void rejectsAnyChangedOriginalCallIdentityOrContent() {
        var pending = frame(RUN, REFUND, 1, approval(REFUND));
        List<ToolCall> changed = List.of(
                new ToolCall(ToolCallId.of("another-call"), REFUND.toolName(), REFUND.input().raw()),
                new ToolCall(REFUND.id(), "another-tool", REFUND.input().raw()),
                new ToolCall(REFUND.id(), REFUND.toolName(), "{\"orderId\":\"different\"}"),
                ToolCall.of(REFUND.id(), REFUND.toolName(), ToolInput.freeForm(REFUND.input().raw()), Map.of()),
                ToolCall.of(REFUND.id(), REFUND.toolName(), REFUND.input(), Map.of("changed", "metadata")));
        ContextNativeTestScope.run(RUN, EFFECT, () -> {
            for (ToolCall call : changed) {
                assertThatThrownBy(() -> ManagedOperationEvidence.nativePreparation(pending, call, capture()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Exact material mismatch: original approval source ToolCall");
            }
            return null;
        });
    }

    private static DurableEffectContext capture() {
        return DurableEffectContext.capture(EFFECT, DEADLINE, Optional.empty());
    }

    private static Map<String, Object> approval(ToolCall call) {
        return Map.of("toolCall", AgentObservationCodec.encodeToolCall(call));
    }

    private static DurableAgentFrame frame(String run, ToolCall call, int interactions, Map<String, Object> approval) {
        var limits = RunLimits.builder().maxToolCalls(1).build();
        var state = AgentLoopState.restore(List.of(
                        AgentMessage.system(MessageId.of("system"), "Execute approved operations"),
                        AgentMessage.user(MessageId.of("user"), "apply"),
                        AgentMessage.assistant(MessageId.of("batch"), "", List.of(call))),
                ModelUsage.zero(), 1, 1, 0, AgentLoopState.Phase.TOOLS_PENDING);
        return new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION, "a".repeat(64),
                DurableAgentStateCodec.encode(state), run, DEADLINE_TEXT, AgentRunLimitsCodec.encode(limits),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), false, false, 0, approval, 0,
                Map.of(), Map.of(), List.of(), DurableAgentOutcome.active(),
                new DurableAgentInvocationHistory.Descriptor("session", 0, 0), "2026-10-25T00:00:00.000000Z",
                new DurableAgentInteractions(interactions, Map.of()));
    }
}
