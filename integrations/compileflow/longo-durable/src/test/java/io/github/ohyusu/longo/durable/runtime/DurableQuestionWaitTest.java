package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentQuestionBinding;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.admission.DurableQuestionRequest;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;

import static io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.effectId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class DurableQuestionWaitTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00.000123Z");
    private static final String QUESTION =
            """
            {"question":"Choose a destination","options":["alpha","beta"],"allowFreeText":false}
            """;

    @Test
    void questionUsesWaitAndRestartReplaysAcceptedAnswerWithoutCallingTool() {
        Fixture fixture = new Fixture(QUESTION);
        var pending = fixture.pending();
        assertThat(pending.route()).isEqualTo("QUESTION");
        Instant deadline = Instant.parse(pending.interaction().get("deadline"));
        assertThat(deadline).isEqualTo(Instant.parse("2026-10-20T00:00:30Z"));
        var request = fixture
            .actions(NOW)
            .questionRequest(RunId.of(pending.runId()), pending.interaction().get("requestRef"), deadline);
        assertThat(request.question()).isEqualTo("Choose a destination");
        assertThatThrownBy(() -> fixture
            .actions(NOW)
            .questionRequest(RunId.of(pending.runId()), pending.interaction().get("requestRef"),
                    deadline.minusSeconds(1)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("frozen");
        assertThatThrownBy(() -> fixture
            .actions(NOW)
            .questionRequest(RunId.of(UUID.randomUUID().toString()), pending.interaction().get("requestRef"), deadline))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("another Run");
        assertThatThrownBy(() -> request.requireAnswer(new DurableQuestionAnswer("other", "user")))
            .isInstanceOf(IllegalArgumentException.class);
        var accepted =
                WaitOutcome.COMPLETED;
        var restarted = fixture.actions(NOW.plusSeconds(100));
        var next = NativeWaitTestSupport.question(restarted, pending, "alpha", "user", accepted, "answer");
        assertThat(next.route()).isEqualTo("STEP");
        assertThat(NativeWaitTestSupport.question(restarted, pending, "beta", "different", accepted, "answer")).isEqualTo(next);
        var state = DurableAgentStateCodec.decode(restarted.frame(next).agentState(), fixture.limits);
        assertThat(state.messages().get(state.messages().size() - 1).role()).isEqualTo(MessageRole.TOOL);
        assertThat(state
            .messages()
            .get(state.messages().size() - 1)
            .toolResultPayload()
            .orElseThrow()
            .requireTextOnly())
            .contains("alpha");
        assertThat(fixture.toolCalls).hasValue(0);
    }

    @Test
    void selectedStopRetainsOriginalAnswerAndReplayNeverSelectsAgain() {
        Fixture fixture = new Fixture(QUESTION);
        var pending = fixture.pending();
        var selections = new AtomicInteger();
        var managed = new DurableAgentManagedRuntime() {
            @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) { return true; }
            @Override public Optional<String> selectResult(ResultSelection selection) {
                assertThat(selections.incrementAndGet()).isEqualTo(1);
                assertThat(selection.operation()).isEqualTo("question");
                assertThat(selection.observationRef()).isEqualTo(fixture.evidence
                    .receipt(pending.runId(), effectId("selected-answer"), "question", pending.frameRef()).orElseThrow());
                String stopped = selection.stopRefs().get("release.execution-revoked");
                fixture.evidence.confirm(pending.runId(), effectId("selected-answer"), "question:result", pending.frameRef(), stopped);
                return Optional.of(stopped);
            }
        };
        var actions = fixture.actions(NOW.plusSeconds(2), managed);
        var metadata = WaitOutcome.COMPLETED;
        var stopped = NativeWaitTestSupport.question(actions, pending, "alpha", "original-user", metadata, "selected-answer");
        assertThat(stopped.route()).isEqualTo("DONE");
        assertThat(actions.frame(stopped).outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(actions.frame(stopped).outcome().reasonCode()).isEqualTo("release.execution-revoked");
        String original = fixture.evidence.receipt(pending.runId(), effectId("selected-answer"), "question", pending.frameRef()).orElseThrow();
        byte[] originalBytes = fixture.evidence.get(original);
        var observed = new EvidenceDocuments(fixture.evidence).read(original, DurableAgentProcessActions.QuestionObservation.class);
        assertThat(observed.answer()).contains(new DurableQuestionAnswer("alpha", "original-user"));
        assertThat(observed.waitObservation().outcome()).isEqualTo(metadata);
        assertThat(observed.waitObservation().requestId()).isEqualTo(pending.interaction().get("requestRef"));
        assertThat(observed.waitObservation().observedAt()).isEqualTo(NOW.plusSeconds(2));
        var state = DurableAgentStateCodec.decode(actions.frame(stopped).agentState(), fixture.limits);
        assertThat(state.messages().get(state.messages().size() - 1).toolResultPayload().orElseThrow().requireTextOnly()).contains("alpha");
        assertThat(NativeWaitTestSupport.question(fixture.actions(NOW.plusSeconds(100), managed), pending, "beta", "replacement-user", null, "selected-answer")).isEqualTo(stopped);
        assertThat(fixture.evidence.get(original)).isEqualTo(originalBytes);
        assertThat(selections).hasValue(1);
        assertThat(fixture.model.requests()).hasSize(1);
        assertThat(fixture.toolCalls).hasValue(0);
    }

    @Test
    void paddedExactOptionRemainsAnswerableThroughWaitOutcome() {
        Fixture fixture = new Fixture(QUESTION.replace("\"alpha\"", "\" alpha \""));
        var pending = fixture.pending();
        var accepted =
                WaitOutcome.COMPLETED;
        var actions = fixture.actions(NOW);
        var next = NativeWaitTestSupport.question(actions, pending, " alpha ", "user", accepted, "padded-answer");
        var messages = DurableAgentStateCodec.decode(actions.frame(next).agentState(), fixture.limits).messages();

        assertThat(next.route()).isEqualTo("STEP");
        assertThat(messages.get(messages.size() - 1).toolResultPayload().orElseThrow().requireTextOnly())
            .contains("\"answer\":\" alpha \"");
        assertThat(fixture.toolCalls).hasValue(0);
    }

    @Test
    void questionOptionLimitAppliesToOriginalContent() {
        assertThatThrownBy(() -> new DurableQuestionRequest(RunId.of("run"), TurnId.of("turn"),
                ToolCallId.of("question-call"), "question", "Choose a destination",
                List.of(" ".repeat(256) + "alpha"), false, NOW))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("option");
    }

    @Test
    void questionAnswerLimitAppliesToOriginalContent() {
        assertThatThrownBy(() -> new DurableQuestionAnswer(" ".repeat(4_096) + "alpha", "user"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("answer");
    }

    @Test
    void expiryIgnoresStaleAnswerAndClosesTheToolBatch() {
        Fixture fixture = new Fixture(QUESTION);
        var pending = fixture.pending();
        Instant deadline = Instant.parse(pending.interaction().get("deadline"));
        var expired = WaitOutcome.TIMED_OUT;
        var actions = fixture.actions(NOW.plusSeconds(100));
        var next = NativeWaitTestSupport.question(actions, pending, "old answer", "old actor", expired, "expiry");
        var messages = DurableAgentStateCodec.decode(actions.frame(next).agentState(), fixture.limits).messages();
        assertThat(messages.get(messages.size() - 1).toolResultPayload().orElseThrow().requireTextOnly()).contains(
                "expired");
        assertThat(fixture.toolCalls).hasValue(0);
        assertThat(next.route()).isEqualTo("STEP");
    }

    @Test
    void changedPreparedQuestionDeadlineFailsButLateObservationDoesNotReclassifyCompleted() {
        Fixture fixture = new Fixture(QUESTION);
        var pending = fixture.pending();
        var changed = new java.util.LinkedHashMap<>(pending.interaction());
        changed.put("deadline",Instant.parse(changed.get("deadline")).plusSeconds(1).toString());
        var wrong = new DurableAgentContinuation(pending.runId(),pending.frameRef(),pending.route(),pending.recoveryPlan(),changed);
        assertThatThrownBy(() -> NativeWaitTestSupport.question(fixture.actions(NOW),wrong,"alpha","user",
                WaitOutcome.COMPLETED,"wrong")).hasMessageContaining("deadline");
        var late = NativeWaitTestSupport.question(fixture.actions(NOW.plusSeconds(60)),pending,"alpha","user",
                WaitOutcome.COMPLETED,"late");
        var observation = new EvidenceDocuments(fixture.evidence).read(fixture.evidence.receipt(pending.runId(),
                effectId("late"),"question",pending.frameRef()).orElseThrow(),DurableAgentProcessActions.QuestionObservation.class);
        assertThat(observation.answer()).contains(new DurableQuestionAnswer("alpha","user"));
        assertThat(observation.waitObservation().observedAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(late).isNotNull();
        assertThat(fixture.toolCalls).hasValue(0);
    }

    @Test
    void longestValidToolCallIdentityStillFitsTheProductInteractionBoundary() {
        Fixture fixture = new Fixture(QUESTION, "q".repeat(160));
        var pending = fixture.pending();
        var body = fixture
            .actions(NOW)
            .questionRequest(RunId.of(pending.runId()), pending.interaction().get("requestRef"),
                    Instant.parse(pending.interaction().get("deadline")));
        assertThat(body.interactionId().length()).isLessThanOrEqualTo(160);
        assertThat(body.toolCallId().value()).isEqualTo("q".repeat(160));
        assertThat(fixture.toolCalls).hasValue(0);
    }

    @Test
    void missingCommittedWaitOutcomeCannotAdoptAnAnswer() {
        Fixture fixture = new Fixture(QUESTION);
        var pending = fixture.pending();
        String id = effectId("missing-answer-evidence");
        assertThatThrownBy(() -> io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(
                pending.runId(), id, () -> fixture.actions(NOW.plusSeconds(100)).question(
                        pending, "alpha", "user", null, id)))
                .hasMessageContaining("Committed Wait outcome is unavailable");
        assertThat(fixture.evidence.receipt(pending.runId(), id, "question", pending.frameRef())).isEmpty();
        assertThat(fixture.toolCalls).hasValue(0);
    }

    @Test
    void nextQuestionDeadlineUsesFirstApplicationObservationAndDoesNotRefreshOnReplay() {
        Fixture fixture = new Fixture(QUESTION, "first-question", true);
        var pending = fixture.pending();
        var next = NativeWaitTestSupport.question(fixture.actions(NOW.plusSeconds(60)), pending,
                "alpha", "user", WaitOutcome.COMPLETED, "first-answer");
        assertThat(next.route()).isEqualTo("QUESTION");
        assertThat(next.interaction().get("deadline")).isEqualTo(NOW.plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString());
        var original = new EvidenceDocuments(fixture.evidence).read(fixture.evidence.receipt(pending.runId(),
                effectId("first-answer"),"question",pending.frameRef()).orElseThrow(),DurableAgentProcessActions.QuestionObservation.class);
        assertThat(original.waitObservation().observedAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(next.interaction().get("requestRef")).isNotEqualTo(pending.interaction().get("requestRef"));
        fixture.evidence.receipts.remove(pending.runId()+"/"+effectId("first-answer")+"/question:result");
        var replay = NativeWaitTestSupport.question(fixture.actions(NOW.plusSeconds(120)), pending,
                "beta", "replacement-user", null, "first-answer");
        assertThat(replay).isEqualTo(next);
        assertThat(fixture.toolCalls).hasValue(0);
    }

    private static final class Fixture {
        private final TestEvidenceStore evidence = new TestEvidenceStore();
        private final AtomicInteger toolCalls = new AtomicInteger();
        private final RunLimits limits = RunLimits.builder().maxDuration(Duration.ofMinutes(5)).build();
        private final DurableAgentDeployment deployment;
        private final ScriptedModel model;

        Fixture(String arguments) {
            this(arguments, "question-call");
        }

        Fixture(String arguments, String callId) {
            this(arguments, callId, false);
        }

        Fixture(String arguments, String callId, boolean secondQuestion) {
            Tool tool = Tool
                .builder("ask_user")
                .description("Ask the user")
                .effect(EffectKind.READ_ONLY)
                .inputSchema(
                        """
                            {"type":"object","required":["question"],"properties":{"question":{"type":"string"},
                            "options":{"type":"array","items":{"type":"string"}},"allowFreeText":{"type":"boolean"}}}
                            """)
                .outputSchema(
                        """
                            {"type":"object","required":["answer"],"properties":{"answer":{"type":"string"}}}
                            """)
                .synchronous((input, context) -> {
                    throw new AssertionError("Question Tool dispatched");
                })
                .build();
            model = new ScriptedModel("question-model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("question"), "",
                        secondQuestion
                                ? List.of(new ToolCall(ToolCallId.of(callId), "ask_user", arguments),
                                        new ToolCall(ToolCallId.of("second-question"), "ask_user", arguments))
                                : List.of(new ToolCall(ToolCallId.of(callId), "ask_user", arguments)))));
            var agent =
                    Agent
                .builder()
                .id("question-agent")
                .version("1")
                .instructions("Ask")
                .model(model)
                .tool(tool)
                .build();
            var identity = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var binding =
                    DurableToolBinding.manual(new ResolvedTool(identity, tool), "b".repeat(64), (input, context) -> {
                toolCalls.incrementAndGet();
                return ToolResult.success("wrong");
            });
            deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "a".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "c".repeat(64))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "d".repeat(64)), Optional.empty(),
                    Optional.of(new DurableAgentQuestionBinding(identity, "ask_user", Duration.ofSeconds(30))));
        }

        DurableAgentProcessActions actions(Instant at) {
            return actions(at, DurableAgentManagedRuntime.PREVIEW);
        }

        DurableAgentProcessActions actions(Instant at, DurableAgentManagedRuntime managed) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), evidence,
                    Clock.fixed(at, ZoneOffset.UTC), managed);
        }

        DurableAgentContinuation pending() {
            var actions = actions(NOW);
            var initial = actions.initial(DurableAgentProcess.initialFrame(deployment,
                    AgentRequest.text("Go").withLimits(limits), RunId.of(UUID.randomUUID().toString()), NOW));
            return actions.provider(actions.materialize(initial, "step"), "provider");
        }
    }
}
