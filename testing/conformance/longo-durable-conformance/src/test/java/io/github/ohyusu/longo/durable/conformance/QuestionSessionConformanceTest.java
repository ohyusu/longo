package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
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
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentQuestionBinding;
import io.github.ohyusu.longo.durable.DurableAgentSessionBinding;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.admission.PostgresDurableAgentInbox;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The public inbox and Session projection survive replacement of every Host-owned adapter.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class QuestionSessionConformanceTest {
    @TempDir
    Path directory;

    @BeforeAll
    static void schema() {
        DurablePostgresFixture.migrate(DurablePostgresFixture.fromEnvironment());
    }

    @ParameterizedTest(name = "{0}: question answer resumes the original Run and Session suffix")
    @EnumSource(ProcessRuntimeMode.class)
    void waitingQuestionSurvivesHostRestartAndProjectsOneSessionSuffix(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, directory, Duration.ofMinutes(2));
        RunId run = RunId.of(UUID.randomUUID().toString());
        PostgresDurableAgentInbox.PendingQuestion waiting;
        try (var first = fixture.host()) {
            var prepared = first.agents().prepare(run, fixture.deployment(), request(), Instant.now());
            first.agents().start(prepared);
            first.start();
            DurableAgentFaultFixture.await(() -> !fixture.inbox().pendingQuestions(run).isEmpty(), "question Wait");
            waiting = fixture.inbox().pendingQuestions(run).get(0);
            assertThat(fixture.model.requests()).hasSize(1);
            assertThat(fixture.calls).hasValue(0);
        }
        try (var resumed = fixture.host()) {
            var inbox = fixture.inbox();
            assertThat(inbox.pendingQuestions(run)).containsExactly(waiting);
            var body = resumed.agents().questionRequest(run, waiting.requestRef(), waiting.deadline());
            assertThat(body.question()).isEqualTo("Choose a destination");
            assertThat(body.options()).containsExactly("alpha", "beta");
            assertThatThrownBy(() -> inbox.answer(run, waiting.eventId(), new DurableQuestionAnswer("other", "user"),
                    resumed.agents()))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> inbox.answer(RunId.of(UUID.randomUUID().toString()), waiting.eventId(),
                    new DurableQuestionAnswer("alpha", "user"), resumed.agents()))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(inbox.pendingQuestions(run)).containsExactly(waiting);
            inbox.answer(run, waiting.eventId(), new DurableQuestionAnswer("alpha", "user"), resumed.agents());
            resumed.start();
            awaitCompleted(resumed, run);
            assertThat(inbox.pendingQuestions(run)).isEmpty();
            assertThatThrownBy(() -> inbox.answer(run, waiting.eventId(), new DurableQuestionAnswer("beta", "user"),
                    resumed.agents()))
                .isInstanceOf(RuntimeException.class);
        }
        fixture.verifySession(run, "alpha");
        try (var observer = fixture.host()) {
            assertThat(observer.agents().result(run)).isInstanceOf(DurableAgentResult.Completed.class);
        }
        fixture.verifySession(run, "alpha");
    }

    @ParameterizedTest(name = "{0}: native question expiry resumes after Host absence")
    @EnumSource(ProcessRuntimeMode.class)
    void questionExpiresAcrossHostAbsenceWithoutDispatchingItsTool(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, directory, Duration.ofSeconds(2));
        RunId run = RunId.of(UUID.randomUUID().toString());
        Instant deadline;
        try (var first = fixture.host()) {
            first.agents().start(first.agents().prepare(run, fixture.deployment(), request(), Instant.now()));
            first.start();
            DurableAgentFaultFixture.await(() -> !fixture.inbox().pendingQuestions(run).isEmpty(), "question Wait");
            deadline = fixture.inbox().pendingQuestions(run).get(0).deadline();
        }
        DurableAgentFaultFixture.await(() -> !Instant.now().isBefore(deadline), "question deadline");
        try (var resumed = fixture.host()) {
            resumed.start();
            awaitCompleted(resumed, run);
            fixture.inbox().expireDue(resumed.agents());
            assertThat(fixture.inbox().pendingQuestions(run)).isEmpty();
        }
        fixture.verifySession(run, "expired");
    }

    @ParameterizedTest(name = "{0}: corrupt Inbox does not own native Wait expiry")
    @EnumSource(ProcessRuntimeMode.class)
    void unreadableInboxPromptCannotPreventNativeWaitExpiryOrDispatchItsTool(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, directory, Duration.ofSeconds(5));
        RunId run = RunId.of(UUID.randomUUID().toString());
        PostgresDurableAgentInbox.PendingQuestion waiting;
        try (var first = fixture.host()) {
            first.agents().start(first.agents().prepare(run, fixture.deployment(), request(), Instant.now()));
            first.start();
            DurableAgentFaultFixture.await(() -> !fixture.inbox().pendingQuestions(run).isEmpty(), "question Wait");
            waiting = fixture.inbox().pendingQuestions(run).get(0);
        }
        try (var connection = DurablePostgresFixture.fromEnvironment().getConnection();
                var update = connection.prepareStatement(
                        "UPDATE cfa_durable_inbox SET encrypted_payload=? WHERE tenant=? AND event_id=?")) {
            update.setBytes(1, new byte[] {1});
            update.setString(2, fixture.tenant);
            update.setObject(3, waiting.eventId());
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
        DurableAgentFaultFixture.await(() -> !Instant.now().isBefore(waiting.deadline()), "question deadline");
        try (var resumed = fixture.host()) {
            resumed.start();
            awaitCompleted(resumed, run);
            DurableAgentFaultFixture.await(() -> !resumed.interactionDeliveryHealthy(), "corrupt Inbox health");
            assertThat(resumed.interactionDeliveryFailure().orElseThrow()).contains(waiting.eventId().toString());
            try (var connection = DurablePostgresFixture.fromEnvironment().getConnection();
                    var query = connection.prepareStatement(
                            "SELECT i.resolved,w.status,w.resolution_kind FROM cfa_durable_inbox i "
                            + "JOIN cf_durable_wait w ON w.run_id=? AND w.element_id='userQuestion' "
                            + "WHERE i.tenant=? AND i.event_id=?")) {
                query.setObject(1, UUID.fromString(run.value()));
                query.setString(2, fixture.tenant);
                query.setObject(3, waiting.eventId());
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getBoolean("resolved")).isFalse();
                    assertThat(rows.getString("status")).isEqualTo("RESOLVED");
                    assertThat(rows.getString("resolution_kind")).isEqualTo("TIMED_OUT");
                    assertThat(rows.next()).isFalse();
                }
            }
        }
        fixture.verifySession(run, "expired");
    }

    private static void awaitCompleted(DurableAgentHost host, RunId run) throws Exception {
        DurableAgentFaultFixture.await(() -> !(host.agents().result(run) instanceof DurableAgentResult.NotCompleted),
                "question Run completion");
        assertThat(host.agents().result(run)).isInstanceOf(DurableAgentResult.Completed.class);
        assertThat(((DurableAgentResult.Completed) host.agents().result(run)).result().termination())
            .isEqualTo(RunTermination.COMPLETED);
    }

    private static AgentRequest request() {
        return new AgentRequest(List.of(AgentMessage.user(MessageId.of("new-input"), "Go")), Map.of(),
                RunLimits.builder().maxProviderTurns(2).maxDuration(Duration.ofMinutes(3)).build());
    }

    private static final class Fixture {
        private final String tenant = UUID.randomUUID().toString();
        private final SessionId session = SessionId.of(UUID.randomUUID().toString());
        private final Path directory;
        private final ProcessRuntimeMode mode;
        private final Duration answerWindow;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger contextCalls = new AtomicInteger();
        private final ScriptedModel model = new ScriptedModel("question-model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("question"), "",
                    List.of(
                            new ToolCall(ToolCallId.of("question-call"), "ask_user",
                                    "{\"question\":\"Choose a destination\",\"options\":[\"alpha\"," + "\"beta\"],\"allowFreeText\":false}")))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("final"), "Done", List.of())));

        Fixture(ProcessRuntimeMode mode, Path directory, Duration answerWindow) {
            this.mode = mode;
            this.directory = directory;
            this.answerWindow = answerWindow;
            var previous = RunId.of("previous");
            new FileSessionStore(directory)
                .append(session, 0,
                        List.of(new SessionEntry(1, previous, AgentMessage.user(MessageId.of("old-input"), "Earlier"),
                                        Instant.now(), Map.of()),
                                new SessionEntry(2, previous,
                                        AgentMessage.assistant(MessageId.of("old-answer"), "Earlier answer", List.of()),
                                        Instant.now(), Map.of())))
                .toCompletableFuture()
                .join();
        }

        DurableAgentDeployment deployment() {
            Tool tool = Tool
                .builder("ask_user")
                .description("Ask the user")
                .effect(EffectKind.READ_ONLY)
                .inputSchema("{\"type\":\"object\",\"required\":[\"question\"]}")
                .outputSchema(
                        "{\"type\":\"object\",\"required\":[\"answer\"],\"properties\":" + "{\"answer\":{\"type\":\"string\"}}}")
                .synchronous((input, context) -> {
                    throw new AssertionError("Question executor dispatched");
                })
                .build();
            Agent agent = Agent
                .builder()
                .id("question-session")
                .version("1")
                .instructions("Ask, then answer")
                .model(model)
                .tool(tool)
                .build();
            var identity = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var binding =
                    DurableToolBinding.manual(new ResolvedTool(identity, tool), "b".repeat(64), (input, context) -> {
                calls.incrementAndGet();
                return ToolResult.success("wrong");
            });
            ContextContributor context = new ContextContributor() {
                public ContributionIdentity identity() {
                    return ContributionIdentity.of("session-context", "1");
                }

                public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                    assertThat(step.sessionId()).contains(session);
                    contextCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(List.of());
                }
            };
            return new DurableAgentDeployment(agent, AgentHarness.builder().contextContributor(context).build(),
                    "0".repeat(64), List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)),
                    Optional.of(DurableAgentSessionBinding.atSnapshot(session, new FileSessionStore(directory), 2, 2)),
                    Optional.of(new DurableAgentQuestionBinding(identity, "ask_user", answerWindow)));
        }

        PostgresDurableAgentInbox inbox() {
            return new PostgresDurableAgentInbox(DurablePostgresFixture.fromEnvironment(), tenant,
                    new SecretKeySpec(new byte[32], "AES"));
        }

        DurableAgentHost host() {
            var deployment = deployment();
            return new DurableAgentHost(new PostgresDurableStore(DurablePostgresFixture.fromEnvironment()),
                    new PostgresDurableEvidenceStore(DurablePostgresFixture.fromEnvironment(), tenant, 5),
                    digest -> digest.value().equals(DurableAgentBindingIdentity.create(deployment).digest())
                    ? Optional.of(deployment)
                    : Optional.empty(), inbox(), Clock.systemUTC(),
                    config -> config
                        .runtimeMode(mode)
                        .worker(
                                new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                                        Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                        .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(100), 100)),
                    "e".repeat(64), DurableAgentPublication.NONE);
        }

        void verifySession(RunId run, String result) {
            var entries = new FileSessionStore(directory)
                .page(SessionCursor.start(session), 100)
                .toCompletableFuture()
                .join()
                .entries();
            assertThat(entries).hasSize(6);
            assertThat(entries.subList(2, entries.size())).allMatch(entry -> entry.runId().equals(run));
            assertThat(entries.stream().map(entry -> entry.message().role()))
                .containsExactly(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER, MessageRole.ASSISTANT,
                        MessageRole.TOOL, MessageRole.ASSISTANT);
            assertThat(entries.get(4).message().toolResultPayload().orElseThrow().requireTextOnly()).contains(result);
            assertThat(model.requests()).hasSize(2);
            assertThat(calls).hasValue(0);
            assertThat(contextCalls).hasValue(2);
        }
    }
}
