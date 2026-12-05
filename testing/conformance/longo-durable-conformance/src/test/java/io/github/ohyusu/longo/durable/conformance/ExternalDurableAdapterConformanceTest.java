package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.durable.admission.PostgresDurableAgentInbox;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Real external-consumer integration; requires an isolated test PostgreSQL instance and a CREATEDB role.
 * Each test owns a random database so later Hosts with different evidence namespaces cannot claim
 * unfinished Runs. Databases are retained for failure diagnosis, including in the isolated CI fixture.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class ExternalDurableAdapterConformanceTest {
    private static final Duration LARGE_EVIDENCE_COMPLETION_BUDGET = Duration.ofSeconds(90);
    private PGSimpleDataSource database;
    private PostgresDurableAgentInbox inbox;
    private SecretKey inboxKey;
    private String inboxTenant;

    @BeforeEach
    void schema() throws Exception {
        // Both native and Agent migrations use public. Separate schemas would not isolate workers.
        database = DurablePostgresFixture.retainedDatabase("LONGO_DURABLE_TEST_URL", "external");
        // Retain each test-owned database, including incomplete Runs, for failure diagnosis.
        DurablePostgresFixture.migrate(database);
        var generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        inboxKey = generator.generateKey();
        inboxTenant = UUID.randomUUID().toString();
        inbox = new PostgresDurableAgentInbox(database, inboxTenant, inboxKey);
    }

    @Test
    void realEngineRunsProviderToolAndFinalizationWithLargeEvidence() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var deployment = deployment(calls, false);
        var evidence = evidence();
        try (DurableAgentHost host = host(deployment, evidence)) {
            host.start();
            assertThat(host.isRunning()).isTrue();
            var input = request("context".repeat(50_000));
            // Functional large-payload coverage, not a 30-second latency requirement.
            assertThat(input.limits().maxDuration()).isGreaterThan(LARGE_EVIDENCE_COMPLETION_BUDGET);
            var run = host.agents().start(deployment, input);
            DurableAgentResult.Completed result = completed(host, run.id(), LARGE_EVIDENCE_COMPLETION_BUDGET);
            assertThat(result.result().termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.result().text()).isEqualTo("durable answer");
            assertThat(calls).hasValue(1);
            host.stop();
            assertThat(host.isRunning()).isFalse();
        }
    }

    @Test
    void committedReceiptRecoversLostAcknowledgementWithoutRepeatingTool() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var deployment = deployment(calls, false);
        var actual = evidence();
        AtomicBoolean dropped = new AtomicBoolean();
        DurableEvidenceStore fault = new DurableEvidenceStore() {
            public void put(String digest, byte[] bytes) {
                actual.put(digest, bytes);
            }

            public byte[] get(String digest) {
                return actual.get(digest);
            }

            public Optional<String> receipt(String run, String effect, String operation, String request) {
                return actual.receipt(run, effect, operation, request);
            }

            public void confirm(String run, String effect, String operation, String request, String result) {
                actual.confirm(run, effect, operation, request, result);
                if (operation.equals("tool:result") && dropped.compareAndSet(false, true)) {
                    throw new IllegalStateException("Injected acknowledgement loss after evidence commit");
                }
            }
        };
        try (var host = host(deployment, fault)) {
            host.start();
            var run = host.agents().start(deployment, request("go"));
            assertThat(completed(host, run.id()).result().termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(dropped).isTrue();
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void approvalSurvivesHostRestartAndUsesOneShotDurableToken() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var deployment = deployment(calls, true);
        var evidence = evidence();
        RunId id;
        try (var first = host(deployment, evidence)) {
            first.start();
            id = first.agents().start(deployment, request("go")).id();
            await(id, () -> !inbox.pending(id).isEmpty());
            assertThat(calls).hasValue(0);
        }
        var event = inbox.pending(id).get(0);
        assertThat(event.toString()).doesNotContain("waitToken");
        try (var second = host(deployment, evidence)) {
            second.start();
            var decision = DurableToolApprovalDecision.approve("operator-7", "Exact call reviewed");
            inbox.complete(id, event.eventId(), decision, second.agents());
            inbox.complete(id, event.eventId(), decision, second.agents());
            assertThat(completed(second, id).result().termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(calls).hasValue(1);
            assertThatThrownBy(() -> inbox.complete(id, event.eventId(),
                    DurableToolApprovalDecision.reject("operator-8", "Changed decision"), second.agents()))
                .isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void postgresEvidenceRejectsConflictingReceiptsAndCrossTenantReads() {
        var store = evidence();
        var documents = new EvidenceDocuments(store);
        String input = documents.save(Map.of("input", "request"));
        String first = documents.save(Map.of("value", "first"));
        String second = documents.save(Map.of("value", "second"));
        store.confirm("run", "effect", "tool", input, first);
        store.confirm("run", "effect", "tool", input, first);
        assertThatThrownBy(() -> store.confirm("run", "effect", "tool", input, second))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.receipt("run", "effect", "tool", second)).isInstanceOf(
                IllegalStateException.class);
        assertThatThrownBy(() -> evidence().get(first)).isInstanceOf(IllegalStateException.class);
    }

    private PostgresDurableEvidenceStore evidence() {
        return new PostgresDurableEvidenceStore(database, UUID.randomUUID().toString(), 5);
    }

    private DurableAgentHost host(DurableAgentDeployment deployment, DurableEvidenceStore evidence) {
        return new DurableAgentHost(new PostgresDurableStore(database), evidence, digest -> Optional.of(deployment),
                inbox, DurableAgentPublication.NONE);
    }

    @Test
    void persistedApprovalExpiresAtBusinessDeadlineWithoutDispatch() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var deployment = deployment(calls, true);
        try (var host = host(deployment, evidence())) {
            host.start();
            var request = new AgentRequest(List.of(AgentMessage.user(MessageId.of("deadline"), "go")), Map.of(),
                    RunLimits.builder().maxDuration(Duration.ofSeconds(30)).build());
            Instant beforeStart = Instant.now();
            var run = host.agents().start(deployment, request);
            Instant afterStart = Instant.now();
            // Allow the real database and generated Process to reach approval before testing expiry.
            await(run.id(), () -> persistedApprovalDeadline(run.id()).isPresent());
            Instant persistedDeadline = persistedApprovalDeadline(run.id()).orElseThrow();
            var result = completed(host, run.id(), Duration.ofSeconds(60)).result();
            assertThat(result.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(result.startedAt()).isBetween(beforeStart, afterStart);
            Instant originalDeadline =
                    result
                .startedAt()
                .plus(request.limits().maxDuration())
                .truncatedTo(ChronoUnit.MILLIS);
            assertThat(persistedDeadline).isEqualTo(originalDeadline);
            assertThat(result.finishedAt()).isAfterOrEqualTo(originalDeadline);
            // A short-lived Wait may expire before its authority notification reaches the Inbox.
            // Verify the durable Wait and its original deadline, not a transient public prompt.
            try (var connection = database.getConnection();
                    var wait = connection.prepareStatement(
                            "SELECT status,resolution_kind,due_at,resolved_at FROM cf_durable_wait "
                            + "WHERE run_id=? AND element_id='toolApproval'");
                    var journal = connection.prepareStatement(
                            "SELECT fact_type FROM cf_durable_journal WHERE run_id=? "
                            + "AND fact_type IN ('WAIT_COMMITTED','WAIT_TIMED_OUT','WAIT_COMPLETED') ORDER BY sequence");
                    var tools =
                    connection.prepareStatement(
                            "SELECT count(*) FROM cf_durable_effect WHERE run_id=? AND element_id='tool'")) {
                UUID nativeRunId = UUID.fromString(run.id().value());
                wait.setObject(1, nativeRunId);
                try (var rows = wait.executeQuery()) {
                    assertThat(rows.next()).as("A real approval Wait was persisted before expiry").isTrue();
                    assertThat(rows.getString("status")).isEqualTo("RESOLVED");
                    assertThat(rows.getString("resolution_kind")).isEqualTo("TIMED_OUT");
                    assertThat(rows.getTimestamp("due_at").toInstant()).isEqualTo(originalDeadline);
                    assertThat(rows.getTimestamp("resolved_at").toInstant()).isAfterOrEqualTo(originalDeadline);
                    assertThat(rows.next()).isFalse();
                }
                journal.setObject(1, nativeRunId);
                try (var rows = journal.executeQuery()) {
                    var facts = new ArrayList<String>();
                    while (rows.next()) {
                        facts.add(rows.getString("fact_type"));
                    }
                    assertThat(facts).containsExactly("WAIT_COMMITTED", "WAIT_TIMED_OUT");
                }
                tools.setObject(1, nativeRunId);
                try (var rows = tools.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isZero();
                }
            }
            assertThat(calls).hasValue(0);
            assertThat(host.interactionDeliveryHealthy()).isTrue();
        }
    }

    @Test
    void inboxDeduplicatesEncryptedEventsAndRejectsWrongKey() throws Exception {
        var id = UUID.randomUUID();
        var event = new DurableOutboxSink.OutboundEvent(id,
                ProcessRunId.random(), "default", "durable-agent", null,
                "WAIT_COMMITTED", UUID.randomUUID(),
                Map.of("elementId", "toolApproval", "waitToken", "sensitive-capability", "attributes",
                        Map.of("deadline", Instant.now().plusSeconds(60).toString(), "approvalId", "approval-test",
                                "requestRef", "a".repeat(64))));
        var isolated = new PostgresDurableAgentInbox(database,
                UUID.randomUUID().toString(), inboxKey);
        isolated.deliver(event);
        isolated.deliver(event);
        assertThat(isolated.pending(RunId.of(event.runId().value()))).hasSize(1);
        try (var connection = database.getConnection();
                var statement =
                connection.prepareStatement("SELECT encrypted_payload FROM cfa_durable_inbox WHERE event_id = ?")) {
            statement.setObject(1, id);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(new String(rows.getBytes(1), StandardCharsets.ISO_8859_1))
                    .doesNotContain("sensitive-capability");
            }
        }
        var generator = KeyGenerator.getInstance("AES");
        generator.init(256);
        var wrongKey = new PostgresDurableAgentInbox(database,
                inboxTenant, generator.generateKey());
        inbox.deliver(event);
        assertThatThrownBy(() -> wrongKey.pending(RunId.of(event.runId().value())))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("authentication failed");
    }

    private static DurableAgentDeployment deployment(AtomicInteger calls, boolean approval) {
        Tool lookup = Tool
            .builder("lookup")
            .description("Return a fact")
            .inputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("fact"))
            .build();
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("tool"), "",
                    List.of(new ToolCall(ToolCallId.of("lookup-call"), "lookup", "{}")))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("final"), "durable answer", List.of())));
        Agent agent = Agent
            .builder()
            .id("durable-agent-test")
            .version("1")
            .instructions("Use exact evidence")
            .model(model)
            .tool(lookup)
            .build();
        var binding = DurableToolBinding.manual(new ResolvedTool(ContributionIdentity.of("harness.agent:"
                        + agent.id().value(), agent.version()), lookup), "b".repeat(64), (invocation, context) -> {
            calls.incrementAndGet();
            return ToolResult.success("durable fact");
        });
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                new DurableAgentHostPolicy(approval
                        ? Optional.of(context -> CompletableFuture.completedFuture(DurableToolAdmissionDecision.requireApproval("a"
                                + "pproval.required", "Review exact call", "test")))
                        : Optional.empty(),
                        Optional.of(context -> CompletableFuture.completedFuture(FinalizationDecision.accept())),
                        "c".repeat(64)));
    }

    private static AgentRequest request(String text) {
        return new AgentRequest(List.of(AgentMessage.user(MessageId.of("question"), text)), Map.of());
    }

    private DurableAgentResult.Completed completed(DurableAgentHost host, RunId id) throws Exception {
        return completed(host, id, Duration.ofSeconds(30));
    }

    private DurableAgentResult.Completed completed(DurableAgentHost host, RunId id, Duration timeout)
            throws Exception {
        await(id, () -> !(host.agents().result(id) instanceof DurableAgentResult.NotCompleted), timeout);
        var result = host.agents().result(id);
        if (!(result instanceof DurableAgentResult.Completed completed)) {
            throw new AssertionError("Expected completed Agent result; " + diagnostic(id));
        }
        return completed;
    }

    private void await(RunId runId, BooleanSupplier condition) throws Exception {
        await(runId, condition, Duration.ofSeconds(30));
    }

    private void await(RunId runId, BooleanSupplier condition, Duration timeout) throws Exception {
        long startedAt = System.nanoTime();
        while (!condition.getAsBoolean() && System.nanoTime() - startedAt < timeout.toNanos()) {
            Thread.sleep(25);
        }
        if (!condition.getAsBoolean()) {
            throw new AssertionError("Durable work did not complete within " + timeout + "; " + diagnostic(runId));
        }
    }

    private String diagnostic(RunId runId) {
        StringBuilder summary = new StringBuilder("database=").append(database.getDatabaseName())
                .append(", run=").append(runId.value());
        try (var connection = database.getConnection()) {
            try (var state = connection.prepareStatement(
                    "SELECT status,control_state,occurrence_sequence FROM cf_durable_run WHERE run_id=?")) {
                state.setQueryTimeout(3);
                state.setObject(1, UUID.fromString(runId.value()));
                try (var rows = state.executeQuery()) {
                    if (rows.next()) {
                        summary.append(", status=").append(rows.getString("status"))
                                .append(", control=").append(rows.getString("control_state"))
                                .append(", occurrence=").append(rows.getLong("occurrence_sequence"));
                    } else {
                        summary.append(", status=NOT_FOUND");
                    }
                }
            }
            try (var timeline = connection.prepareStatement(
                    "SELECT sequence,fact_type FROM cf_durable_journal WHERE run_id=? ORDER BY sequence DESC LIMIT 12")) {
                timeline.setQueryTimeout(3);
                timeline.setObject(1, UUID.fromString(runId.value()));
                try (var rows = timeline.executeQuery()) {
                    var facts = new ArrayList<String>();
                    while (rows.next()) {
                        facts.add(rows.getLong("sequence") + ":" + rows.getString("fact_type"));
                    }
                    summary.append(", latestJournalDescending=").append(facts);
                }
            }
        } catch (SQLException | RuntimeException unavailable) {
            // Preserve the timeout failure; never include payloads or driver exception messages.
            summary.append(", diagnosticFailure=").append(unavailable.getClass().getSimpleName());
        }
        return summary.toString();
    }

    private Optional<Instant> persistedApprovalDeadline(RunId runId) {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT due_at FROM cf_durable_wait WHERE run_id=? AND element_id='toolApproval'")) {
            statement.setObject(1, UUID.fromString(runId.value()));
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(rows.getTimestamp(1).toInstant()) : Optional.empty();
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot inspect the persisted approval Wait", failure);
        }
    }
}
