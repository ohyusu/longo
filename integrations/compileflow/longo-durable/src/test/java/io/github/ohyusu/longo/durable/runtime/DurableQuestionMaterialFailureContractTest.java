package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentQuestionBinding;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class DurableQuestionMaterialFailureContractTest {
    private static final Instant NOW = Instant.parse("2026-10-24T00:00:00Z");
    private static final String PROVIDER_EFFECT = "provider-effect";
    private static final String QUESTION =
            """
            {"question":"Choose a destination","options":["alpha","beta"],"allowFreeText":false}
            """;
    private static final String INVALID_QUESTION =
            """
            {"question":"","options":["alpha","beta"],"allowFreeText":false}
            """;

    @Test
    void frameMaterialArgumentFailurePreservesObservationAndStopsReduction() {
        requireMaterialFailure(Target.FRAME, new IllegalArgumentException("frame material rejected"));
    }

    @Test
    void requestMaterialArgumentFailurePreservesObservationAndStopsReduction() {
        requireMaterialFailure(Target.REQUEST, new IllegalArgumentException("request material rejected"));
    }

    @Test
    void frameRecoveryFailurePreservesObservationAndStopsReduction() {
        requireMaterialFailure(Target.FRAME, new IllegalStateException("frame material unavailable"));
    }

    @Test
    void requestRecoveryFailurePreservesObservationAndStopsReduction() {
        requireMaterialFailure(Target.REQUEST, new IllegalStateException("request material unavailable"));
    }

    @Test
    void validQuestionStopsAtQuestionBeforeTheFollowingTool() {
        Fixture fixture = new Fixture(QUESTION, null, null);
        DurableAgentContinuation input = fixture.providerInput();
        DurableAgentContinuation pending = fixture.actions().provider(input, PROVIDER_EFFECT);
        requirePendingQuestion(fixture, pending);
        assertThat(fixture.evidence.receipt(input.runId(), PROVIDER_EFFECT, "provider", input.frameRef())).isPresent();
        assertThat(fixture.evidence.receipt(input.runId(), PROVIDER_EFFECT, "provider:result", input.frameRef())).isPresent();
        assertThat(fixture.evidence.completedFrameRoots).isEqualTo(1);
        assertThat(fixture.evidence.completedRequestRoots).isEqualTo(1);
        assertThat(fixture.evidence.faultHits).isZero();
    }

    @Test
    void invalidQuestionBusinessInputStillProducesItsFailureAndSchedulesTheFollowingTool() {
        Fixture fixture = new Fixture(INVALID_QUESTION, null, null);
        DurableAgentContinuation input = fixture.providerInput();
        DurableAgentContinuation next = fixture.actions().provider(input, PROVIDER_EFFECT);
        assertThat(next.route()).isEqualTo("TOOL");
        var frame = fixture.actions().frame(next);
        assertThat(frame.toolIndex()).isEqualTo(1);
        assertThat(AgentObservationCodec.decodeToolCall(frame.currentToolCall()).toolName()).isEqualTo("follow_up");
        assertThat(frame.stagedToolMessages()).hasSize(1);
        var failure = AgentObservationCodec.decodeMessage(frame.stagedToolMessages().get(0));
        assertThat(failure.toolResult().orElseThrow().errorCode()).isEqualTo("question.invalid-input");
        assertThat(failure.toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo("Question input was invalid");
        assertThat(fixture.evidence.receipt(input.runId(), PROVIDER_EFFECT, "provider", input.frameRef())).isPresent();
        assertThat(fixture.evidence.receipt(input.runId(), PROVIDER_EFFECT, "provider:result", input.frameRef())).isPresent();
        assertThat(fixture.evidence.completedRequestRoots).isZero();
        assertThat(fixture.model.requests()).hasSize(1);
        assertThat(fixture.questionCalls).hasValue(0);
        assertThat(fixture.followingCalls).hasValue(0);
    }

    private static void requireMaterialFailure(Target target, RuntimeException injected) {
        Fixture fixture = new Fixture(QUESTION, target, injected);
        DurableAgentContinuation input = fixture.providerInput();
        assertThatThrownBy(() -> fixture.actions().provider(input, PROVIDER_EFFECT)).isSameAs(injected);
        assertThat(fixture.evidence.faultHits).isEqualTo(1);
        assertThat(fixture.evidence.failedDigest).matches("[0-9a-f]{64}");
        assertThat(fixture.evidence.delegate.content).doesNotContainKey(fixture.evidence.failedDigest);
        assertThat(fixture.evidence.receipt(input.runId(), PROVIDER_EFFECT, "provider", input.frameRef())).isPresent();
        assertThat(fixture.evidence.receipt(input.runId(), PROVIDER_EFFECT, "provider:result", input.frameRef())).isEmpty();
        assertThat(fixture.evidence.completedRequestRoots).isZero();
        assertThat(fixture.evidence.completedFrameRoots).isEqualTo(target == Target.REQUEST ? 1 : 0);
        assertThat(fixture.model.requests()).hasSize(1);
        assertThat(fixture.questionCalls).hasValue(0);
        assertThat(fixture.followingCalls).hasValue(0);
        fixture.evidence.delegate.content
            .values()
            .forEach(bytes -> assertThat(new String(bytes, StandardCharsets.UTF_8))
                .doesNotContain("question.invalid-input"));
        // The provider observation was already confirmed. A new Actions instance must replay it,
        // not consume another model response or treat the question as an accepted tool failure.
        fixture.evidence.disableFailure();
        DurableAgentContinuation pending = fixture.actions().provider(input, PROVIDER_EFFECT);
        requirePendingQuestion(fixture, pending);
        assertThat(fixture.evidence.receipt(input.runId(), PROVIDER_EFFECT, "provider:result", input.frameRef())).isPresent();
        assertThat(fixture.evidence.faultHits).isEqualTo(1);
    }

    private static void requirePendingQuestion(Fixture fixture, DurableAgentContinuation pending) {
        assertThat(pending.route()).isEqualTo("QUESTION");
        var actions = fixture.actions();
        var frame = actions.frame(pending);
        assertThat(frame.toolIndex()).isZero();
        assertThat(frame.stagedToolMessages()).isEmpty();
        assertThat(AgentObservationCodec.decodeToolCall(frame.currentToolCall()).id()).isEqualTo(ToolCallId.of(
                "question-call"));
        var request = actions.questionRequest(RunId.of(pending.runId()), pending.interaction().get("requestRef"),
                Instant.parse(pending.interaction().get("deadline")));
        assertThat(request.question()).isEqualTo("Choose a destination");
        assertThat(request.options()).containsExactly("alpha", "beta");
        assertThat(fixture.model.requests()).hasSize(1);
        assertThat(fixture.model.remainingSteps()).isZero();
        assertThat(fixture.questionCalls).hasValue(0);
        assertThat(fixture.followingCalls).hasValue(0);
    }

    private enum Target {
        FRAME,
        REQUEST
    }

    /**
     * Selects a document root in the existing evidence DAG, after the observation receipt.
     */
    private static final class FaultStore implements DurableEvidenceStore {
        private final TestEvidenceStore delegate = new TestEvidenceStore();
        private final JsonMapper mapper = JsonMapper.builder().build();
        private final Target target;
        private final RuntimeException failure;
        private boolean armed;
        private boolean failureEnabled = true;
        private int faultHits;
        private String failedDigest;
        private int completedFrameRoots;
        private int completedRequestRoots;

        private FaultStore(Target target, RuntimeException failure) {
            this.target = target;
            this.failure = failure;
        }

        @Override
        public void put(String digest, byte[] bytes) {
            Target document = armed ? documentRoot(mapper.readTree(bytes)) : null;
            if (failureEnabled && target != null && target == document) {
                faultHits++;
                failedDigest = digest;
                throw failure;
            }
            delegate.put(digest, bytes);
            if (document == Target.FRAME) {
                completedFrameRoots++;
            } else if (document == Target.REQUEST) {
                completedRequestRoots++;
            }
        }

        @Override
        public byte[] get(String digest) {
            return delegate.get(digest);
        }

        @Override
        public Optional<String> receipt(String runId, String effectId, String operation, String requestDigest) {
            return delegate.receipt(runId, effectId, operation, requestDigest);
        }

        @Override
        public void confirm(String runId, String effectId, String operation, String requestDigest, String resultDigest) {
            delegate.confirm(runId, effectId, operation, requestDigest, resultDigest);
            if (PROVIDER_EFFECT.equals(effectId) && "provider".equals(operation)) {
                armed = true;
            }
        }

        private void disableFailure() {
            failureEnabled = false;
        }

        private static Target documentRoot(JsonNode block) {
            JsonNode value = switch (block.path("kind").asString()) {
                case "value" -> block.get("value");
                case "object" -> block.get("fields");
                default -> null;
            };
            if (value == null || !value.isObject()) {
                return null;
            }
            if (value.has("agentRunId") && value.has("agentState") && value.has("currentToolCall")
                    && value.has("schemaVersion")) {
                return Target.FRAME;
            }
            return value.size() == 2 && value.has("frameRef") && value.has("request") ? Target.REQUEST : null;
        }
    }

    private static final class Fixture {
        private final FaultStore evidence;
        private final AtomicInteger questionCalls = new AtomicInteger();
        private final AtomicInteger followingCalls = new AtomicInteger();
        private final RunLimits limits = RunLimits.builder().maxDuration(Duration.ofMinutes(5)).build();
        private final ScriptedModel model;
        private final DurableAgentDeployment deployment;

        private Fixture(String arguments, Target target, RuntimeException failure) {
            evidence = new FaultStore(target, failure);
            Tool question = Tool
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
                    questionCalls.incrementAndGet();
                    throw new AssertionError("Question Tool dispatched");
                })
                .build();
            Tool following = Tool
                .builder("follow_up")
                .description("Perform the following tool")
                .effect(EffectKind.READ_ONLY)
                .inputSchema("{\"type\":\"object\"}")
                .synchronous((input, context) -> {
                    followingCalls.incrementAndGet();
                    return ToolResult.success("followed");
                })
                .build();
            model = new ScriptedModel("question-material-model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("question-and-following"), "",
                        List.of(new ToolCall(ToolCallId.of("question-call"), "ask_user", arguments),
                                new ToolCall(ToolCallId.of("following-call"), "follow_up", "{}")))));
            var agent = Agent
                .builder()
                .id("question-material-agent")
                .version("1")
                .instructions("Ask, then follow")
                .model(model)
                .tool(question)
                .tool(following)
                .build();
            var identity = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var questionBinding =
                    DurableToolBinding.manual(new ResolvedTool(identity, question), "b".repeat(64), (input, context) -> {
                questionCalls.incrementAndGet();
                throw new AssertionError("Question binding dispatched");
            });
            var followingBinding =
                    DurableToolBinding.manual(new ResolvedTool(identity, following), "e".repeat(64), (input, context) -> {
                followingCalls.incrementAndGet();
                return ToolResult.success("followed");
            });
            deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "a".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "c".repeat(64))),
                    List.of(questionBinding, followingBinding),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "d".repeat(64)), Optional.empty(),
                    Optional.of(new DurableAgentQuestionBinding(identity, "ask_user", Duration.ofSeconds(30))));
        }

        private DurableAgentProcessActions actions() {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), evidence,
                    Clock.fixed(NOW, ZoneOffset.UTC));
        }

        private DurableAgentContinuation providerInput() {
            var actions = actions();
            var initial = actions.initial(DurableAgentProcess.initialFrame(deployment,
                    AgentRequest.text("Go").withLimits(limits), RunId.of(UUID.randomUUID().toString()), NOW));
            return actions.materialize(initial, "materialize-effect");
        }
    }
}
