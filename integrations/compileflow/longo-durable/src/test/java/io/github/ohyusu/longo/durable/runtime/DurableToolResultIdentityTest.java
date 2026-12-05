package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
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
import io.github.ohyusu.longo.durable.DurableAgentSessionBinding;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

class DurableToolResultIdentityTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SessionId SESSION = SessionId.of("durable-result-identity");

    @Test
    void twoRealRunsWithTheSameProviderCallIdKeepLargerHistoryCapturable() {
        var sessions = new InMemorySessionStore();
        var effects = new AtomicInteger();
        run(DurableAgentSessionBinding.capture(SESSION, sessions, 16), "first", 1, effects);
        var later = DurableAgentSessionBinding.capture(SESSION, sessions, 1);
        assertThat(later.priorMessages()).extracting(AgentMessage::id)
                .containsExactly(MessageId.of("first_final"));
        run(later, "second", 2, effects);
        var original = sessions.page(SessionCursor.start(SESSION), 16).toCompletableFuture().join().entries();
        assertThat(original).hasSize(8);
        assertThat(effects).hasValue(2);
        var results = original.stream().map(e -> e.message())
                .filter(m -> m.role() == MessageRole.TOOL).toList();
        assertThat(results).hasSize(2).allSatisfy(result ->
                assertThat(result.inResponseTo()).contains(ToolCallId.of("reused-call")));
        var maximal = original.subList(3, 8).stream().map(e -> e.message()).toList();
        assertAll(
                () -> assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 8).priorMessages())
                        .containsExactlyElementsOf(maximal),
                () -> assertThat(DurableAgentSessionBinding.capture(SESSION, sessions, 16).priorMessages())
                        .containsExactlyElementsOf(maximal),
                () -> assertThat(results).extracting(AgentMessage::id).doesNotHaveDuplicates(),
                () -> assertThat(sessions.page(SessionCursor.start(SESSION), 16).toCompletableFuture().join().entries())
                        .containsExactlyElementsOf(original));
    }

    private void run(DurableAgentSessionBinding binding, String prefix, int number, AtomicInteger effects) {
        var model = new ScriptedModel("identity-model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of(prefix + "_proposal"), "",
                        List.of(new ToolCall(ToolCallId.of("reused-call"), "read", "{}")))))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of(prefix + "_final"), "Done", List.of())));
        Tool read = Tool.builder("read").description("Read the original source").effect(EffectKind.READ_ONLY)
                .synchronous((invocation, context) -> ToolResult.success("read")).build();
        var agent = Agent.builder().id("durable-identity-agent").version("1").instructions("Read then answer")
                .model(model).tool(read).build();
        var source = ContributionIdentity.of("harness.agent:durable-identity-agent", "1");
        var tool = DurableToolBinding.manual(new ResolvedTool(source, read), "b".repeat(64),
                (invocation, context) -> { effects.incrementAndGet(); return ToolResult.success(prefix); });
        var deployment = new DurableAgentDeployment(agent, AgentHarness.builder().clock(CLOCK).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(tool),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)), binding);
        var actions = new DurableAgentProcessActions(digest -> Optional.of(deployment), new TestEvidenceStore(), CLOCK);
        var runId = RunId.of("00000000-0000-0000-0000-00000000000" + number);
        var current = actions.initial(DurableAgentProcess.initialFrame(deployment, AgentRequest.text(prefix), runId, NOW));
        for (int step = 0; step < 12 && !current.done(); step++) {
            actions.projectSession(current);
            current = switch (current.route()) {
                case "STEP" -> actions.materialize(current, "materialize-" + step);
                case "PROVIDER" -> actions.provider(current, "provider-" + step);
                case "ADMISSION" -> actions.admission(current, "admission-" + step);
                case "TOOL" -> actions.tool(current, "tool-" + step);
                case "FINALIZATION" -> actions.finalization(current, "finalization-" + step);
                default -> throw new AssertionError("Unexpected route: " + current.route());
            };
        }
        assertThat(current.done()).isTrue();
        assertThat(actions.frame(current).outcome().termination()).isEqualTo(RunTermination.COMPLETED);
        actions.finish(current);
        actions.finish(current);
        assertThat(model.requests()).hasSize(2);
    }
}
