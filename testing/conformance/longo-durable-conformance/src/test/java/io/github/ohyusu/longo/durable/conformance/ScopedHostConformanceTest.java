package io.github.ohyusu.longo.durable.conformance;

import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol;
import io.github.ohyusu.longo.durable.postgres.ScopedDurableAgentService;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.runtime.DefaultDurableProcessEngine;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.store.DurableDigests;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Real PostgreSQL scope and Wait authority checks with all workers offline.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_SCOPED_TEST_URL", matches = ".+")
class ScopedHostConformanceTest {
    private static DataSource database;
    private static final ProcessDefinition DEFINITION = ProcessDefinition.inline(ProcessModelType.TBBPM, "scoped-host",
            """
            <bpm code="scoped-host" name="Scoped Host">
              <var name="toolApprovalOutcome" dataType="java.lang.String" inOutType="inner"/>
              <var name="toolApprovalActor" dataType="java.lang.String" inOutType="inner"/>
              <var name="toolApprovalReason" dataType="java.lang.String" inOutType="inner"/>
              <var name="questionAnswer" dataType="java.lang.String" inOutType="inner"/>
              <var name="questionActor" dataType="java.lang.String" inOutType="inner"/>
              <start id="start"><transition to="approval"/></start>
              <waitTask id="approval" event="approved">
                <output source="toolApprovalOutcome" target="toolApprovalOutcome"/>
                <output source="toolApprovalActor" target="toolApprovalActor"/>
                <output source="toolApprovalReason" target="toolApprovalReason"/>
                <transition to="question"/>
              </waitTask>
              <waitTask id="question" event="answered">
                <output source="questionAnswer" target="questionAnswer"/>
                <output source="questionActor" target="questionActor"/>
                <transition to="end"/>
              </waitTask>
              <end id="end"/>
            </bpm>
            """);

    @BeforeEach
    void schema() {
        String url = System.getenv("LONGO_SCOPED_TEST_URL");
        for (String other : List.of("LONGO_DURABLE_TEST_URL", "LONGO_PROTOCOL_TEST_URL", "LONGO_DURABLE_APPLICATION_TEST_URL")) {
            if (url.equals(System.getenv(other))) {
                throw new IllegalStateException("LONGO_SCOPED_TEST_URL must identify its own disposable test database");
            }
        }
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_PASSWORD", ""));
        source.setConnectTimeout(3);
        source.setSocketTimeout(10);
        database = source;
        // This dedicated fixture intentionally tests unmanaged native Runs. Reset before the next official assembly.
        Flyway.configure().dataSource(database).cleanDisabled(false).load().clean();
        DurablePostgresFixture.migrate(database);
        PostgresDurableApplicationConformanceTest.database = database;
    }

