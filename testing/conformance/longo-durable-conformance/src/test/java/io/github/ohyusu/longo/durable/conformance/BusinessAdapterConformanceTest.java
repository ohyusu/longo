package io.github.ohyusu.longo.durable.conformance;

import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.business.BusinessApproval;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.durable.business.BusinessToolBindings;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.material.BusinessReceipt;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * External-consumer tests: these business receipts never enter the CompileFlow kernel schema.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class BusinessAdapterConformanceTest {
    private static DataSource database;
    private final String scope = "business-" + UUID.randomUUID();
    private final PostgresBusinessReceipts receipts = new PostgresBusinessReceipts(database, scope, 5);

    @BeforeAll
    static void schema() throws Exception {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_business_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo-business/postgres")
            .load()
            .migrate();
        try (var connection = database.getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    "CREATE TABLE IF NOT EXISTS business_test_changes(scope text, domain text, resource text, amount integer)");
        }
    }

    @Test
    void concurrentSameBusinessIntentAcrossRunsMutatesOnceAndDifferentIntentConflicts() throws Exception {
        BusinessOperation operation = operation("order-1", "refund-1", "100");
        AtomicInteger mutations = new AtomicInteger();
        var workers = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var futures = IntStream
                .range(0, 6)
                .mapToObj(index -> workers.submit(() -> {
                    start.await();
                    return receipts.execute(operation, connection -> {
                        mutations.incrementAndGet();
                        change(connection, "refund", "order-1", 100);
                        return "refunded:100";
                    });
                }))
                .toList();
            start.countDown();
            for (var future : futures) {
                assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo("refunded:100");
            }
        } finally {
            workers.shutdownNow();
        }
        assertThat(mutations).hasValue(1);
        assertThat(changes()).isEqualTo(1);
        assertThatThrownBy(() -> receipts.execute(operation("order-1", "refund-1", "200"), c -> "bad"))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        assertThatThrownBy(() -> receipts.execute(operation("order-2", "refund-1", "100"), c -> "bad"))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        assertThat(changes()).isEqualTo(1);
    }

    @Test
    void businessMutationAndReceiptRollBackTogether() throws Exception {
        BusinessOperation operation = operation("campaign-1", "publish-1", "10");
        assertThatThrownBy(() -> receipts.execute(operation, connection -> {
            change(connection, "campaign", "campaign-1", 10);
            throw new SQLException("injected after mutation before receipt");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(changes()).isZero();
        assertThat(receipts.query(operation).kind()).isEqualTo(BusinessProof.Kind.UNKNOWN);
        assertThat(receipts.execute(operation, connection -> {
            change(connection, "campaign", "campaign-1", 10);
            return "published:10";
        })).isEqualTo("published:10");
        assertThat(changes()).isEqualTo(1);
    }

    @Test
    void lostCommitAcknowledgementReplaysOriginalReceiptWithoutAnotherMutation() throws Exception {
        AtomicBoolean loseAck = new AtomicBoolean(true);
        DataSource faulty = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                              proxy,
                                                                                                                                              method,
                                                                                                                                              args
                                                                                                                                      ) -> {
            Object value = invoke(database, method, args);
            if (!method.getName().equals("getConnection")) {
                return value;
            }
            Connection original = (Connection) value;
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                        connection,
                                                                                                                        action,
                                                                                                                        arguments
                                                                                                                ) -> {
                Object result = invoke(original, action, arguments);
                if (action.getName().equals("commit") && loseAck.compareAndSet(true, false)) {
                    throw new SQLException("injected commit acknowledgement loss");
                }
                return result;
            });
        });
        var unreliable = new PostgresBusinessReceipts(faulty, scope, 5);
        BusinessOperation operation = operation("order-2", "refund-2", "25");
        assertThatThrownBy(() -> unreliable.execute(operation, connection -> {
            change(connection, "refund", "order-2", 25);
            return "refunded:25";
        })).isInstanceOf(IllegalStateException.class);
        assertThat(receipts.execute(operation, c -> {
            throw new AssertionError("must not reinvoke");
        })).isEqualTo("refunded:25");
        assertThat(changes()).isEqualTo(1);
    }

    @Test
    void unknownMutationBlocksRelatedWriteButAllowsQueriesAndUnrelatedWork() {
        BusinessOperation unknown = operation("order-3", "refund-old", "40");
        assertThat(receipts.registerExternal(unknown)).isTrue();
        assertThat(receipts.registerExternal(unknown)).isFalse();
        assertThat(receipts.query(unknown).kind()).isEqualTo(BusinessProof.Kind.UNKNOWN);
        assertThat(receipts.hasUnresolvedMutation("order-3")).isTrue();
        assertThatThrownBy(() -> receipts.execute(operation("order-3", "refund-new", "40"), c -> "unsafe"))
            .isInstanceOf(PostgresBusinessReceipts.UnresolvedOperationException.class);
        assertThat(receipts.execute(operation("campaign-2", "publish-2", "5"), c -> "published")).isEqualTo("published");
        receipts.confirm(unknown, "refunded:40");
        assertThat(receipts.hasUnresolvedMutation("order-3")).isFalse();
        assertThat(receipts.query(unknown).result().orElseThrow().requireTextOnly()).isEqualTo("refunded:40");
    }

    @Test
    void finiteWindowUsesFirstPersistedDeadlineAndCannotBeExtendedAfterExpiry() throws Exception {
        BusinessOperation operation = operation("order-window", "finite", "1");
        Instant deadline = receipts.finiteRetryPermit(operation, Duration.ofMillis(100)).orElseThrow();
        Thread.sleep(150);
        assertThat(receipts.finiteRetryPermit(operation, Duration.ofDays(1))).isEmpty();
        assertThat(new PostgresBusinessReceipts(database, scope, 5).finiteRetryPermit(operation, Duration.ofDays(365)))
            .isEmpty();
        assertThat(receipts.query(operation).kind()).isEqualTo(BusinessProof.Kind.UNKNOWN);
        // An issued permit cannot prevent an already paused request arriving after expiry.
        // Only the target's permanent receipt/conditional mutation can make that stronger promise.
        assertThat(deadline).isBefore(Instant.now());
        assertThat(receipts.hasUnresolvedMutation("order-window")).isTrue();
    }

    @Test
    void conflictingProofCannotOverwriteFirstBusinessResultOrRawSqlIdentity() throws Exception {
        BusinessOperation operation = operation("order-4", "refund-4", "50");
        receipts.execute(operation, c -> "refunded:50");
        receipts.confirm(operation, "refunded:50");
        assertThatThrownBy(() -> receipts.confirm(operation, "refunded:500"))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        assertThatThrownBy(() -> receipts.confirm(operation, "refunded:50"))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        try (var connection = database.getConnection();
                var update =
                connection.prepareStatement("UPDATE cfa_business_receipt SET result_text='forged' WHERE scope=?")) {
            update.setString(1, scope);
            assertThatThrownBy(update::executeUpdate).isInstanceOf(SQLException.class);
        }
        assertThat(receipts.query(operation).kind()).isEqualTo(BusinessProof.Kind.OPERATION_CONFLICT);
        assertThat(receipts.canonicalReceipt(operation)).contains("refunded:50");
        assertThat(receipts.hasUnresolvedMutation("order-4")).isTrue();
        assertThatThrownBy(() -> receipts.execute(operation, c -> "must not execute"))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        assertThatThrownBy(() -> receipts.execute(operation("order-4", "another", "1"), c -> "unsafe"))
            .isInstanceOf(PostgresBusinessReceipts.UnresolvedOperationException.class);
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("SELECT count(*) FROM cfa_business_result_proof WHERE scope=?")) {
            query.setString(1, scope);
            try (var rows = query.executeQuery()) {
                rows.next();
                assertThat(rows.getLong(1)).isEqualTo(2);
            }
        }
    }

    @Test
    void matchingTypedReceiptCannotClearConflictingEffectKnowledge() {
        var resource = TargetResource.order("target", "tenant", "app", "account", "orders", "order-typed");
        var operation = operation(resource.resourceId(), "refund-typed", "50");
        var original = receipts.executeReceipt(resource, operation, connection ->
                new PostgresBusinessReceipts.MutationResult(BusinessReceipt.Knowledge.APPLIED, ToolResult.success("ack")))
            .receipt().orElseThrow();
        receipts.confirmReceipt(original);
        var conflicting = new BusinessReceipt(resource, operation, BusinessReceipt.Knowledge.NOT_APPLIED, original.result());
        assertThatThrownBy(() -> receipts.confirmReceipt(conflicting))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        assertThatThrownBy(() -> receipts.confirmReceipt(original))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        assertThat(receipts.queryReceipt(resource, operation).kind()).isEqualTo(BusinessProof.Kind.OPERATION_CONFLICT);
        assertThat(receipts.hasUnresolvedMutation(resource.resourceId())).isTrue();
    }

    @Test
    void attemptFailureAndMissingReceiptNeverBecomeOperationNotExecuted() {
        BusinessOperation operation = operation("order-5", "refund-5", "5");
        for (var kind :
                List.of(BusinessProof.Kind.ATTEMPT_NOT_EXECUTED, BusinessProof.Kind.UNKNOWN,
                        BusinessProof.Kind.UNVERIFIABLE, BusinessProof.Kind.OPERATION_CONFLICT)) {
            assertThat(BusinessProof.unresolved(operation, kind).reconcile(operation))
                .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        }
        assertThat(BusinessProof.unresolved(operation, BusinessProof.Kind.OPERATION_NOT_EXECUTED).reconcile(operation))
            .isInstanceOf(EffectReconcileOutcome.ConfirmedNotExecuted.class);
        assertThatThrownBy(() -> BusinessProof
            .result(operation, ToolResult.success("done"))
            .reconcile(operation("order-5", "other", "5")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void concurrentConflictingConfirmationsRetainBothProofsAndAcceptOnlyOneOriginalResult() throws Exception {
        BusinessOperation operation = operation("contended", "contended", "10");
        assertThat(receipts.registerExternal(operation)).isTrue();
        var workers = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var attempts = List
                .of("result-a", "result-b")
                .stream()
                .map(result -> workers.submit(() -> {
                    start.await();
                    try {
                        receipts.confirm(operation, result);
                        return "accepted";
                    } catch (PostgresBusinessReceipts.BusinessConflictException conflict) {
                        return "conflict";
                    }
                }))
                .toList();
            start.countDown();
            assertThat(List.of(attempts.get(0).get(10, TimeUnit.SECONDS), attempts.get(1).get(10, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder("accepted", "conflict");
        } finally {
            workers.shutdownNow();
        }
        assertThat(receipts.canonicalReceipt(operation).orElseThrow()).isIn("result-a", "result-b");
        assertThat(receipts.query(operation).kind()).isEqualTo(BusinessProof.Kind.OPERATION_CONFLICT);
        assertThat(receipts.hasUnresolvedMutation("contended")).isTrue();
    }

    @Test
    void trustedScopeDoesNotLeakOrMutateAnotherTenantsBusinessReceipt() {
        BusinessOperation operation = operation("order-6", "refund-6", "5");
        receipts.execute(operation, c -> "tenant-a");
        var other = new PostgresBusinessReceipts(database, scope + "-other", 5);
        assertThatThrownBy(() -> other.query(operation)).isInstanceOf(IllegalArgumentException.class);
        BusinessOperation isolated = new BusinessOperation(scope + "-other", operation.resourceKey(),
                operation.businessKey(), operation.intentDigest());
        assertThat(other.query(isolated).kind()).isEqualTo(BusinessProof.Kind.UNKNOWN);
        assertThat(other.execute(isolated, c -> "tenant-b")).isEqualTo("tenant-b");
        assertThat(receipts.query(operation).result().orElseThrow().requireTextOnly()).isEqualTo("tenant-a");
    }

    @Test
    void finalArgumentsAndResourceChangesRequireFreshApprovalAndRevocationPreventsDispatch() {
        ToolInvocation original = invocation("{\"amount\":10}");
        BusinessOperation operation = BusinessOperation.of(scope, "campaign-3", "publish-3", original);
        Instant now = Instant.now();
        BusinessApproval approval = new BusinessApproval("approval", operation, now.plusSeconds(30));
        assertThat(approval.permits(operation, now)).isTrue();
        assertThat(approval.permits(BusinessOperation.of(scope, "campaign-3", "publish-3",
                        invocation("{\\\"amount\\" + "\":20}")), now))
            .isFalse();
        assertThat(approval.permits(BusinessOperation.of(scope, "campaign-other", "publish-3", original), now)).isFalse();
        assertThat(approval.permits(operation, now.plusSeconds(30))).isFalse();
        AtomicInteger dispatches = new AtomicInteger();
        AtomicBoolean authorized = new AtomicBoolean(false);
        Tool tool = Tool
            .builder("publish")
            .description("Publish campaign")
            .effect(EffectKind.WRITE)
            .synchronous((i, c) -> ToolResult.success("unused"))
            .build();
        var bound = BusinessToolBindings.permanentReceipt(new ResolvedTool(ContributionIdentity.of("business", "1"),
                tool), "a".repeat(64), EffectRecoveryPlan.reconcile(2, 2, Duration.ofMillis(1), Duration.ofSeconds(10)), i -> BusinessOperation.of(scope,
                "campaign-3", "publish-3", i), op -> authorized.get() && approval.permits(op, now), new BusinessToolBindings.BusinessTarget() {
            public ToolResult execute(BusinessOperation op, ToolInvocation i, DurableEffectContext a) {
                dispatches.incrementAndGet();
                return ToolResult.success("published");
            }

            public BusinessProof query(BusinessOperation op, DurableEffectContext a) {
                return BusinessProof.result(op, ToolResult.success("published"));
            }
        }, (invocation, proof) -> {
            throw new AssertionError("No conflict expected");
        });
        var attempt = new DurableEffectContext("effect", now.plusSeconds(10));
        assertThat(bound.executor().execute(original, attempt).errorCode()).isEqualTo("business.authorization_revoked");
        assertThat(dispatches).hasValue(0);
        authorized.set(true);
        assertThat(bound.executor().execute(original, attempt).outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        authorized.set(false);
        assertThat(bound.reconciler().orElseThrow().reconcile(original, attempt))
            .isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
        assertThat(dispatches).hasValue(1);
    }

    @Test
    void finiteBindingStopsNewDispatchAfterTheOriginalWindowExpires() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ToolInvocation invocation = invocation("{\"amount\":10}");
        Tool tool = Tool
            .builder("publish")
            .description("Publish")
            .effect(EffectKind.WRITE)
            .synchronous((i, c) -> ToolResult.success("unused"))
            .build();
        var bound = BusinessToolBindings.finiteWindow(new ResolvedTool(ContributionIdentity.of("business", "1"), tool),
                "a".repeat(64), EffectRecoveryPlan.retry(2, Duration.ofMillis(1), Duration.ofSeconds(10)),
                i -> BusinessOperation.of(scope, "finite-resource", "finite-key", i), op -> true, receipts,
                Duration.ofMillis(100),
                (op, i, attempt) -> {
                    calls.incrementAndGet();
                    throw new IllegalStateException("response lost");
                }, (i, proof) -> {
                    throw new AssertionError("No conflict expected");
                });
        var attempt = new DurableEffectContext("effect", Instant.now().plusSeconds(10));
        assertThatThrownBy(() -> bound.executor().execute(invocation, attempt)).isInstanceOf(
                IllegalStateException.class);
        Thread.sleep(150);
        assertThat(bound.executor().execute(invocation, attempt).outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        assertThat(calls).hasValue(1);
        assertThat(receipts.hasUnresolvedMutation("finite-resource")).isTrue();
    }

    @Test
    void verifiedConflictUsesTheOwningRunsFirstStopAndForeignProofCannotStopIt() {
        AtomicInteger stops = new AtomicInteger();
        ToolInvocation invocation = invocation("{}");
        var store = (DurableStore) Proxy.newProxyInstance(getClass()
            .getClassLoader(), new Class<?>[] {DurableStore.class}, (proxy,
                                                                                                                      method,
                                                                                                                      args
                                                                                                              ) -> {
            if (!method.getName().equals("requestFailure")) {
                throw new AssertionError(method.getName());
            }
            var command = (DurableStore.FailureStopCommand) args[0];
            assertThat(command.runId().value()).isEqualTo(invocation.runId().value());
            assertThat(command.origin()).isEqualTo("BUSINESS_PROOF");
            assertThat(command.failureCode()).isEqualTo("OPERATION_CONFLICT");
            stops.incrementAndGet();
            return null;
        });
        BusinessOperation exact = BusinessOperation.of(scope, "resource", "key", invocation);
        AtomicBoolean foreign = new AtomicBoolean(true);
        Tool tool = Tool
            .builder("publish")
            .description("Publish")
            .effect(EffectKind.WRITE)
            .synchronous((i, c) -> ToolResult.success("unused"))
            .build();
        var bound = BusinessToolBindings.queryable(new ResolvedTool(ContributionIdentity.of("business", "1"), tool),
                "b".repeat(64), EffectRecoveryPlan.reconcile(2, 2, Duration.ofMillis(1), Duration.ofSeconds(10)),
                i -> exact, op -> true, new BusinessToolBindings.BusinessTarget() {
                    public ToolResult execute(BusinessOperation op, ToolInvocation i, DurableEffectContext a) {
                        throw new AssertionError("Query must not dispatch");
                    }

                    public BusinessProof query(BusinessOperation op, DurableEffectContext a) {
                        return BusinessProof.unresolved(foreign.get() ? operation("other", "other", "other") : exact,
                                BusinessProof.Kind.OPERATION_CONFLICT);
                    }
                }, BusinessToolBindings.failRunOnConflict(store));
        var attempt = new DurableEffectContext("effect", Instant.now().plusSeconds(10));
        assertThatThrownBy(() -> bound.reconciler().orElseThrow().reconcile(invocation, attempt))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(stops).hasValue(0);
        foreign.set(false);
        assertThat(bound.reconciler().orElseThrow().reconcile(invocation, attempt))
            .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        assertThat(stops).hasValue(1);
    }

    @Test
    void uncertainCommitAndFailedAbortNeverReturnAnActiveConnectionToThePool() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        AtomicInteger resets = new AtomicInteger();
        var connectionRef = new AtomicReference<Connection>();
        DataSource unsafePool = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                                  proxy,
                                                                                                                                                  method,
                                                                                                                                                  args
                                                                                                                                          ) -> {
            Object value = invoke(database, method, args);
            if (!method.getName().equals("getConnection")) {
                return value;
            }
            Connection connection = (Connection) value;
            connectionRef.set(connection);
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (ignored,
                                                                                                                        action,
                                                                                                                        arguments
                                                                                                                ) -> {
                if (action.getName().equals("close")) {
                    closes.incrementAndGet();
                }
                if (action.getName().equals("setAutoCommit") && Boolean.TRUE.equals(arguments[0])) {
                    resets.incrementAndGet();
                }
                if (action.getName().equals("rollback") || action.getName().equals("abort")) {
                    throw new SQLException("injected cleanup failure");
                }
                Object result = invoke(connection, action, arguments);
                if (action.getName().equals("commit")) {
                    throw new SQLException("injected committed acknowledgement loss");
                }
                return result;
            });
        });
        BusinessOperation operation = operation("quarantine", "quarantine", "1");
        try {
            assertThatThrownBy(() -> new PostgresBusinessReceipts(unsafePool, scope, 5)
                .execute(operation, c -> "committed"))
                .isInstanceOf(IllegalStateException.class);
            assertThat(closes).hasValue(0);
            assertThat(resets).hasValue(0);
            assertThat(receipts.canonicalReceipt(operation)).contains("committed");
        } finally {
            // The test owns this known-committed physical connection; production quarantines its unknown handle.
            if (connectionRef.get() != null) {
                connectionRef.get().close();
            }
        }
    }

    @Test
    void finiteRecoveryReadsHistoricalResultAndConflictEvenAfterNewWriteAuthorizationIsRevoked() {
        ToolInvocation invocation = invocation("{}");
        BusinessOperation operation = BusinessOperation.of(scope, "historical", "historical", invocation);
        receipts.execute(operation, c -> "original-result");
        AtomicInteger conflicts = new AtomicInteger();
        Tool tool = Tool
            .builder("publish")
            .description("Publish")
            .effect(EffectKind.WRITE)
            .synchronous((i, c) -> ToolResult.success("unused"))
            .build();
        var bound = BusinessToolBindings.finiteWindow(new ResolvedTool(ContributionIdentity.of("business", "1"), tool),
                "b".repeat(64), EffectRecoveryPlan.retry(2, Duration.ofMillis(1), Duration.ofSeconds(10)),
                i -> operation, op -> false, receipts, Duration.ofSeconds(1),
                (op, i, a) -> {
                    throw new AssertionError("Revoked recovery must not dispatch");
                }, (i, proof) -> conflicts.incrementAndGet());
        var attempt = new DurableEffectContext("effect", Instant.now().plusSeconds(10));
        assertThat(bound.executor().execute(invocation, attempt).requireTextOnly()).isEqualTo("original-result");
        assertThatThrownBy(() -> receipts.confirm(operation, "contradiction"))
            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
        ToolResult conflicting = bound.executor().execute(invocation, attempt);
        assertThat(conflicting.errorCode()).isEqualTo("business.proof_conflict");
        assertThat(conflicting.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        assertThat(conflicting.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(conflicts).hasValue(1);
    }

    @Test
    void revokedFiniteRetryPreservesUnknownCommittedMutationUntilOriginalReceiptArrives() throws Exception {
        ToolInvocation invocation = invocation("{\"amount\":10}");
        BusinessOperation operation = BusinessOperation.of(scope, "revoked-resource", "revoked-key", invocation);
        AtomicBoolean authorized = new AtomicBoolean(true);
        AtomicInteger dispatches = new AtomicInteger();
        Tool tool = Tool
            .builder("publish")
            .description("Publish")
            .effect(EffectKind.WRITE)
            .synchronous((i, c) -> ToolResult.success("unused"))
            .build();
        var bound = BusinessToolBindings.finiteWindow(new ResolvedTool(ContributionIdentity.of("business", "1"), tool),
                "c".repeat(64), EffectRecoveryPlan.retry(3, Duration.ofMillis(1), Duration.ofSeconds(10)),
                i -> operation, op -> authorized.get(), receipts, Duration.ofMinutes(1),
                (op, i, attempt) -> {
                    dispatches.incrementAndGet();
                    try (Connection connection = database.getConnection()) {
                        change(connection, "publish", "revoked-resource", 10);
                    } catch (SQLException failure) {
                        throw new IllegalStateException(failure);
                    }
                    throw new IllegalStateException("Target committed but its acknowledgement was lost");
                }, (i, proof) -> {
                    throw new AssertionError("No conflicting proof expected");
                });
        var attempt = new DurableEffectContext("effect", Instant.now().plusSeconds(10));
        assertThatThrownBy(() -> bound.executor().execute(invocation, attempt))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Target committed but its acknowledgement was lost");
        assertThat(changes()).isEqualTo(1);

        authorized.set(false);
        ToolResult refusedRetry = bound.executor().execute(invocation, attempt);
        assertThat(refusedRetry.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        assertThat(refusedRetry.errorCode()).isEqualTo("business.authorization_revoked");
        assertThat(dispatches).hasValue(1);
        assertThat(receipts.query(operation).kind()).isEqualTo(BusinessProof.Kind.UNKNOWN);
        assertThat(receipts.hasUnresolvedMutation("revoked-resource")).isTrue();

        receipts.confirm(operation, "published-once");
        ToolResult recovered = bound.executor().execute(invocation, attempt);
        assertThat(recovered.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(recovered.requireTextOnly()).isEqualTo("published-once");
        assertThat(receipts.hasUnresolvedMutation("revoked-resource")).isFalse();
        assertThat(dispatches).hasValue(1);
        assertThat(changes()).isEqualTo(1);
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conflictingProofAfterProviderDispatchDoesNotInventAKnownFailure(boolean conflictAlreadyRecorded) {
        ToolInvocation invocation = invocation("{}");
        BusinessOperation operation = BusinessOperation.of(scope, "dispatch-conflict", "dispatch-conflict", invocation);
        AtomicInteger dispatches = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        Tool tool = Tool.builder("publish").description("Publish").effect(EffectKind.WRITE)
            .synchronous((i, c) -> ToolResult.success("unused")).build();
        var bound = BusinessToolBindings.finiteWindow(
                new ResolvedTool(ContributionIdentity.of("business", "1"), tool), "d".repeat(64),
                EffectRecoveryPlan.retry(2, Duration.ofMillis(1), Duration.ofSeconds(10)),
                i -> operation, op -> true, receipts, Duration.ofMinutes(1),
                (op, i, attempt) -> {
                    dispatches.incrementAndGet();
                    receipts.confirm(op, "first-verified-success");
                    if (conflictAlreadyRecorded) {
                        // Contradictory proof arrives before the in-flight call returns the original result.
                        assertThatThrownBy(() -> receipts.confirm(op, "conflicting-verified-success"))
                            .isInstanceOf(PostgresBusinessReceipts.BusinessConflictException.class);
                        return "first-verified-success";
                    }
                    return "conflicting-verified-success";
                }, (i, proof) -> {
                    assertThat(proof.operation()).isEqualTo(operation);
                    assertThat(proof.kind()).isEqualTo(BusinessProof.Kind.OPERATION_CONFLICT);
                    conflicts.incrementAndGet();
                });
        var attempt = new DurableEffectContext("effect", Instant.now().plusSeconds(10));
        ToolResult result = bound.executor().execute(invocation, attempt);
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(result.errorCode()).isEqualTo("business.proof_conflict");
        assertThat(receipts.canonicalReceipt(operation)).contains("first-verified-success");
        assertThat(receipts.hasUnresolvedMutation("dispatch-conflict")).isTrue();
        assertThat(receipts.query(operation).reconcile(operation))
            .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        assertThat(dispatches).hasValue(1);
        assertThat(conflicts).hasValue(1);
    }

    private BusinessOperation operation(String resource, String key, String intent) {
        return new BusinessOperation(scope, resource, key, BusinessOperation.digest(resource, key, intent));
    }

    private ToolInvocation invocation(String input) {
        return new ToolInvocation(RunId.of(UUID.randomUUID().toString()), TurnId.of("turn"), ToolCallId.of("call"),
                "publish", ToolInput.json(input), Map.of());
    }

    private void change(Connection connection, String domain, String resource, int amount) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO business_test_changes VALUES (?,?,?,?)")) {
            statement.setString(1, scope);
            statement.setString(2, domain);
            statement.setString(3, resource);
            statement.setInt(4, amount);
            statement.executeUpdate();
        }
    }

    private int changes() throws SQLException {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement("SELECT count(*) FROM business_test_changes WHERE scope=?")) {
            statement.setString(1, scope);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
