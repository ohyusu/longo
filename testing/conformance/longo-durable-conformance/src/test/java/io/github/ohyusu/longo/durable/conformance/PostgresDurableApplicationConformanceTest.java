package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol;
import org.assertj.core.api.Assertions;
import org.postgresql.ds.PGSimpleDataSource;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission;
import io.github.ohyusu.longo.durable.admission.DurableAgentBackgroundJob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentQuestionBinding;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission.State;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DefaultDurableProcessEngine;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessModelType;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Official application assembly exercised with actual Agent workers and PostgreSQL recovery.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_APPLICATION_TEST_URL", matches = ".+")
class PostgresDurableApplicationConformanceTest {
    static DataSource database;

    @BeforeAll
    static void schema() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("LONGO_DURABLE_APPLICATION_TEST_URL"));
        source.setUser(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_PASSWORD", ""));
        source.setConnectTimeout(3);
        source.setSocketTimeout(10);
        database = source;
        DurablePostgresFixture.migrate(database);
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void directCommandsWithoutDeadlinesAdmitAndReplayWithoutCreatingQueueEntries(ProcessRuntimeMode mode)
            throws Exception {
        Fixture fixture = new Fixture(mode, false, ProcessStopPolicy.waitConfirmed());
        var admitted = new ArrayList<ProcessRunId>();
        try (AutoCloseable cleanup = () -> cancelAndProjectNeverStarted(fixture, admitted)) {
            for (String session : new String[] {null, "session"}) {
                var original = fixture.command(session == null ? "no-deadline-stateless" : "no-deadline-session", session);
                var command = new DurableAgentCommand(original.requestId(), original.definitionDigest(), original.request(),
                        original.sessionId(), original.historyHead(), null);
                DurableAgentReceipt receipt;
                try (var application = fixture.application()) {
                    receipt = application.submit(command);
                    admitted.add(receipt.runId());
                    assertThat(application.submissions().lookup(command.requestId())).isEmpty();
                    assertThat(application.protocol().lookup(command.requestId(), command.encode())).contains(receipt);
                    assertThat(application.submit(command)).isEqualTo(receipt);
                }
                try (var restarted = fixture.application(binding -> Optional.empty())) {
                    assertThat(restarted.submit(command)).isEqualTo(receipt);
                    assertThat(restarted.submissions().lookup(command.requestId())).isEmpty();
                }
            }
            try (var application = fixture.application()) {
                var command = fixture.command("explicit-deadline-control", null);
                var receipt = application.submit(command);
                admitted.add(receipt.runId());
                assertThat(receipt).isNotNull();
                assertThat(application.submissions().lookup(command.requestId())).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void aDetachedChildWithoutADeadlineUsesDirectAdmissionWithoutAQueue(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, false, ProcessStopPolicy.waitConfirmed());
        var admitted = new ArrayList<ProcessRunId>();
        try (AutoCloseable cleanup = () -> cancelAndProjectNeverStarted(fixture, admitted)) {
            try (var application = fixture.application()) {
                var parent = application.submit(fixture.command("parent-control", null));
                admitted.add(parent.runId());
                var original = fixture.command("child-without-deadline", null);
                var child = new DurableAgentCommand(original.requestId(), original.definitionDigest(), original.request(),
                        null, null, null);
                var job =
                        application
                    .background()
                    .start(RunId.of(parent.runId().value()), "detached", child, fixture.session);
                admitted.add(new ProcessRunId(job.jobRef().value()));
                assertThat(application.submissions().lookup(child.requestId())).isEmpty();
                assertThat(application
                    .background()
                    .start(RunId.of(parent.runId().value()), "detached", child, fixture.session))
                    .isEqualTo(job);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void restartedApplicationBuildsSecondProviderRequestFromLegalFrozenHistory(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, false);
        fixture.model.enqueue(completed("first_answer")).enqueue(completed("second_answer"));
        DurableAgentCommand first = fixture.command("first", "session");
        DurableAgentReceipt firstReceipt;
        long firstHead;
        try (var application = fixture.application()) {
            firstReceipt = application.submit(first);
            assertThat(fixture.model.requests()).isEmpty();
            application.start();
            awaitSettled(application, firstReceipt.runId());
            firstHead = application.protocol().sessionHead(fixture.session);
            assertThat(application.history().capture(fixture.session, 100).messages())
                .containsExactly(user("first"), answer("first_answer"));
        }
        try (var restarted = fixture.application()) {
            assertThat(restarted.submit(first)).isEqualTo(firstReceipt);
            DurableAgentReceipt next = restarted.submit(fixture.command("second", "session"));
            restarted.start();
            awaitSettled(restarted, next.runId());
            assertThat(fixture.model.requests()).hasSize(2);
            var request = fixture.model.requests().get(1);
            assertThat(request.messages().subList(1, request.messages().size()))
                .containsExactly(user("first"), answer("first_answer"), user("second"));
            AgentTranscript.effectiveModelContext(request.messages());
            assertThat(restarted.history().atSnapshot(fixture.session, firstHead, 100).messages())
                .containsExactly(user("first"), answer("first_answer"));
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void boundedCancellationOfRealQuestionRunDoesNotPoisonNextProviderRequest(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, true);
        fixture.model
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("open_question"), "",
                    List.of(new ToolCall(ToolCallId.of("question_call"), "ask_user", questionArguments())))))
            .enqueue(completed("next_answer"));
        DurableAgentReceipt first;
        try (var application = fixture.application()) {
            first = application.submit(fixture.command("question", "session"));
            application.start();
            DurableAgentFaultFixture.await(() -> fixture.store.findRun(first.runId()).orElseThrow().status() == ProcessRunStatus.WAITING
                    && fixture.store
                                .listEmissions(first.runId(), 0, 256)
                                .items()
                                .stream()
                                .anyMatch(fact -> new String(fact.payload().payload(), StandardCharsets.UTF_8)
                                    .contains("open_question")), "real Agent question Wait");
            application
                .scoped(action -> true)
                .cancel(RunId.of(first.runId().value()));
            awaitSettled(application, first.runId());
            assertThat(fixture.store.findRun(first.runId()).orElseThrow().status()).isEqualTo(
                    ProcessRunStatus.CANCELLED);
            assertThat(application.history().capture(fixture.session, 100).messages()).containsExactly(user("question"));
            assertThat(application
                .protocol()
                .sessionFacts(fixture.session, 0, 256)
                .stream()
                .map(fact -> new String(fact.fact().payload().payload(), StandardCharsets.UTF_8)))
                .anyMatch(value -> value.contains("open_question"));
        }
        try (var restarted = fixture.application()) {
            DurableAgentReceipt next = restarted.submit(fixture.command("next", "session"));
            restarted.start();
            awaitSettled(restarted, next.runId());
            assertThat(fixture.model.requests()).hasSize(2);
            var request = fixture.model.requests().get(1);
            assertThat(request.messages().subList(1, request.messages().size())).containsExactly(user("question"),
                    user("next"));
            AgentTranscript.effectiveModelContext(request.messages());
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void queuedInputsSurviveRestartAndEachUsesHistoryOfThePrecedingAppliedRun(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, false);
        fixture.model.enqueue(completed("first_answer")).enqueue(completed("second_answer"));
        DurableAgentCommand first = fixture.command("first", "session");
        DurableAgentCommand second = fixture.command("second", "session");
        try (var application = fixture.application()) {
            application.enqueue(first, first.deadline());
            application.enqueue(second, second.deadline());
            assertThat(application.protocol().sessionHead(fixture.session)).isZero();
            assertThat(fixture.model.requests()).isEmpty();
        }
        try (var restarted = fixture.application()) {
            restarted.start();
            DurableAgentFaultFixture.await(() -> restarted
                        .submissions()
                        .lookup(second.requestId())
                        .orElseThrow()
                        .state() == State.APPLIED, "second queued input application");
            var secondSubmission = restarted.submissions().lookup(second.requestId()).orElseThrow();
            awaitSettled(restarted, secondSubmission.runId());
            assertThat(fixture.model.requests()).hasSize(2);
            var secondRequest = fixture.model.requests().get(1);
            assertThat(secondRequest.messages().subList(1, secondRequest.messages().size()))
                .containsExactly(user("first"), answer("first_answer"), user("second"));
            assertThat(secondSubmission.appliedHistoryHead()).isEqualTo(secondSubmission.appliedSessionHead()).isPositive();
            assertThat(restarted.enqueue(second, second.deadline()).runId()).isEqualTo(secondSubmission.runId());
            assertThat(restarted.lastDeliveryFailure()).isEmpty();
        }
    }

    @Test
    void originalAdmissionReplaysBeforeHistoricalDefinitionResolution() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(completed("answer"));
        DurableAgentCommand command = fixture.command("original", "session");
        DurableAgentReceipt receipt;
        try (var application = fixture.application()) {
            receipt = application.submit(command);
            application.start();
            awaitSettled(application, receipt.runId());
        }
        try (var unavailable = fixture.application(digest -> Optional.empty())) {
            assertThat(unavailable.submit(command)).isEqualTo(receipt);
            assertThatThrownBy(() -> unavailable.submit(fixture.command("new", "session")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("definition");
        }
    }

    @Test
    void backgroundHandoffSurvivesRestartAndNotificationDoesNotBecomeUserHistory() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(completed("parent_answer")).enqueue(completed("child_answer"));
        DurableAgentReceipt parent;
        try (var application = fixture.application()) {
            parent = application.submit(fixture.command("parent", "session"));
            application.start();
            awaitSettled(application, parent.runId());
        }
        DurableAgentCommand child = fixture.command("child", null);
        DurableAgentBackgroundJob job;
        long head;
        try (var accepting = fixture.application()) {
            head = accepting.protocol().sessionHead(fixture.session);
            job = accepting.background().start(RunId.of(parent.runId().value()), "delegation", child, fixture.session);
            assertThat(accepting
                .background()
                .start(RunId.of(parent.runId().value()), "delegation", child, fixture.session))
                .isEqualTo(job);
            assertThat(fixture.model.requests()).hasSize(1);
        }
        try (var restarted = fixture.application()) {
            restarted.start();
            DurableAgentFaultFixture.await(() -> !restarted
                        .background()
                        .notifications(fixture.session, 0, 10)
                        .isEmpty(), "background notification after restart");
            var notice = restarted.background().notifications(fixture.session, 0, 10).get(0);
            assertThat(notice.job()).isEqualTo(job);
            assertThat(notice.terminalKind()).isEqualTo("COMPLETED");
            assertThat(notice.acknowledgedAt()).isNull();
            assertThat(restarted.protocol().sessionHead(fixture.session)).isEqualTo(head);
            assertThat(restarted.history().capture(fixture.session, 100).messages())
                .containsExactly(user("parent"), answer("parent_answer"));
            restarted.background().acknowledge(job.jobRef());
            var acknowledged = restarted.background().notifications(fixture.session, 0, 10).get(0);
            restarted.background().acknowledge(job.jobRef());
            assertThat(restarted.background().notifications(fixture.session, 0, 10).get(0)).isEqualTo(acknowledged);
            assertThat(acknowledged.acknowledgedAt()).isNotNull();
            assertThat(fixture.model.requests()).hasSize(2);
        }
        try (var unavailable = fixture.application(binding -> Optional.empty())) {
            assertThat(unavailable
                .background()
                .start(RunId.of(parent.runId().value()), "delegation", child, fixture.session))
                .isEqualTo(job);
        }
    }

    @Test
    void completionOrderDefinesNotificationCursorSoLateOlderJobIsNeverLost() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, true);
        fixture.model
            .enqueue(completed("parent_answer"))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("slow_question"), "",
                    List.of(new ToolCall(ToolCallId.of("slow_call"), "ask_user", "{\"question\":\"Continue?\"}")))))
            .enqueue(completed("fast_answer"));
        try (var application = fixture.application()) {
            var parent = application.submit(fixture.command("parent", "session"));
            application.start();
            awaitSettled(application, parent.runId());
            var slow = application
                .background()
                .start(RunId.of(parent.runId().value()), "slow", fixture.command("slow", null), fixture.session);
            DurableAgentFaultFixture.await(() -> fixture.store
                        .findRun(new ProcessRunId(slow.jobRef().value()))
                        .orElseThrow()
                        .status() == ProcessRunStatus.WAITING
                    && fixture.store
                                .listEmissions(new ProcessRunId(slow.jobRef().value()), 0, 256)
                                .items()
                                .stream()
                                .anyMatch(fact -> new String(fact.payload().payload(), StandardCharsets.UTF_8)
                                    .contains("slow_question")), "slow background Wait");
            var fast = application
                .background()
                .start(RunId.of(parent.runId().value()), "fast", fixture.command("fast", null), fixture.session);
            DurableAgentFaultFixture.await(() -> !application
                        .background()
                        .notifications(fixture.session, 0, 10)
                        .isEmpty(), "fast background notification");
            var first = application.background().notifications(fixture.session, 0, 10);
            assertThat(first).hasSize(1);
            assertThat(first.get(0).job()).isEqualTo(fast);
            long cursor = first.get(0).sequence();
            application.scoped(action -> true).cancel(slow.jobRef());
            DurableAgentFaultFixture.await(() -> !application
                        .background()
                        .notifications(fixture.session, cursor, 10)
                        .isEmpty(), "older job completion after notification cursor");
            var later = application.background().notifications(fixture.session, cursor, 10);
            assertThat(later).hasSize(1);
            assertThat(later.get(0).job()).isEqualTo(slow);
            assertThat(later.get(0).terminalKind()).isEqualTo("CANCELLED");
            assertThat(later.get(0).sequence()).isGreaterThan(cursor);
            assertThat(fixture.model.requests()).hasSize(3);
            assertThat(application.history().capture(fixture.session, 100).messages())
                .containsExactly(user("parent"), answer("parent_answer"));
        }
    }

    @Test
    void applicationRejectsAnotherExecutionScopeAndScopedFacadeChecksCurrentPermission() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(completed("answer"));
        try (var application = fixture.application()) {
            var allowed = new AtomicBoolean(true);
            var service = application.scoped(action -> allowed.get());
            var receipt = application.submit(fixture.command("allowed", "session"));
            assertThat(service.getRun(RunId.of(receipt.runId().value()))).isPresent();
            allowed.set(false);
            assertThatThrownBy(() -> service.getRun(RunId.of(receipt.runId().value()))).isInstanceOf(
                    SecurityException.class);
            assertThatThrownBy(() -> service.cancel(RunId.of(receipt.runId().value()))).isInstanceOf(
                    SecurityException.class);
            assertThatThrownBy(() -> new PostgresDurableAgentApplication(database, "other-execution-scope", new byte[32],
                    binding -> Optional.of(fixture.deployment), "e".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
            byte[] changedKey = new byte[32];
            changedKey[0] = 1;
            assertThatThrownBy(() -> new PostgresDurableAgentApplication(database, fixture.scope, changedKey,
                    binding -> Optional.of(fixture.deployment), "e".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
            application.start();
            awaitSettled(application, receipt.runId());
        }
    }

    @Test
    void unavailableFirstSessionCannotStarveLaterSessionWhenSweepBatchIsOne() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(completed("ready_answer"));
        var waiting = fixture.command("waiting", "session");
        var unavailable = new DurableAgentCommand(waiting.requestId(), "f".repeat(64), waiting.request(),
                waiting.sessionId(), null, waiting.deadline());
        var ready = fixture.command("ready", "session");
        ready = new DurableAgentCommand(ready.requestId(), ready.definitionDigest(), ready.request(),
                fixture.session + "_later", null, ready.deadline());
        var selected = ready;
        try (var application = fixture.application(binding -> binding.value().equals(fixture.digest)
                ? Optional.of(fixture.deployment)
                : Optional.empty(), 1)) {
            application.enqueue(unavailable, unavailable.deadline());
            application.enqueue(selected, selected.deadline());
            application.recoverOnce();
            assertThat(application.submissions().lookup(unavailable.requestId()).orElseThrow().state()).isEqualTo(
                    State.PENDING);
            application.recoverOnce();
            var applied = application.submissions().lookup(selected.requestId()).orElseThrow();
            assertThat(applied.state()).isEqualTo(State.APPLIED);
            application.start();
            awaitSettled(application, applied.runId());
            application.submissions().withdraw(unavailable.requestId(), unavailable.encode());
            assertThat(fixture.model.requests()).hasSize(1);
        }
    }

    @Test
    void recoveredQueuedInputIsRetriedWhileNewSessionsKeepArriving() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        var available = new AtomicBoolean(false);
        var accepted = new ArrayList<DurableAgentCommand>();
        var old = fixture.command("recovered", "session");
        accepted.add(old);
        try (var application =
                fixture.application(binding -> available.get() ? Optional.of(fixture.deployment) : Optional.empty(), 1)) {
            application.enqueue(old, old.deadline());
            application.recoverOnce();
            assertThat(application.submissions().lookup(old.requestId()).orElseThrow().state()).isEqualTo(State.PENDING);
            available.set(true);
            for (int index = 0; index < 12; index++) {
                var original = fixture.command("arrival_" + index, "session");
                var next = new DurableAgentCommand(original.requestId(), original.definitionDigest(), original.request(),
                        fixture.session + "_arrival_" + index, null, original.deadline());
                accepted.add(next);
                application.enqueue(next, next.deadline());
                application.recoverOnce();
                if (index >= 1) {
                    assertThat(application.submissions().lookup(old.requestId()).orElseThrow().state())
                        .as("Recovered input must be revisited while arrivals continue")
                        .isEqualTo(State.APPLIED);
                }
            }
            var runs = new ArrayList<ProcessRunId>();
            for (var command : accepted) {
                var submission = application.submissions().lookup(command.requestId()).orElseThrow();
                if (submission.state() == State.PENDING) {
                    application.submissions().withdraw(command.requestId(), command.encode());
                } else {
                    runs.add(submission.runId());
                    application
                        .scoped(action -> true)
                        .cancel(RunId.of(submission.runId().value()));
                }
            }
            application.start();
            for (var run : runs) {
                awaitSettled(application, run);
            }
            assertThat(fixture.model.requests()).isEmpty();
        }
    }

    @Test
    void recoveredProjectionIsRetriedWhileNewCompletedRunsKeepArriving() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        long identityPrefix = UUID.randomUUID().getMostSignificantBits();
        try (var application = fixture.application(binding -> Optional.of(fixture.deployment), 1);
                var nativeEngine = (DefaultDurableProcessEngine) DurableProcessEngineFactory.create(DurableProcessEngineConfig
            .builder(fixture.store)
            .extensionResources(DurablePostgresFixture.controlOnlyResources(database, java.util.UUID.randomUUID().toString()))
            .worker(
                    new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(30), Duration.ofMillis(100),
                            Duration.ofSeconds(1), 100, 16, 1, 1, 1))
            .build())) {
            var old = sealProjection(fixture, application, nativeEngine, new UUID(identityPrefix, 1));
            var fact = fixture.store.listEmissions(old, 0, 10).items().get(0);
            try (var connection = database.getConnection();
                    var delete =
                    connection.prepareStatement(
                            "DELETE FROM public.cf_durable_emission WHERE run_id=? AND emission_seq=1")) {
                delete.setObject(1, UUID.fromString(old.value()));
                assertThat(delete.executeUpdate()).isOne();
            }
            application.recoverOnce();
            assertThat(application.protocol().inspect(old).orElseThrow().settled()).isFalse();
            assertThat(application.lastDeliveryFailure()).isPresent();
            try (var connection = database.getConnection();
                    var restore =
                    connection.prepareStatement("INSERT INTO public.cf_durable_emission VALUES (?,1,?,?,?)")) {
                restore.setObject(1, UUID.fromString(old.value()));
                restore.setString(2, fact.schema());
                restore.setBytes(3, fact.payload().bytes());
                restore.setString(4, fact.digest());
                assertThat(restore.executeUpdate()).isOne();
            }
            var runs = new ArrayList<ProcessRunId>();
            runs.add(old);
            for (int index = 0; index < 12; index++) {
                runs.add(sealProjection(fixture, application, nativeEngine, new UUID(identityPrefix, index + 2)));
                application.recoverOnce();
                if (index >= 1) {
                    assertThat(application.protocol().inspect(old).orElseThrow().settled())
                        .as("Recovered projection must be revisited while new terminal Runs arrive")
                        .isTrue();
                }
            }
            for (int count = 0; count < runs.size() + 2; count++) {
                application.recoverOnce();
            }
            for (var run : runs) {
                assertThat(application.protocol().inspect(run).orElseThrow().settled()).isTrue();
            }
        }
    }

    private static ProcessRunId sealProjection(Fixture fixture, PostgresDurableAgentApplication application,
            DefaultDurableProcessEngine engine, UUID identity) {
        var definition = ProcessDefinition.inline(ProcessModelType.TBBPM, "application-projection-fairness",
                """
                <bpm code="application-projection-fairness" name="Projection">
                  <start id="start"><transition to="end"/></start><end id="end"/>
                </bpm>
                """);
        var fact = new DurableStore.Emission("conformance.fact/v1",
                new DurableStore.Envelope("publication".getBytes(StandardCharsets.UTF_8)));
        var run = new ProcessRunId(identity.toString());
        var prepared = new PostgresDurableAgentProtocol.PreparedAdmission(PostgresDurableAdmission
                    .bind(engine)
                    .prepare(run, definition, Map.of()), fact);
        new PostgresDurableAgentProtocol(fixture.scope,
                PostgresDurableAdmission.bind(engine))
            .submit(identity.toString(), identity.toString().getBytes(StandardCharsets.UTF_8), Optional.empty(), () -> prepared);
        var claim = fixture.store
            .claimRun(new DurableStore.RunClaimRequest("projection-fairness", Duration.ofSeconds(3)))
            .orElseThrow();
        assertThat(claim.lease().runId()).isEqualTo(run);
        assertThat(fixture.store.commitTurn(claim.lease(),
                new DurableStore.TurnCommit(List.of(), List.of(),
                        new DurableStore.SucceededTurn(new DurableStore.Envelope("{}".getBytes(StandardCharsets.UTF_8))),
                        List.of(fact))))
            .isTrue();
        return run;
    }

    @Test
    void invalidRetainedCommandIsRejectedAndNextQueuedInputCanProceed() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(completed("ready_answer"));
        var invalid = fixture.command("invalid", "session");
        var next = fixture.command("next", "session");
        try (var application = fixture.application()) {
            application
                .submissions()
                .accept(new DurableAgentSubmission.Request(invalid.requestId(),
                                invalid.encode(), fixture.session, null, fixture.digest,
                                "malformed-json".getBytes(StandardCharsets.UTF_8), invalid.deadline(),
                                invalid.deadline()), 16);
            application.enqueue(next, next.deadline());
            application.recoverOnce();
            assertThat(application.submissions().lookup(invalid.requestId()).orElseThrow().state()).isEqualTo(
                    State.REJECTED);
            application.recoverOnce();
            var applied = application.submissions().lookup(next.requestId()).orElseThrow();
            assertThat(applied.state()).isEqualTo(State.APPLIED);
            application.start();
            awaitSettled(application, applied.runId());
            assertThat(fixture.model.requests()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 100})
    void fixedHeadInsideSettledRunIsRejectedAndNextQueuedInputProceedsEvenWithoutHistoryBudget(int inputBudget)
            throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(completed("first_answer")).enqueue(completed("next_answer"));
        try (var application = fixture.application()) {
            var first = application.submit(fixture.command("first", "session"));
            application.start();
            awaitSettled(application, first.runId());
            application.stop();
            long head = application.protocol().sessionHead(fixture.session);
            assertThat(head).isGreaterThan(first.inputPosition());
            var original = fixture.command("invalid_head", "session");
            var invalid = new DurableAgentCommand(original.requestId(), original.definitionDigest(),
                    original
                        .request()
                        .withLimits(RunLimits
                            .builder()
                            .maxProviderTurns(1)
                            .maxDuration(Duration.ofMinutes(3))
                            .maxInputMessages(inputBudget)
                            .build()), original.sessionId(), first.inputPosition(), original.deadline());
            var next = fixture.command("next", "session");
            application.enqueue(invalid, invalid.deadline());
            application.enqueue(next, next.deadline());

            application.recoverOnce();
            var rejected = application.submissions().lookup(invalid.requestId()).orElseThrow();
            assertThat(rejected.state()).as("Recovery failure: %s", application.lastDeliveryFailure()).isEqualTo(
                    State.REJECTED);
            assertThat(rejected.reason()).isEqualTo("INVALID_HISTORY_HEAD");
            assertThat(rejected.runId()).isNull();
            assertThat(application.protocol().lookup(invalid.requestId(), invalid.encode())).isEmpty();
            assertThat(application.protocol().sessionHead(fixture.session)).isEqualTo(head);
            assertThat(fixture.model.requests()).hasSize(1);
            assertThat(application.enqueue(invalid, invalid.deadline())).isEqualTo(rejected);

            application.recoverOnce();
            var applied = application.submissions().lookup(next.requestId()).orElseThrow();
            assertThat(applied.state()).isEqualTo(State.APPLIED);
            assertThat(applied.appliedHistoryHead()).isEqualTo(head);
            application.start();
            awaitSettled(application, applied.runId());
            assertThat(fixture.model.requests()).hasSize(2);
            var second = fixture.model.requests().get(1).messages();
            assertThat(second.subList(1, second.size())).containsExactly(user("first"), answer("first_answer"),
                    user("next"));
        }
    }

    @Test
    void absoluteDeadlineCannotIncreaseTheDeclaredInvocationDuration() {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        var original = fixture.command("future", "session");
        var invalid = new DurableAgentCommand(original.requestId(), original.definitionDigest(), original.request(),
                original.sessionId(), null, Instant.now().plus(Duration.ofDays(1)));
        try (var application = fixture.application()) {
            assertThatThrownBy(() -> application.submit(invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duration budget");
            assertThatThrownBy(() -> application.enqueue(invalid, invalid.deadline()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duration budget");
            assertThat(application.protocol().lookup(invalid.requestId(), invalid.encode())).isEmpty();
            assertThat(application.submissions().lookup(invalid.requestId())).isEmpty();
        }
    }

    @Test
    void fixedHistoryFitsTheRemainingInputBudgetIncludingSystemAndNewInput() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(completed("old_answer")).enqueue(completed("new_answer"));
        try (var application = fixture.application()) {
            var first = application.submit(fixture.command("old", "session"));
            application.start();
            awaitSettled(application, first.runId());
            var original = fixture.command("new", "session");
            var limited = new DurableAgentCommand(original.requestId(), original.definitionDigest(),
                    new AgentRequest(original.request().messages(), Map.of(),
                            RunLimits.builder().maxProviderTurns(1).maxDuration(Duration.ofMinutes(3)).maxInputMessages(
                                    3).build()), original.sessionId(), null, original.deadline());
            var next = application.submit(limited);
            awaitSettled(application, next.runId());
            assertThat(fixture.model.requests()).hasSize(2);
            assertThat(fixture.model.requests().get(1).messages()).hasSize(3);
            assertThat(fixture.model.requests().get(1).messages().subList(1, 3)).containsExactly(answer("old_answer"),
                    user("new"));
        }
    }

    @Test
    void closedApplicationCannotAcceptNewExecutionOrQueuedObligations() {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        var application = fixture.application();
        var command = fixture.command("closed", "session");
        application.close();
        assertThatThrownBy(() -> application.submit(command))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");
        assertThatThrownBy(() -> application.enqueue(command, command.deadline()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");
        assertThatThrownBy(() -> application
            .background()
            .start(RunId.of(UUID.randomUUID().toString()), "closed", fixture.command("child", null), fixture.session))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");
        assertThat(application.isRunning()).isFalse();
        application.close();
    }

    @Test
    void repeatedCloseWaitsForTheOriginalDeliveryAfterInterruptedShutdown() throws Exception {
        Fixture fixture = new Fixture(ProcessRuntimeMode.INTERPRETED, false);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var delivery = new AtomicReference<Thread>();
        var resolverExpired = new AtomicBoolean();
        String unavailableDigest = UUID.randomUUID().toString().replace("-", "").repeat(2);
        var original = fixture.command("interrupted-close", "session");
        var command = new DurableAgentCommand(original.requestId(), unavailableDigest, original.request(),
                original.sessionId(), original.historyHead(), original.deadline());
        var application = fixture.application(binding -> {
            if (!binding.value().equals(unavailableDigest)) {
                return Optional.empty();
            }
            delivery.compareAndSet(null, Thread.currentThread());
            entered.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            boolean interrupted = false;
            try {
                while (release.getCount() != 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        resolverExpired.set(true);
                        break;
                    }
                    try {
                        if (release.await(remaining, TimeUnit.NANOSECONDS)) {
                            break;
                        }
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            // Leave the original queued command unadmitted; closing must not create a Run.
            return Optional.empty();
        });
        try {
            try (application) {
                try {
                    assertThat(application.enqueue(command, command.deadline()).state()).isEqualTo(State.PENDING);
                    assertThat(delivery.get()).as("enqueue does not resolve the deployment").isNull();
                    application.start();
                    assertThat(entered.await(10, TimeUnit.SECONDS)).as("original delivery entered resolver").isTrue();
                    Thread originalDelivery = delivery.get();
                    assertThat(originalDelivery.getName()).startsWith("durable-agent-application-");

                    for (int attempt = 0; attempt < 2; attempt++) {
                        assertInterruptedCloseUnconfirmed(application);
                        assertThat(originalDelivery.isAlive()).as("the same delivery is still in the resolver").isTrue();
                        assertThatThrownBy(application::start).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("closed");
                        assertThatThrownBy(() -> application.submit(command)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("closed");
                        assertThatThrownBy(() -> application.enqueue(command, command.deadline()))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
                    }

                    release.countDown();
                    application.close();
                    originalDelivery.join(5_000);
                    assertThat(originalDelivery.isAlive()).as("original delivery physically exited").isFalse();
                    assertThat(resolverExpired.get()).as("test released the resolver before its safety deadline").isFalse();
                    assertThat(application.isRunning()).isFalse();
                    assertThat(fixture.model.requests()).isEmpty();
                    assertThat(application.protocol().lookup(command.requestId(), command.encode())).isEmpty();
                    var retained = application.submissions().lookup(command.requestId()).orElseThrow();
                    assertThat(retained.state()).isEqualTo(State.PENDING);
                    assertThat(retained.runId()).isNull();
                    try (var connection = database.getConnection();
                            var query = connection.createStatement();
                            var rows = query.executeQuery("SELECT 1")) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getInt(1)).isOne();
                    }
                } finally {
                    release.countDown();
                }
            }
        } finally {
            // Also release on an oracle failure; the try-with-resources close then joins the real scheduler.
            release.countDown();
            Thread originalDelivery = delivery.get();
            if (originalDelivery != null) {
                originalDelivery.join(5_000);
            }
            application.submissions().withdraw(command.requestId(), command.encode());
        }
    }

    private static void assertInterruptedCloseUnconfirmed(PostgresDurableAgentApplication application) throws Exception {
        var result = new FutureTask<Throwable>(() -> {
            Thread.currentThread().interrupt();
            try {
                return Assertions.catchThrowable(application::close);
            } finally {
                assertThat(Thread.interrupted()).as("close preserves the caller's interruption").isTrue();
            }
        });
        var caller = new Thread(result, "application-interrupted-close-caller");
        caller.setDaemon(true);
        caller.start();
        try {
            assertThat(result.get(10, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Application shutdown interrupted");
        } finally {
            caller.join(5_000);
            assertThat(caller.isAlive()).as("interrupted close caller exited").isFalse();
        }
    }

    private static void cancelAndProjectNeverStarted(Fixture fixture, List<ProcessRunId> admitted) {
        if (admitted.isEmpty()) {
            return;
        }
        // These two admission-only tests use WAIT_CONFIRMED from their original producer.
        // Cancel and project exact Runs without starting a worker for the shared database scope.
        try (var application = fixture.application()) {
            var checks = new ArrayList<org.junit.jupiter.api.function.Executable>();
            for (var run : admitted) {
                checks.add(() -> {
                    application.scoped(action -> true).cancel(RunId.of(run.value()));
                    var page = fixture.store.listEmissions(run, 0, 1);
                    org.junit.jupiter.api.Assertions.assertAll("never-started Run " + run.value(),
                            () -> assertThat(page.status()).isEqualTo(ProcessRunStatus.CANCELLED),
                            () -> assertThat(page.items()).isEmpty(),
                            () -> assertThat(page.lastSequence()).isZero(),
                            () -> assertThat(page.sealedSequence()).isEqualTo(0L),
                            () -> assertThat(page.finalSequence()).isEqualTo(0L),
                            () -> assertThat(application.protocol().project(run, 256).settled()).isTrue());
                });
            }
            checks.add(() -> assertThat(fixture.model.requests()).isEmpty());
            org.junit.jupiter.api.Assertions.assertAll("all admitted Runs are cleaned up", checks);
        }
    }

    private static void awaitSettled(PostgresDurableAgentApplication application, ProcessRunId run) throws Exception {
        DurableAgentFaultFixture.await(() -> application.protocol().inspect(run).orElseThrow().settled(),
                "application projection settlement");
    }

    private static AgentMessage user(String id) {
        return AgentMessage.user(MessageId.of(id + "_input"), id);
    }

    private static AgentMessage answer(String id) {
        return AgentMessage.assistant(MessageId.of(id), id, List.of());
    }

    private static ModelResponse completed(String id) {
        return ModelResponse.completed(answer(id));
    }

    private static String questionArguments() {
        return "{\"question\":\"Continue?\"}";
    }

    static final class Fixture {
        final String scope = "application-conformance";
        final String session = UUID.randomUUID().toString();
        final ScriptedModel model = new ScriptedModel("application-model");
        final ProcessRuntimeMode mode;
        final ProcessStopPolicy stopPolicy;
        final DurableAgentDeployment deployment;
        final String digest;
        final PostgresDurableStore store = new PostgresDurableStore(database);

        Fixture(ProcessRuntimeMode mode, boolean questions) {
            this(mode, questions, ProcessStopPolicy.boundedDrain(Duration.ofMillis(1), "application-test"));
        }

        Fixture(ProcessRuntimeMode mode, boolean questions, ProcessStopPolicy stopPolicy) {
            this.mode = mode;
            this.stopPolicy = stopPolicy;
            Tool tool = Tool
                .builder("ask_user")
                .description("Ask the user")
                .effect(EffectKind.READ_ONLY)
                .inputSchema("{\"type\":\"object\",\"required\":[\"question\"]}")
                .outputSchema(
                        """
                        {"type":"object","required":["answer"],
                         "properties":{"answer":{"type":"string"}}}
                        """)
                .synchronous((input, context) -> {
                    throw new AssertionError("Question executor must not dispatch");
                })
                .build();
            var builder =
                    Agent
                .builder()
                .id("application-agent")
                .version("1")
                .instructions("Answer the user's request")
                .model(model);
            if (questions) {
                builder.tool(tool);
            }
            var agent = builder.build();
            var identity = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var bindings = questions
                    ? List.of(DurableToolBinding.manual(new ResolvedTool(identity, tool), "b".repeat(64), (input,
                                                                                                                  context
                                                                                                          ) -> {
                throw new AssertionError("Question Effect must not dispatch");
            }))
                    : List.<DurableToolBinding>of();
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), bindings,
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)), Optional.empty(),
                    questions ? Optional.of(
                            new DurableAgentQuestionBinding(identity, "ask_user", Duration.ofMinutes(2))) : Optional.empty());
            digest = DurableAgentBindingIdentity.create(deployment).digest();
        }

        DurableAgentCommand command(String request, String session) {
            return new DurableAgentCommand(this.session + "_" + request, digest,
                    new AgentRequest(List.of(user(request)), Map.of(),
                            RunLimits.builder().maxProviderTurns(3).maxDuration(Duration.ofMinutes(3)).build()),
                    session == null ? null : this.session, null, Instant.now().plus(Duration.ofMinutes(3)));
        }

        PostgresDurableAgentApplication application() {
            return application(binding -> binding.value().equals(digest) ? Optional.of(deployment) : Optional.empty());
        }

        PostgresDurableAgentApplication application(DurableAgentDeploymentSource definitions) {
            return application(definitions, 16);
        }

        PostgresDurableAgentApplication application(DurableAgentDeploymentSource definitions, int batchSize) {
            return application(database, definitions, batchSize);
        }

        PostgresDurableAgentApplication application(DataSource source, DurableAgentDeploymentSource definitions,
                int batchSize) {
            return new PostgresDurableAgentApplication(source, scope, new byte[32], definitions, "e".repeat(64), new PostgresDurableAgentApplication.Settings(100,
                    16, batchSize, Duration.ofMillis(20)), configuration -> configuration
                .runtimeMode(mode)
                .stopPolicy(stopPolicy)
                .worker(
                        new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3), Duration.ofMillis(20),
                                Duration.ofMillis(100), 10000, 32, 1, 1, 1)));
        }
    }
}
