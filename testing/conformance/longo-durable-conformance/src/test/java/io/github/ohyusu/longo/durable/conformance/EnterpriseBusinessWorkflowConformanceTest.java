package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.admission.PostgresDurableAgentInbox;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Executable enterprise examples: refund and campaign publication use real target SQL receipts.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class EnterpriseBusinessWorkflowConformanceTest {
    private DurablePostgresFixture.IsolatedDatabase ownedDatabase;
    private DataSource database;

    @BeforeEach
    void schema() throws Exception {
        ownedDatabase = DurablePostgresFixture.isolatedFaultDatabase();
        database = ownedDatabase.database();
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_business_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo-business/postgres")
            .load()
            .migrate();
        try (var c = database.getConnection();
                var s = c.createStatement()) {
            s.execute(
                    "CREATE TABLE IF NOT EXISTS enterprise_business_change(scope text,domain text,resource text,amount integer)");
        }
    }

    @AfterEach
    void closeDatabase() throws Exception {
        if (ownedDatabase != null) {
            ownedDatabase.close();
        }
    }

    static Stream<Arguments> domains() {
        return Arrays
            .stream(ProcessRuntimeMode.values())
            .flatMap(mode -> Stream
                .of("refund", "campaign")
                .map(domain -> Arguments.of(mode, domain)));
    }

    @ParameterizedTest
    @MethodSource("domains")
    void explicitProposalEvaluationAndExecutionAreVisibleAndCrossRunReplayDoesNotMutateTwice(ProcessRuntimeMode mode,
            String domain) throws Exception {
        Fixture f = new Fixture(mode, domain);
        for (int run = 0; run < 2; run++) {
            f.script();
            var result = f.run(3);
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo(domain + ":accepted:10");
            var toolMessages = result
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .toList();
            assertThat(toolMessages).hasSize(3);
            assertThat(toolMessages
                .stream()
                .map(message -> message.toolResultPayload().orElseThrow().requireTextOnly())
                .toList())
                .anyMatch(text -> text.contains("proposal"))
                .anyMatch(text -> text.contains("evaluation"));
        }
        assertThat(f.mutations).hasValue(1);
        assertThat(f.model.requests()).hasSize(6);
        assertThat(f.receipts.canonicalReceipt(f.operation())).contains(domain + ":accepted:10");
        try (var c = database.getConnection();
                var q = c.prepareStatement("SELECT count(*) FROM enterprise_business_change WHERE scope=?")) {
            q.setString(1, f.scope);
            try (var rows = q.executeQuery()) {
                rows.next();
                assertThat(rows.getLong(1)).isEqualTo(1);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("domains")
    void proposalAndEvaluationConsumeTheSameToolBudgetAndPreventUnbudgetedExecute(ProcessRuntimeMode mode,
            String domain) throws Exception {
        Fixture f = new Fixture(mode, domain);
        f.script();
        var result = f.run(2);
        assertThat(result.termination()).isNotEqualTo(RunTermination.COMPLETED);
        assertThat(f.mutations).hasValue(0);
        assertThat(f.receipts.canonicalReceipt(f.operation())).isEmpty();
    }

    @ParameterizedTest(name = "{0}: exact Inbox approval and committed SQL survive lost acknowledgement and restart")
    @EnumSource(ProcessRuntimeMode.class)
    void approvedSqlMutationReconcilesAfterCommitAcknowledgementLossWithoutAnotherDispatch(ProcessRuntimeMode mode)
            throws Exception {
        var fixture = new ApprovedWriteFixture(mode);
        var initialModel = new ScriptedModel("approved-business")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("refund"), "",
                    List.of(new ToolCall(ToolCallId.of("refund-call"), "execute", ApprovedWriteFixture.INPUT)))));
        var initialDeployment = fixture.deployment(initialModel, false);
        RunId run;
        PostgresDurableAgentInbox.PendingApproval pending;
        try (var first = fixture.host(initialDeployment)) {
            first.start();
            run = first
                .agents()
                .start(initialDeployment,
                        AgentRequest
                            .text("Review this exact refund")
                            .withLimits(RunLimits
                                .builder()
                                .maxProviderTurns(1)
                                .maxToolCalls(1)
                                .maxDuration(Duration.ofMinutes(2))
                                .build()))
                .id();
            DurableAgentFaultFixture.await(() -> !fixture.inbox().pending(run).isEmpty(), "real approval Inbox");
            assertThat(fixture.inbox().pending(run)).hasSize(1);
            pending = fixture.inbox().pending(run).get(0);
            assertThat(fixture.dispatches).hasValue(0);
            fixture.assertRows(0);
        }
        // New Host-owned adapters recover the exact persisted approval before any write is authorized.
        var approvalModel = new ScriptedModel("approved-business");
        var approval = DurableToolApprovalDecision.approve("refund-operator", "Exact amount and destination reviewed");
        try (var accepting = fixture.host(fixture.deployment(approvalModel, true))) {
            var inbox = fixture.inbox();
            assertThat(inbox.pending(run)).containsExactly(pending);
            var request = accepting.agents().approvalRequest(run, pending.requestRef(), pending.deadline());
            assertThat(request.approvalId()).isEqualTo(pending.approvalId());
            assertThat(request.call().toolName()).isEqualTo("execute");
            assertThat(request.call().id()).isEqualTo(ToolCallId.of("refund-call"));
            assertThat(request.call().input().raw()).isEqualTo(ApprovedWriteFixture.INPUT);
            assertThat(request.effectKind()).isEqualTo(EffectKind.WRITE);
            var exact = new ToolInvocation(run, request.turnId(), request.call().id(), request.call().toolName(),
                    request.call().input(), Map.of());
            assertThat(fixture.operation(exact)).isEqualTo(fixture.operation());
            assertThatThrownBy(() -> inbox.complete(RunId.of(UUID.randomUUID().toString()), pending.eventId(), approval,
                    accepting.agents()))
                .isInstanceOf(IllegalArgumentException.class);
            inbox.complete(run, pending.eventId(), approval, accepting.agents());
            inbox.complete(run, pending.eventId(), approval, accepting.agents());
            assertThat(inbox.pending(run)).isEmpty();
            assertThat(fixture.dispatches).hasValue(0);
            accepting.start();
            DurableAgentFaultFixture.await(() -> fixture.lostAcknowledgements.get() == 1,
                    "actual SQL commit followed by JDBC acknowledgement loss");
            DurableAgentFaultFixture.await(() -> fixture.unknownQueries.get() > 0
                    && fixture.unknownReconciliationRecorded(run), "returned UNKNOWN reconciliation persisted");
            assertThat(accepting.agents().result(run)).isInstanceOf(DurableAgentResult.NotCompleted.class);
        }
        assertThat(fixture.receipts().canonicalReceipt(fixture.operation())).contains(ApprovedWriteFixture.RESULT);
        fixture.assertRows(1);
        fixture.assertToolReceiptCount(run, 0);
        // This Host has a fresh, unscripted provider: only original-operation reconciliation can finish it.
        var recoveryModel = new ScriptedModel("approved-business");
        try (var reopened = fixture.host(fixture.deployment(recoveryModel, false))) {
            reopened.start();
            DurableAgentFaultFixture.await(() -> !(reopened.agents().result(run) instanceof DurableAgentResult.NotCompleted),
                    "approved business reconciliation after restart");
            assertThat(reopened.agents().result(run)).isInstanceOfSatisfying(DurableAgentResult.Completed.class, completed -> {
                assertThat(completed.result().termination()).isEqualTo(RunTermination.COMPLETED);
                assertThat(completed.result().text()).isEqualTo(ApprovedWriteFixture.RESULT);
            });
            fixture.inbox().complete(run, pending.eventId(), approval, reopened.agents());
            assertThat(fixture.inbox().pending(run)).isEmpty();
        }
        assertThat(initialModel.requests()).hasSize(1);
        assertThat(approvalModel.requests()).isEmpty();
        assertThat(recoveryModel.requests()).isEmpty();
        assertThat(fixture.dispatches).hasValue(1);
        assertThat(fixture.mutations).hasValue(1);
        assertThat(fixture.lostAcknowledgements).hasValue(1);
        assertThat(fixture.unknownQueries.get()).isPositive();
        assertThat(fixture.recoveredQueries.get()).isPositive();
        fixture.assertRows(1);
        fixture.assertToolReceiptCount(run, 1);
        fixture.assertEffectRecoveredWithoutRedispatch(run);
    }

    private final class ApprovedWriteFixture {
        private static final String INPUT =
                "{\"amount\":10,\"currency\":\"CNY\",\"order\":\"order-审批\"}";
        private static final String RESULT = "refund:accepted:10";
        private final String scope = UUID.randomUUID().toString();
        private final ProcessRuntimeMode mode;
        private final AtomicInteger dispatches = new AtomicInteger();
        private final AtomicInteger mutations = new AtomicInteger();
        private final AtomicInteger lostAcknowledgements = new AtomicInteger();
        private final AtomicInteger unknownQueries = new AtomicInteger();
        private final AtomicInteger recoveredQueries = new AtomicInteger();

        private ApprovedWriteFixture(ProcessRuntimeMode mode) {
            this.mode = mode;
        }

        private DurableAgentDeployment deployment(ScriptedModel model, boolean loseAcknowledgement) {
            Tool execute = Fixture.tool("execute", EffectKind.WRITE, true);
            Agent agent = Agent
                .builder()
                .id("approved-business")
                .version("1")
                .instructions("Review exact refund")
                .model(model)
                .tool(execute)
                .build();
            var source = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var target =
                    new PostgresBusinessReceipts(loseAcknowledgement ? loseCommitAcknowledgement() : database, scope, 5);
            var store = new PostgresDurableStore(database);
            var binding = BusinessToolBindings.permanentReceipt(new ResolvedTool(source, execute), "d".repeat(64),
                    EffectRecoveryPlan.reconcile(2, 100, Duration.ofMillis(100), Duration.ofSeconds(60)),
                    this::operation,
                    // This is a final destination/input veto; human permission comes from the native approval Wait.
                    operation()::equals, new BusinessToolBindings.BusinessTarget() {
                        public ToolResult execute(BusinessOperation operation, ToolInvocation invocation,
                                DurableEffectContext attempt) {
                            dispatches.incrementAndGet();
                            assertThat(invocation.input().raw()).isEqualTo(INPUT);
                            return ToolResult.success(target.execute(operation, connection -> {
                                try (var insert =
                                connection.prepareStatement("INSERT INTO enterprise_business_change VALUES (?,?,?,?)")) {
                                    insert.setString(1, scope);
                                    insert.setString(2, "refund");
                                    insert.setString(3, operation.resourceKey());
                                    insert.setInt(4, 10);
                                    assertThat(insert.executeUpdate()).isEqualTo(1);
                                }
                                mutations.incrementAndGet();
                                return RESULT;
                            }));
                        }

                        public BusinessProof query(BusinessOperation operation, DurableEffectContext attempt) {
                            if (loseAcknowledgement) {
                                // Simulate the old target connection remaining unavailable until Host reconstruction.
                                // UNKNOWN never authorizes another dispatch and cannot complete this Host's run.
                                unknownQueries.incrementAndGet();
                                return BusinessProof.unresolved(operation, BusinessProof.Kind.UNKNOWN);
                            }
                            recoveredQueries.incrementAndGet();
                            return target.query(operation);
                        }
                    }, BusinessToolBindings.failRunOnConflict(store));
            return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(DurableToolAdmissionDecision.requireApproval("r"
                                    + "efund.review", "Review exact refund", "refund-operator"))), Optional.empty(),
                            "e".repeat(64)));
        }

        private BusinessOperation operation(ToolInvocation invocation) {
            return BusinessOperation.of(scope, "order-审批", "refund-request", invocation);
        }

        private BusinessOperation operation() {
            return operation(
                    new ToolInvocation(RunId.of("expected"), TurnId.of("expected"), ToolCallId.of("expected"), "execute",
                            ToolInput.json(INPUT), Map.of()));
        }

        private PostgresBusinessReceipts receipts() {
            return new PostgresBusinessReceipts(database, scope, 5);
        }

        private PostgresDurableAgentInbox inbox() {
            return new PostgresDurableAgentInbox(database, scope, new SecretKeySpec(new byte[32], "AES"));
        }

        private DurableAgentHost host(DurableAgentDeployment deployment) {
            return new DurableAgentHost(new PostgresDurableStore(database), new PostgresDurableEvidenceStore(database,
                    scope, 5), digest -> Optional.of(deployment), inbox(), Clock.systemUTC(), config -> config
                .runtimeMode(mode)
                .shutdownTimeout(Duration.ofSeconds(5))
                .worker(
                        new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3), Duration.ofMillis(20),
                                Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(100), 100)), DurableAgentPublication.NONE);
        }

        private DataSource loseCommitAcknowledgement() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                Object value = DurableJdbcFaults.invoke(method, database, args);
                if (!(value instanceof Connection connection)) {
                    return value;
                }
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                            handle,
                                                                                                                            action,
                                                                                                                            arguments
                                                                                                                    ) -> {
                    Object result = DurableJdbcFaults.invoke(action, connection, arguments);
                    if (action.getName().equals("commit") && lostAcknowledgements.compareAndSet(0, 1)) {
                        throw new SQLException("Injected lost acknowledgement after business commit", "08006");
                    }
                    return result;
                });
            });
        }

        private void assertRows(long expected) throws Exception {
            try (var connection = database.getConnection();
                    var statement =
                    connection.prepareStatement("SELECT resource,amount FROM enterprise_business_change WHERE scope=?")) {
                statement.setString(1, scope);
                try (var rows = statement.executeQuery()) {
                    if (expected == 1) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isEqualTo("order-审批");
                        assertThat(rows.getInt(2)).isEqualTo(10);
                    }
                    assertThat(rows.next()).isFalse();
                }
            }
        }

        private void assertToolReceiptCount(RunId run, long expected) throws Exception {
            try (var connection = database.getConnection();
                    var statement = connection.prepareStatement(
                            "SELECT count(*) FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='tool'")) {
                statement.setString(1, scope);
                statement.setString(2, run.value());
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(expected);
                }
            }
        }

        private void assertEffectRecoveredWithoutRedispatch(RunId run) throws Exception {
            try (var connection = database.getConnection();
                    var statement = connection.prepareStatement(
                            "SELECT status,dispatch_attempts,reconcile_attempts FROM cf_durable_effect " + "WHERE run_id=? AND element_id='tool'")) {
                statement.setObject(1, UUID.fromString(run.value()));
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("COMPLETED");
                    assertThat(rows.getInt(2)).isEqualTo(1);
                    assertThat(rows.getInt(3)).isPositive();
                    assertThat(rows.next()).isFalse();
                }
            }
        }

        private boolean unknownReconciliationRecorded(RunId run) {
            try (var connection = database.getConnection();
                    var statement = connection.prepareStatement(
                            "SELECT status,reconcile_attempts FROM cf_durable_effect WHERE run_id=? AND element_id='tool'")) {
                statement.setObject(1, UUID.fromString(run.value()));
                try (var rows = statement.executeQuery()) {
                    return rows.next() && rows.getString(1).equals("UNKNOWN") && rows.getInt(2) > 0;
                }
            } catch (SQLException failure) {
                throw new IllegalStateException("Cannot inspect the persisted UNKNOWN reconciliation", failure);
            }
        }
    }

    private final class Fixture {
        final String scope = UUID.randomUUID().toString();
        final ProcessRuntimeMode mode;
        final String domain;
        final AtomicInteger mutations = new AtomicInteger();
        final ScriptedModel model = new ScriptedModel("enterprise");
        final PostgresDurableStore store = new PostgresDurableStore(database);
        final PostgresBusinessReceipts receipts = new PostgresBusinessReceipts(database, scope, 5);
        final DurableAgentDeployment deployment;

        Fixture(ProcessRuntimeMode mode, String domain) {
            this.mode = mode;
            this.domain = domain;
            Tool propose = tool("propose", EffectKind.READ_ONLY, false);
            Tool evaluate = tool("evaluate", EffectKind.READ_ONLY, false);
            Tool execute = tool("execute", EffectKind.WRITE, true);
            Agent agent = Agent
                .builder()
                .id("enterprise-" + domain)
                .version("1")
                .instructions("Propose, evaluate, then execute the approved exact business change")
                .model(model)
                .tool(propose)
                .tool(evaluate)
                .tool(execute)
                .build();
            var source = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var retry = EffectRecoveryPlan.retry(2, Duration.ofMillis(20), Duration.ofSeconds(10));
            BusinessApproval approval =
                    new BusinessApproval("trusted-approval", operation(), Instant.now().plusSeconds(120));
            var bindings = List.of(BusinessToolBindings.readOnly(new ResolvedTool(source, propose), "b".repeat(64), retry, (
                                                                                                                                   invocation,
                                                                                                                                   attempt
                                                                                                                           ) -> ToolResult.success(
                            "proposal:" + invocation.input().raw())),
                    BusinessToolBindings.readOnly(new ResolvedTool(source, evaluate), "c".repeat(64), retry, (invocation,
                                                                                                                     attempt
                                                                                                             ) -> ToolResult.success(
                            "evaluation:amount=10;policy=accepted")),
                    BusinessToolBindings.permanentReceipt(new ResolvedTool(source, execute), "d".repeat(64),
                            EffectRecoveryPlan.reconcile(2, 2, Duration.ofMillis(20), Duration.ofSeconds(10)),
                            invocation -> BusinessOperation.of(scope, domain + ":resource", domain + ":request",
                                    invocation), operation -> approval.permits(operation, Instant.now()),
                            new BusinessToolBindings.BusinessTarget() {
                                public ToolResult execute(BusinessOperation operation, ToolInvocation invocation,
                                        DurableEffectContext attempt) {
                                    return ToolResult.success(receipts.execute(operation, connection -> {
                                        mutations.incrementAndGet();
                                        try (var insert =
                                        connection.prepareStatement(
                                                "INSERT INTO enterprise_business_change VALUES (?,?,?,?)")) {
                                            insert.setString(1, scope);
                                            insert.setString(2, domain);
                                            insert.setString(3, operation.resourceKey());
                                            insert.setInt(4, 10);
                                            insert.executeUpdate();
                                        }
                                        return domain + ":accepted:10";
                                    }));
                                }

                                public BusinessProof query(BusinessOperation operation, DurableEffectContext attempt) {
                                    return receipts.query(operation);
                                }
                            }, BusinessToolBindings.failRunOnConflict(store)));
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), bindings,
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "e".repeat(64)));
        }

        BusinessOperation operation() {
            return BusinessOperation.of(scope, domain + ":resource", domain + ":request",
                    new ToolInvocation(RunId.of(UUID.randomUUID().toString()), TurnId.of("turn"), ToolCallId.of("call"),
                            "execute", ToolInput.json("{\"amount\":10}"), Map.of()));
        }

        void script() {
            for (String action : List.of("propose", "evaluate", "execute")) {
                model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of(action), "",
                        List.of(new ToolCall(ToolCallId.of(action), action, "{\"amount\":10}")))));
            }
        }

        AgentResult run(int tools) throws Exception {
            try (var host = DurableAgentFaultFixture.createHost(mode,
                    new PostgresDurableEvidenceStore(database, scope, 5), store, deployment)) {
                host.start();
                RunId run = host
                    .agents()
                    .start(deployment,
                            AgentRequest
                                .text(domain)
                                .withLimits(RunLimits
                                    .builder()
                                    .maxProviderTurns(3)
                                    .maxToolCalls(tools)
                                    .maxDuration(Duration.ofMinutes(1))
                                    .build()))
                    .id();
                DurableAgentFaultFixture.await(() -> !(host.agents().result(run) instanceof DurableAgentResult.NotCompleted),
                        "enterprise workflow");
                assertThat(host.agents().result(run)).isInstanceOf(DurableAgentResult.Completed.class);
                return ((DurableAgentResult.Completed) host.agents().result(run)).result();
            }
        }

        private static Tool tool(String name, EffectKind effect, boolean completes) {
            var builder = Tool
                .builder(name)
                .description(name)
                .effect(effect)
                .synchronous((invocation, context) -> {
                    throw new AssertionError("Use the frozen Durable binding");
                });
            if (completes) {
                builder.completesRun();
            }
            return builder.build();
        }
    }
}