    @Test
    void officialScopeCannotChangeAndUnadmittedNativeRunCannotBeReadControlledOrDecided() throws Exception {
        try (Fixture owner = new Fixture()) {
            assertThatThrownBy(() -> new PostgresDurableAgentApplication(database, "another-scope", new byte[32],
                    binding -> Optional.empty(), "e".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
            RunId run = owner.nativeOnlyRun();
            WaitToken token = owner.waitFor(run, "approval", "approved");
            var original = owner.store.findRun(process(run)).orElseThrow();
            List<Runnable> operations = List.of(() -> owner.facade.getRun(run), () -> owner.facade.result(run), () -> owner.facade.cancel(
                    run), () -> owner.facade.project(run, 10), () -> owner.facade.questionRequest(run, "unread-evidence",
                    Instant.now()), () -> owner.facade.approvalRequest(run, "unread-evidence", Instant.now()), () -> owner.facade.completeApproval(run,
                    token, approval()), () -> owner.facade.completeQuestion(run, token, answer()));
            for (Runnable operation : operations) {
                notFound(operation);
            }
            assertThat(owner.facade.receipt(owner.key("unadmitted"), bytes("intent"))).isEmpty();
            assertThat(owner.facade.pendingProjection(10)).doesNotContain(run);
            assertThat(owner.facade.sessionHead(owner.session)).isZero();
            assertThat(owner.facade.sessionFacts(owner.session, 0, 10)).isEmpty();
            assertThat(owner.store.findRun(process(run))).contains(original);
        }
    }

    @Test
    void sameScopeDifferentRunCannotUseWaitTokenAndOfflineDecisionsAreDurable() throws Exception {
        try (Fixture fixture = new Fixture()) {
            RunId approvalRun = fixture.admit("approval", false);
            WaitToken approvalToken = fixture.waitFor(approvalRun, "approval", "approved");
            RunId questionRun = fixture.admit("question", false);
            WaitToken questionToken = fixture.waitFor(questionRun, "question", "answered");
            notFound(() -> fixture.facade.completeApproval(questionRun, approvalToken, approval()));
            notFound(() -> fixture.facade.completeQuestion(approvalRun, questionToken, answer()));
            notFound(() -> fixture.facade.completeApproval(approvalRun, new WaitToken("missing-token"), approval()));
            assertThat(fixture.store.findRun(process(approvalRun)).orElseThrow().activeWork().waits()).isOne();
            assertThat(fixture.store.findRun(process(questionRun)).orElseThrow().activeWork().waits()).isOne();

            var approved = fixture.facade.completeApproval(approvalRun, approvalToken, approval());
            var answered = fixture.facade.completeQuestion(questionRun, questionToken, answer());
            assertThat(approved.process().status()).isEqualTo(ProcessRunStatus.RUNNABLE);
            assertThat(answered.process().status()).isEqualTo(ProcessRunStatus.RUNNABLE);
            assertThat(fixture.facade.completeApproval(approvalRun, approvalToken, approval())).isEqualTo(approved);
            assertThat(fixture.facade.completeQuestion(questionRun, questionToken, answer())).isEqualTo(answered);
            var reopened = new PostgresDurableStore(database);
            assertThat(reopened.findRun(process(approvalRun)).orElseThrow().activeWork().waits()).isZero();
            assertThat(reopened.findRun(process(questionRun)).orElseThrow().activeWork().waits()).isZero();
            assertThatThrownBy(() -> fixture.facade.completeQuestion(questionRun, questionToken,
                    new DurableQuestionAnswer("different", "trusted-user")))
                .isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void currentPermissionRevocationFencesEveryEntryWithoutClosingBorrowedServices() throws Exception {
        try (Fixture fixture = new Fixture()) {
            RunId run = fixture.admit("revocation", true);
            WaitToken token = fixture.waitFor(run, "approval", "approved");
            var original = fixture.store.findRun(process(run)).orElseThrow();
            fixture.authorized.set(false);
            List<Runnable> operations = List.of(() -> fixture.facade.submit("blocked", bytes("intent"), Optional.empty(), () -> {
                throw new AssertionError("Revoked submission must not prepare");
            }), () -> fixture.facade.receipt(fixture.key("revocation"), bytes("intent")), () -> fixture.facade.getRun(run), () -> fixture.facade.result(
                    run), () -> fixture.facade.cancel(run), () -> fixture.facade.completeApproval(run, token, approval()), () -> fixture.facade.completeQuestion(run,
                    token, answer()), () -> fixture.facade.questionRequest(run, "unread-evidence", Instant.now()), () -> fixture.facade.approvalRequest(run,
                    "unread-evidence", Instant.now()), () -> fixture.facade.project(run, 10), () -> fixture.facade.pendingProjection(
                    10), () -> fixture.facade.sessionHead(fixture.session), () -> fixture.facade.sessionFacts(fixture.session,
                    0, 10), () -> fixture.facade.mutate("e" + "dit",
                    new PostgresDurableAgentProtocol.SessionTarget(fixture.session, 1), bytes("edit"), fact("edit")));
            for (Runnable operation : operations) {
                assertThatThrownBy(operation::run).isInstanceOf(SecurityException.class);
            }
            assertThat(fixture.store.findRun(process(run))).contains(original);
            var replacement = fixture.application.scoped(action -> true);
            assertThat(replacement.getRun(run)).isPresent();
            assertThat(replacement.completeApproval(run, token, approval()).process().status())
                .isEqualTo(ProcessRunStatus.RUNNABLE);
            // Facades borrow both database and engine. Revocation/replacement leaves them usable.
            try (var connection = database.getConnection();
                    var query = connection.createStatement();
                    var rows = query.executeQuery("SELECT 1")) {
                assertThat(rows.next()).isTrue();
            }
            assertThat(fixture.engine.getRun(process(run))).isPresent();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final PostgresDurableApplicationConformanceTest.Fixture product =
                new PostgresDurableApplicationConformanceTest.Fixture(ProcessRuntimeMode.INTERPRETED, false);
        final String scope = product.scope;
        final String session = UUID.randomUUID().toString();
        final PostgresDurableAgentApplication application = product.application();
        final PostgresDurableStore store = product.store;
        final DefaultDurableProcessEngine engine = (DefaultDurableProcessEngine) DurableProcessEngineFactory.create(DurableProcessEngineConfig
            .builder(store)
            .extensionResources(DurablePostgresFixture.controlOnlyResources(database, java.util.UUID.randomUUID().toString()))
            .worker(
                    new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(30), Duration.ofMillis(100),
                            Duration.ofSeconds(1), 100, 16, 1, 1, 1))
            .build());
        final PostgresDurableAdmission admission = PostgresDurableAdmission.bind(engine);
        final PostgresDurableAgentProtocol protocol = new PostgresDurableAgentProtocol(scope, admission);
        final AtomicBoolean authorized = new AtomicBoolean(true);
        final ScopedDurableAgentService facade = application.scoped(action -> authorized.get());
        final List<RunId> runs = new ArrayList<>();

        RunId admit(String key, boolean session) {
            var receipt = protocol.submit(key(key), bytes("intent"), session
                    ? Optional.of(new PostgresDurableAgentProtocol.SessionTarget(this.session, 0))
                    : Optional.empty(), () -> new PostgresDurableAgentProtocol.PreparedAdmission(admission.prepare(ProcessRunId.random(),
                                    DEFINITION, Map.of()), fact("input")));
            RunId run = RunId.of(receipt.runId().value());
            runs.add(run);
            return run;
        }

        String key(String value) {
            return session + "_" + value;
        }

        RunId nativeOnlyRun() throws Exception {
            var prepared = admission.prepare(ProcessRunId.random(), DEFINITION, Map.of());
            try (var connection = database.getConnection()) {
                connection.setAutoCommit(false);
                admission.stage(connection, prepared, true);
                connection.commit();
            }
            RunId run = RunId.of(prepared.runId().value());
            runs.add(run);
            return run;
        }

        WaitToken waitFor(RunId run, String nodeId, String event) {
            var turn =
                    store
                .claimRun(new DurableStore.RunClaimRequest("offline-fixture", Duration.ofMinutes(1)))
                .orElseThrow();
            assertThat(turn.lease().runId()).isEqualTo(process(run));
            WaitToken token = new WaitToken(UUID.randomUUID().toString());
            var wait = new DurableStore.WaitCommit(new DurableStore.OccurrenceKey(DurableStore.OccurrenceKind.WAIT,
                            UUID.randomUUID()), 1, turn.rootProcess().processId(), 0, "root", nodeId, event,
                    DurableDigests.sha256(token.value()), Duration.ofMinutes(5),
                    new DurableStore.Envelope(bytes("token")));
            assertThat(store.commitTurn(turn.lease(),
                    new DurableStore.TurnCommit(List.of(), List.of(wait),
                            new DurableStore.WaitingTurn(turn.continuation()))))
                .isTrue();
            return token;
        }

        @Override
        public void close() {
            Throwable failure = null;
            for (RunId run : runs) {
                try {
                    store.requestCancel(new DurableStore.CancelCommand(process(run)));
                } catch (RuntimeException | Error cleanup) {
                    if (failure == null) {
                        failure = cleanup;
                    } else if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            try {
                engine.close();
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) {
                    failure = cleanup;
                } else if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            try {
                application.close();
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) {
                    failure = cleanup;
                } else if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }
    }

    private static ProcessRunId process(RunId run) {
        return new ProcessRunId(run.value());
    }

    private static DurableToolApprovalDecision approval() {
        return DurableToolApprovalDecision.approve("trusted-user", "approved");
    }

    private static DurableQuestionAnswer answer() {
        return new DurableQuestionAnswer("accepted", "trusted-user");
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static DurableStore.Emission fact(String value) {
        return new DurableStore.Emission("conformance.fact/v1", new DurableStore.Envelope(bytes(value)));
    }

    private static void notFound(Runnable action) {
        assertThatThrownBy(action::run)
            .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> assertThat(failure.failure())
                .isEqualTo(DurableAgentProtocolException.Failure.NOT_FOUND));
    }
}
