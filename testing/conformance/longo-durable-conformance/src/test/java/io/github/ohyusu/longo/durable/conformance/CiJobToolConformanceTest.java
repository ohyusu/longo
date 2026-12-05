package io.github.ohyusu.longo.durable.conformance;

import static io.github.ohyusu.longo.durable.conformance.DurableAgentFaultFixture.await;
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
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.conformance.CiJobToolExample.CiService;
import io.github.ohyusu.longo.durable.conformance.CiJobToolExample.Observation;
import io.github.ohyusu.longo.durable.conformance.CiJobToolExample.Operation;
import io.github.ohyusu.longo.durable.conformance.CiJobToolExample.State;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessRunTermination;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.ds.PGSimpleDataSource;

/** Real Longo bindings and CF workers; only the business CI service and model are local fixtures. */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class CiJobToolConformanceTest {
    private static final String INPUT = "{\"revision\":\"fixed-source-revision\"}";
    private static final String RESULT = "CI tests passed for fixed-source-revision";
    private static final EffectRecoveryPlan RECOVERY =
            EffectRecoveryPlan.reconcile(1, 1000, Duration.ofMillis(100), Duration.ofMinutes(3));
    private final String evidenceScope = UUID.randomUUID().toString();
    private PGSimpleDataSource database;
    @TempDir
    Path localCi;

    @BeforeEach
    void isolatedSchema() throws Exception {
        database = DurablePostgresFixture.retainedDatabase("LONGO_DURABLE_TEST_URL", "ci_example");
        DurablePostgresFixture.migrate(database);
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void callbackBeforeSubmitReturnsSettlesOriginalEffect(ProcessRuntimeMode mode) throws Exception {
        var ci = new LocalCiService(localCi.resolve("operation.properties"));
        ci.callbackBeforeReply = true;
        try (var harness = new Harness(ci, mode)) {
            harness.host.start();
            RunId run = harness.start();
            assertCompleted(harness.host, run);
            Operation operation = ci.operation();
            ci.callback(operation, new Observation(State.SUCCEEDED, RESULT));
            assertThatThrownBy(() -> ci.callback(operation, new Observation(State.FAILED, "conflict")))
                    .isInstanceOf(IllegalStateException.class);
            assertSettled(run, ci, "early-callback");
            assertThat(ci.value("earlyCallback")).isEqualTo("true");
            assertThat(ci.count("callbackCalls")).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void lostSubmitResponseAndOfflineCallbackSurviveHostReopen(ProcessRuntimeMode mode) throws Exception {
        Path ledger = localCi.resolve("operation.properties");
        var firstCi = new LocalCiService(ledger);
        firstCi.loseReply = true;
        RunId run;
        UUID effect;
        try (var first = new Harness(firstCi, mode)) {
            first.host.start();
            run = first.start();
            awaitPending(run);
            effect = fact(run).orElseThrow().id();
            assertThat(firstCi.count("submitCalls")).isOne();
            assertThat(firstCi.value("lostReply")).isEqualTo("true");
        }
        // Both client and Host instances are discarded. No in-memory callback/token map survives.
        var reopenedCi = new LocalCiService(ledger);
        assertThat(reopenedCi.operation().id()).isEqualTo(effect.toString());
        reopenedCi.callback(reopenedCi.operation(), new Observation(State.SUCCEEDED, RESULT));
        try (var reopened = new Harness(reopenedCi, mode)) {
            reopened.host.start();
            assertCompleted(reopened.host, run);
            assertThat(fact(run).orElseThrow().id()).isEqualTo(effect);
            assertSettled(run, reopenedCi, "lost-reply-reopen");
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void unconfirmedCancelAndLateSuccessSettleWithoutResumingRun(ProcessRuntimeMode mode) throws Exception {
        Path ledger = localCi.resolve("operation.properties");
        var firstCi = new LocalCiService(ledger);
        RunId run;
        UUID effect;
        UUID stopIntent;
        try (var first = new Harness(firstCi, mode)) {
            first.host.start();
            run = first.start();
            awaitPending(run);
            effect = fact(run).orElseThrow().id();
            first.host.agents().cancel(run);
            await(() -> firstCi.count("cancelCalls") > 0, "original CI cancellation request");
            var stopping = first.host.engine().getRun(new ProcessRunId(run.value())).orElseThrow();
            assertThat(stopping.termination().kind()).isEqualTo(ProcessRunTermination.Kind.CANCELLED);
            stopIntent = stopping.termination().intentId();
            assertThat(firstCi.value("stopIntent")).isEqualTo(stopIntent.toString());
            assertThat(stopping.status()).isNotIn(ProcessRunStatus.CANCELLED, ProcessRunStatus.FAILED,
                    ProcessRunStatus.SUCCEEDED);
            assertThat(fact(run).orElseThrow().unknown()).isTrue();
            assertThat(fact(run).orElseThrow().review()).isFalse();
        }
        var reopenedCi = new LocalCiService(ledger);
        assertThat(reopenedCi.value("state")).isEqualTo(State.RUNNING.name());
        // A cancellation request is not cancellation proof. The real job can still finish successfully.
        reopenedCi.callback(reopenedCi.operation(), new Observation(State.SUCCEEDED, RESULT));
        try (var reopened = new Harness(reopenedCi, mode)) {
            reopened.host.start();
            await(() -> reopened.host.engine().getRun(new ProcessRunId(run.value())).orElseThrow().status()
                    == ProcessRunStatus.CANCELLED, "cancelled Run after original Effect settlement");
            var terminal = reopened.host.engine().getRun(new ProcessRunId(run.value())).orElseThrow();
            assertThat(terminal.termination().intentId()).isEqualTo(stopIntent);
            assertThat(reopenedCi.value("state")).isEqualTo(State.SUCCEEDED.name());
            assertThat(fact(run).orElseThrow().id()).isEqualTo(effect);
            assertSettled(run, reopenedCi, "cancel-late-success");
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void unavailableStatusQueryDoesNotBlockOriginalCancellation(ProcessRuntimeMode mode) throws Exception {
        var ci = new LocalCiService(localCi.resolve("operation.properties"));
        ci.failStatusReads = true;
        ci.confirmCancellation = true;
        try (var harness = new Harness(ci, mode)) {
            harness.host.start();
            RunId run = harness.start();
            await(() -> ci.count("statusFailures") >= 2 && hasStatusFailureDiagnostic(run),
                    "persistent status-query failure recorded as UNKNOWN");
            EffectFact pending = fact(run).orElseThrow();
            assertThat(pending.unknown()).isTrue();
            assertThat(pending.review()).isFalse();
            assertThat(ci.count("cancelCalls")).as("No cancellation without the original stop intent").isZero();
            assertThat(harness.host.engine().getRun(new ProcessRunId(run.value())).orElseThrow().termination())
                    .isNull();

            harness.host.agents().cancel(run);
            UUID stopIntent = harness.host.engine().getRun(new ProcessRunId(run.value())).orElseThrow()
                    .termination().intentId();
            await(() -> harness.host.engine().getRun(new ProcessRunId(run.value())).orElseThrow().status()
                    == ProcessRunStatus.CANCELLED, "independent cancellation despite failed status queries");

            assertThat(fact(run).orElseThrow().id()).isEqualTo(pending.id());
            assertThat(ci.operation().input()).isEqualTo(INPUT);
            assertThat(ci.value("stopIntent")).isEqualTo(stopIntent.toString());
            assertThat(ci.value("state")).isEqualTo(State.CANCELLED.name());
            assertThat(ci.count("cancelCalls")).isOne();
            assertThat(ci.count("statusFailures")).isEqualTo(ci.count("inspectCalls"));
            assertThat(hasStatusFailureDiagnostic(run)).as("Original UNKNOWN diagnostics remain retained").isTrue();
            assertSettled(run, ci, "cancel-status-unavailable");
            System.out.printf("CI_CANCEL_QUERY_OUTAGE mode=%s statusFailures=%d cancel=%d stopIntent=%s%n",
                    mode, ci.count("statusFailures"), ci.count("cancelCalls"), stopIntent);
        }
    }

    private boolean hasStatusFailureDiagnostic(RunId run) {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT EXISTS(SELECT 1 FROM cf_durable_journal WHERE run_id=? "
                                + "AND fact_type='EFFECT_OUTCOME_UNKNOWN' "
                                + "AND convert_from(fact_envelope,'UTF8') LIKE ?)")) {
            statement.setQueryTimeout(5);
            statement.setObject(1, UUID.fromString(run.value()));
            statement.setString(2, "%" + CiStatusUnavailableException.class.getName() + "%");
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot inspect retained query failure diagnostic", failure);
        }
    }

    private static final class CiStatusUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private CiStatusUnavailableException() {
            super("The controlled CI status endpoint is unavailable");
        }
    }

    private void awaitPending(RunId run) throws Exception {
        await(() -> fact(run).map(value -> value.unknown() && value.reconciles() >= 2 && !value.review())
                .orElse(false), "same unresolved Effect being reconciled without review");
    }

    private void assertCompleted(DurableAgentHost host, RunId run) throws Exception {
        await(() -> host.agents().result(run) instanceof DurableAgentResult.Completed, "final CI result");
        var result = ((DurableAgentResult.Completed) host.agents().result(run)).result();
        assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(result.text()).isEqualTo(RESULT);
    }

    private void assertSettled(RunId run, LocalCiService ci, String scenario) {
        EffectFact effect = fact(run).orElseThrow();
        assertThat(effect.id().toString()).isEqualTo(ci.operation().id());
        assertThat(effect.status()).isEqualTo("COMPLETED");
        assertThat(effect.dispatches()).isOne();
        assertThat(effect.reconciles()).isGreaterThanOrEqualTo(1);
        assertThat(effect.unknown()).isFalse();
        assertThat(effect.review()).isFalse();
        assertThat(ci.count("submitCalls")).isOne();
        assertThat(ci.count("jobs")).isOne();
        System.out.printf("CI_EXAMPLE scenario=%s run=%s effect=%s dispatch=%d reconcile=%d submit=%d cancel=%d%n",
                scenario, run.value(), effect.id(), effect.dispatches(), effect.reconciles(),
                ci.count("submitCalls"), ci.count("cancelCalls"));
    }

    private Optional<EffectFact> fact(RunId run) {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT effect_id,status,dispatch_attempts,reconcile_attempts,"
                                + "unknown_since IS NOT NULL,review_required_at IS NOT NULL "
                                + "FROM cf_durable_effect WHERE run_id=? AND element_id='tool'")) {
            statement.setQueryTimeout(5);
            statement.setObject(1, UUID.fromString(run.value()));
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                var fact = new EffectFact(rows.getObject(1, UUID.class), rows.getString(2), rows.getInt(3),
                        rows.getInt(4), rows.getBoolean(5), rows.getBoolean(6));
                assertThat(rows.next()).as("one original Tool Effect").isFalse();
                return Optional.of(fact);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot inspect native Tool Effect", failure);
        }
    }

    private record EffectFact(UUID id, String status, int dispatches, int reconciles, boolean unknown, boolean review) {
    }

    private final class Harness implements AutoCloseable {
        private final DurableAgentDeployment deployment;
        private final DurableAgentHost host;

        Harness(CiService ci, ProcessRuntimeMode mode) {
            Tool tool = Tool.builder("run_ci")
                    .description("Run CI for this revision and return its final outcome")
                    .inputSchema("{\"type\":\"object\",\"properties\":{\"revision\":{\"type\":\"string\"}},"
                            + "\"required\":[\"revision\"],\"additionalProperties\":false}")
                    .effect(EffectKind.WRITE).completesRun()
                    .synchronous((invocation, context) -> {
                        throw new AssertionError("Use the pinned Durable CI binding");
                    }).build();
            var model = new ScriptedModel("model").enqueue(ModelResponse.completed(AgentMessage.assistant(
                    MessageId.of("ci-call"), "", List.of(new ToolCall(ToolCallId.of("ci-job"), "run_ci", INPUT)))));
            Agent agent = Agent.builder().id("ci-job-example").version("1").instructions("Run the exact CI job")
                    .model(model).tool(tool).build();
            var engine = new AtomicReference<DurableProcessEngine>();
            var resolved = new ResolvedTool(ContributionIdentity.of("harness.agent:" + agent.id().value(),
                    agent.version()), tool);
            var binding = CiJobToolExample.bind(resolved, "b".repeat(64), RECOVERY, ci,
                    run -> engine.get().getRun(run));
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
            host = DurableAgentFaultFixture.createHost(mode,
                    new PostgresDurableEvidenceStore(database, evidenceScope, 5),
                    new PostgresDurableStore(database), deployment);
            engine.set(host.engine());
        }

        RunId start() {
            return host.agents().start(deployment, AgentRequest.text("Run CI")
                    .withLimits(RunLimits.builder().maxProviderTurns(1).maxDuration(Duration.ofMinutes(3)).build())).id();
        }

        @Override
        public void close() {
            host.close();
        }
    }

    /**
     * One controlled CI operation per file, with a single active client instance.
     * Atomic replacement survives client/Host reopen; no remote service or power-loss claim is made.
     */
    private static final class LocalCiService implements CiService {
        private final Path ledger;
        private boolean callbackBeforeReply;
        private boolean loseReply;
        private boolean failStatusReads;
        private boolean confirmCancellation;

        LocalCiService(Path ledger) {
            this.ledger = ledger;
        }

        @Override
        public synchronized Observation submit(Operation operation, Instant deadline) {
            checkDeadline(deadline);
            Properties data = read();
            if (data.isEmpty()) {
                data.setProperty("id", operation.id());
                data.setProperty("input", operation.input());
                data.setProperty("state", State.RUNNING.name());
                data.setProperty("detail", "CI accepted the job");
                data.setProperty("jobs", "1");
            }
            verify(data, operation);
            increment(data, "submitCalls");
            Observation accepted = observation(data);
            if (callbackBeforeReply) {
                data.setProperty("earlyCallback", "true");
            }
            if (loseReply) {
                data.setProperty("lostReply", "true");
            }
            save(data);
            if (callbackBeforeReply) {
                callback(operation, new Observation(State.SUCCEEDED, RESULT));
            }
            if (loseReply) {
                throw new IllegalStateException("Injected lost response after durable CI acceptance");
            }
            return accepted;
        }

        @Override
        public synchronized Observation inspect(Operation operation, Instant deadline) {
            checkDeadline(deadline);
            Properties data = read();
            if (data.isEmpty()) {
                return new Observation(State.UNKNOWN, "No confirmed outcome");
            }
            verify(data, operation);
            increment(data, "inspectCalls");
            if (failStatusReads) {
                increment(data, "statusFailures");
                save(data);
                throw new CiStatusUnavailableException();
            }
            save(data);
            return observation(data);
        }

        @Override
        public synchronized Observation cancel(Operation operation, UUID stopIntentId, Instant deadline) {
            checkDeadline(deadline);
            Properties data = read();
            verify(data, operation);
            String previous = data.getProperty("stopIntent");
            if (previous != null && !previous.equals(stopIntentId.toString())) {
                throw new IllegalStateException("Conflicting cancellation intent");
            }
            data.setProperty("stopIntent", stopIntentId.toString());
            increment(data, "cancelCalls");
            if (confirmCancellation && !observation(data).terminal()) {
                data.setProperty("state", State.CANCELLED.name());
                data.setProperty("detail", "The original CI operation was cancelled");
            }
            save(data);
            return observation(data); // Acceptance alone leaves RUNNING; only explicit proof changes the outcome.
        }

        synchronized void callback(Operation operation, Observation terminal) {
            if (!terminal.terminal()) {
                throw new IllegalArgumentException("This callback reports a final CI result");
            }
            Properties data = read();
            verify(data, operation);
            Observation original = observation(data);
            if (original.terminal() && !original.equals(terminal)) {
                throw new IllegalStateException("Conflicting CI completion");
            }
            data.setProperty("state", terminal.state().name());
            data.setProperty("detail", terminal.detail());
            increment(data, "callbackCalls");
            save(data); // Persist before acknowledgement, independent of whether any Host is running.
        }

        synchronized Operation operation() {
            Properties data = read();
            return new Operation(data.getProperty("id"), data.getProperty("input"));
        }

        synchronized String value(String name) {
            return read().getProperty(name);
        }

        synchronized int count(String name) {
            return Integer.parseInt(read().getProperty(name, "0"));
        }

        private static void checkDeadline(Instant deadline) {
            if (!Instant.now().isBefore(deadline)) {
                throw new IllegalStateException("CI I/O deadline elapsed");
            }
        }

        private static void verify(Properties data, Operation operation) {
            if (!operation.id().equals(data.getProperty("id")) || !operation.input().equals(data.getProperty("input"))) {
                throw new IllegalStateException("CI operation identity or original input differs");
            }
        }

        private static Observation observation(Properties data) {
            return new Observation(State.valueOf(data.getProperty("state")), data.getProperty("detail"));
        }

        private static void increment(Properties data, String name) {
            data.setProperty(name, Integer.toString(Integer.parseInt(data.getProperty(name, "0")) + 1));
        }

        private Properties read() {
            var data = new Properties();
            if (Files.exists(ledger)) {
                try (var input = Files.newInputStream(ledger)) {
                    data.load(input);
                } catch (IOException failure) {
                    throw new IllegalStateException("Cannot read local CI operation", failure);
                }
            }
            return data;
        }

        private void save(Properties data) {
            try {
                Files.createDirectories(ledger.getParent());
                Path temporary = Files.createTempFile(ledger.getParent(), "ci-", ".tmp");
                try {
                    var bytes = new ByteArrayOutputStream();
                    data.store(bytes, "Controlled CI service facts; no Longo Run state");
                    Files.write(temporary, bytes.toByteArray());
                    try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                        channel.force(true);
                    }
                    Files.move(temporary, ledger, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temporary);
                }
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot persist local CI operation", failure);
            }
        }
    }
}
