package io.github.ohyusu.longo.durable.conformance;

import java.util.concurrent.atomic.AtomicInteger;
import org.postgresql.ds.PGSimpleDataSource;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.PreparedAdmission;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.SessionTarget;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableSubmissionQueue;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission.Request;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission.State;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.runtime.DefaultDurableProcessEngine;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Real PostgreSQL acceptance/promotion cuts; no queue-owned execution scheduler.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_PROTOCOL_TEST_URL", matches = ".+")
class SubmissionQueueConformanceTest {
    private static DataSource database;
    private static final ProcessDefinition DEFINITION = ProcessDefinition.inline(ProcessModelType.TBBPM, "queued-input",
            "<bpm code=\"queued-input\" name=\"Queued input\">" + "<start id=\"start\"><transition to=\"end\"/></start>"
            + "<end id=\"end\"/></bpm>");

    @BeforeAll
    static void schema() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("LONGO_PROTOCOL_TEST_URL"));
        source.setUser(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_PASSWORD", ""));
        source.setConnectTimeout(3);
        source.setSocketTimeout(10);
        database = source;
        DurablePostgresFixture.migrate(database);
    }

    @Test
    void queuedAcceptanceNeverAllocatesRunOrChangesActiveHistoryAndReplayPrecedesCapacity() {
        try (Fixture f = new Fixture()) {
            var active =
                    f.protocol.submit("active", bytes("active"), Optional.of(new SessionTarget("session", 0)),
                            f::prepare);
            Request one = request("one");
            var accepted = f.queue.accept(one, 1);
            assertThat(accepted.state()).isEqualTo(State.PENDING);
            assertThat(accepted.runId()).isNull();
            assertThat(f.protocol.sessionHead("session")).isEqualTo(1);
            assertThat(f.protocol.sessionFacts("session", 0, 256)).hasSize(1);
            assertThat(f.queue.candidate("session")).isEmpty();
            assertThat(f.queue.accept(one, 1)).isEqualTo(accepted);
            failure(() -> f.queue.accept(request("two"), 1), Failure.QUEUE_FULL);
            assertThat(f.queue.lookup("two")).isEmpty();
            f.complete(active.runId());
        }
    }

    @Test
    void earliestQueuedInputWinsAndDirectAdmissionCannotOvertakeIt() {
        try (Fixture f = new Fixture()) {
            f.queue.accept(request("one"), 10);
            f.queue.accept(request("two"), 10);
            failure(() -> f.protocol.submit("immediate", bytes("new"), Optional.of(new SessionTarget("session", 0)),
                            f::prepare), Failure.QUEUE_PENDING);
            assertThat(f.protocol.lookup("immediate", bytes("new"))).isEmpty();
            var first = f.queue.candidate("session").orElseThrow();
            assertThat(first.submission().request().requestId()).isEqualTo("one");
            var applied = f.queue.promote(first, f.prepare());
            assertThat(applied.appliedSessionHead()).isZero();
            assertThat(applied.appliedHistoryHead()).isZero();
            assertThat(f.queue.candidate("session")).isEmpty();
            f.complete(applied.runId());
            var second = f.queue.candidate("session").orElseThrow();
            assertThat(second.submission().request().requestId()).isEqualTo("two");
            assertThat(second.historyHead()).isEqualTo(2);
            var next = f.queue.promote(second, f.prepare());
            f.complete(next.runId());
            assertThat(f.queue.pendingSessions(10)).isEmpty();
        }
    }

    @Test
    void preparationHeadConflictDoesNotAppendInputOrCreateRunAndFreshCandidateCanApply() {
        try (Fixture f = new Fixture()) {
            f.queue.accept(request("request"), 10);
            var before = f.queue.candidate("session").orElseThrow();
            var abandoned = f.prepare();
            f.protocol.mutate("edit", new SessionTarget("session", 0), bytes("edit"), fact("edit"));
            failure(() -> f.queue.promote(before, abandoned), Failure.HEAD_CONFLICT);
            assertThat(f.store.findRun(abandoned.run().runId())).isEmpty();
            assertThat(f.protocol.sessionHead("session")).isEqualTo(1);
            assertThat(f.queue.lookup("request").orElseThrow().state()).isEqualTo(State.PENDING);
            var after = f.queue.candidate("session").orElseThrow();
            assertThat(after.historyHead()).isEqualTo(1);
            var applied = f.queue.promote(after, f.prepare());
            f.complete(applied.runId());
        }
    }

    @Test
    void fixedHistoryRemainsFrozenWhileApplicationUsesCurrentAppendHead() {
        try (Fixture f = new Fixture()) {
            Request base = request("fixed");
            Request fixed = new Request(base.requestId(), base.canonicalIntent(), base.sessionId(), 0L,
                    base.definitionId(), base.payload(), base.expiresAt(), base.executionDeadline());
            f.queue.accept(fixed, 10);
            f.protocol.mutate("edit", new SessionTarget("session", 0), bytes("edit"), fact("edit"));
            var candidate = f.queue.candidate("session").orElseThrow();
            assertThat(candidate.historyHead()).isZero();
            assertThat(candidate.sessionHead()).isEqualTo(1);
            var applied = f.queue.promote(candidate, f.prepare());
            assertThat(applied.appliedHistoryHead()).isZero();
            assertThat(applied.appliedSessionHead()).isEqualTo(1);
            f.complete(applied.runId());
        }
    }

    @Test
    void withdrawalAndPromotionHaveExactlyOneWinner() throws Exception {
        try (Fixture f = new Fixture()) {
            Request request = request("race");
            f.queue.accept(request, 10);
            var candidate = f.queue.candidate("session").orElseThrow();
            var prepared = f.prepare();
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var promotion = pool.submit(() -> {
                    start.await();
                    return f.queue.promote(candidate, prepared);
                });
                var withdrawal = pool.submit(() -> {
                    start.await();
                    return f.queue.withdraw(request.requestId(), request.canonicalIntent());
                });
                start.countDown();
                var one = promotion.get(20, TimeUnit.SECONDS);
                var two = withdrawal.get(20, TimeUnit.SECONDS);
                assertThat(one.state()).isEqualTo(two.state()).isIn(State.APPLIED, State.WITHDRAWN);
                assertThat(f.protocol.sessionHead("session")).isEqualTo(one.state() == State.APPLIED ? 1 : 0);
                assertThat(f.store.findRun(prepared.run().runId()).isPresent()).isEqualTo(one.state() == State.APPLIED);
                if (one.state() == State.APPLIED) {
                    f.complete(one.runId());
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void exactAcceptedSemanticsCannotDriftEvenWhenCanonicalBytesAreReused() {
        try (Fixture f = new Fixture()) {
            Request accepted = request("stable");
            f.queue.accept(accepted, 10);
            Request moved = new Request(accepted.requestId(), accepted.canonicalIntent(), accepted.sessionId(), null,
                    accepted.definitionId(), accepted.payload(), accepted.expiresAt(),
                    accepted.executionDeadline().plusSeconds(1));
            failure(() -> f.queue.accept(moved, 10), Failure.INTENT_CONFLICT);
            Request changed = new Request(accepted.requestId(), accepted.canonicalIntent(), accepted.sessionId(), null,
                    "changed-definition", accepted.payload(), accepted.expiresAt(), accepted.executionDeadline());
            failure(() -> f.queue.accept(changed, 10), Failure.INTENT_CONFLICT);
            failure(() -> f.queue.withdraw(accepted.requestId(), bytes("other")), Failure.INTENT_CONFLICT);
            var otherScope = new PostgresDurableSubmissionQueue(
                    new PostgresDurableAgentProtocol(UUID.randomUUID().toString(), f.admission));
            assertThat(otherScope.lookup(accepted.requestId())).isEmpty();
            failure(() -> otherScope.withdraw(accepted.requestId(), accepted.canonicalIntent()), Failure.NOT_FOUND);
        }
    }

    @Test
    void rejectionUnblocksNextInputAndIsAnImmutablePermanentDisposition() throws Exception {
        try (Fixture f = new Fixture()) {
            Request invalid = request("invalid");
            f.queue.accept(invalid, 10);
            f.queue.accept(request("good"), 10);
            assertThat(f.queue
                .reject(invalid.requestId(), invalid.canonicalIntent(), "unsupported request schema")
                .state())
                .isEqualTo(State.REJECTED);
            assertThat(f.queue.withdraw(invalid.requestId(), invalid.canonicalIntent()).state()).isEqualTo(
                    State.REJECTED);
            assertThat(f.queue.candidate("session").orElseThrow().submission().request().requestId()).isEqualTo("good");
            try (var connection = database.getConnection();
                    var statement = connection.prepareStatement(
                            "UPDATE cfa_durable_submission SET state='PENDING',decided_at=NULL,rejection_reason=NULL "
                            + "WHERE scope_id=? AND request_id=?")) {
                statement.setString(1, f.scope);
                statement.setString(2, invalid.requestId());
                assertThatThrownBy(statement::executeUpdate).isInstanceOf(SQLException.class);
            }
        }
    }

    @Test
    void expirationIsRecordedAndNeverExtendsOriginalDeadlineOnReplay() throws Exception {
        try (Fixture f = new Fixture()) {
            Request base = request("expires");
            Request expires = new Request(base.requestId(), base.canonicalIntent(), base.sessionId(), null,
                    base.definitionId(), base.payload(), Instant.now().plusSeconds(1), base.executionDeadline());
            f.queue.accept(expires, 10);
            Thread.sleep(1100);
            // Expired input must not require a live promoter to unblock a new immediate request.
            var immediate = f.protocol.submit("after-expiry", bytes("after-expiry"),
                    Optional.of(new SessionTarget("session", 0)), f::prepare);
            var terminal = f.queue.accept(expires, 1);
            assertThat(terminal.state()).isEqualTo(State.EXPIRED);
            assertThat(terminal.request().expiresAt()).isEqualTo(expires.expiresAt());
            assertThat(f.protocol.sessionHead("session")).isEqualTo(1);
            f.complete(immediate.runId());
        }
    }

    @Test
    void rollbackOfNativeStartLeavesSubmissionPendingWithoutAdmissionOrInput() {
        var writes = new AtomicInteger();
        var staged = new java.util.concurrent.atomic.AtomicReference<ProcessRunId>();
        try (Fixture f = new Fixture(
                AtomicAdmissionProjectionConformanceTest.admissionWrites(database, writes, staged::get))) {
            f.queue.accept(request("rollback"), 10);
            var candidate = f.queue.candidate("session").orElseThrow();
            var original = f.prepare();
            staged.set(original.run().runId());
            failure(() -> f.queue.promote(candidate, original), Failure.STORE_UNAVAILABLE);
            assertThat(writes).hasValue(1);
            assertThat(f.store.findRun(original.run().runId())).isEmpty();
            assertThat(f.protocol.lookup("rollback", bytes("intent-rollback"))).isEmpty();
            assertThat(f.protocol.sessionHead("session")).isZero();
            assertThat(f.queue.lookup("rollback").orElseThrow().state()).isEqualTo(State.PENDING);
        }
    }

    @Test
    void lostCommitAcknowledgementsRecoverAcceptedInputAndOriginalAppliedRun() {
        var armed = new AtomicBoolean();
        try (Fixture f = new Fixture(lostAck(armed))) {
            var queue = f.queue;
            Request request = request("ack");
            armed.set(true);
            var accepted = queue.accept(request, 10);
            assertThat(armed).isFalse();
            var candidate = queue.candidate("session").orElseThrow();
            var prepared = f.prepare();
            armed.set(true);
            var applied = queue.promote(candidate, prepared);
            assertThat(armed).isFalse();
            assertThat(applied.sequence()).isEqualTo(accepted.sequence());
            assertThat(applied.runId()).isEqualTo(prepared.run().runId());
            var unnecessary = f.prepare();
            assertThat(queue.promote(candidate, unnecessary).runId()).isEqualTo(applied.runId());
            assertThat(f.store.findRun(unnecessary.run().runId())).isEmpty();
            assertThat(f.protocol.sessionFacts("session", 0, 256)).hasSize(1);
            f.complete(applied.runId());
        }
    }

    @Test
    void simultaneousPromotersCreateOnlyOneRunAndSessionInput() throws Exception {
        try (Fixture f = new Fixture()) {
            f.queue.accept(request("promoters"), 10);
            var candidate = f.queue.candidate("session").orElseThrow();
            var first = f.prepare();
            var second = f.prepare();
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var one = pool.submit(() -> {
                    start.await();
                    return f.queue.promote(candidate, first);
                });
                var two = pool.submit(() -> {
                    start.await();
                    return f.queue.promote(candidate, second);
                });
                start.countDown();
                var applied = one.get(20, TimeUnit.SECONDS);
                assertThat(two.get(20, TimeUnit.SECONDS).runId()).isEqualTo(applied.runId());
                assertThat(f.protocol.sessionFacts("session", 0, 256)).hasSize(1);
                assertThat(
                        f.store.findRun(first.run().runId()).isPresent() ^ f.store
                            .findRun(second.run().runId())
                            .isPresent())
                    .isTrue();
                f.complete(applied.runId());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void discoveryCursorVisitsLaterSessionsWithoutSettlingBlockedEarlierInput() {
        try (Fixture f = new Fixture()) {
            Request first = request("blocked");
            Request base = request("later");
            Request second = new Request(base.requestId(), base.canonicalIntent(), "other-session", null,
                    base.definitionId(), base.payload(), base.expiresAt(), base.executionDeadline());
            f.queue.accept(first, 10);
            f.queue.accept(second, 10);
            var pageOne = f.queue.pendingSessionsAfter(0, 1);
            assertThat(pageOne).hasSize(1);
            assertThat(pageOne.get(0).sessionId()).isEqualTo("session");
            var pageTwo = f.queue.pendingSessionsAfter(pageOne.get(0).firstSequence(), 1);
            assertThat(pageTwo).hasSize(1);
            assertThat(pageTwo.get(0).sessionId()).isEqualTo("other-session");
            assertThat(f.queue.pendingSessionsAfter(pageTwo.get(0).firstSequence(), 1)).isEmpty();
            assertThat(f.queue.lookup(first.requestId()).orElseThrow().state()).isEqualTo(State.PENDING);
            assertThat(f.queue.pendingSessionsAfter(0, 1)).isEqualTo(pageOne);
        }
    }

    @Test
    void projectionCursorCanTraversePastAnUnsettledRunAndWrapWithoutLosingWork() {
        try (Fixture f = new Fixture()) {
            var one = f.protocol.submit("projection-one", bytes("one"),
                    Optional.of(new SessionTarget("first-session", 0)), f::prepare);
            f.seal(one.runId());
            var two = f.protocol.submit("projection-two", bytes("two"),
                    Optional.of(new SessionTarget("second-session", 0)), f::prepare);
            f.seal(two.runId());
            var pageOne = f.protocol.pendingProjectionAfter(null, 1);
            var pageTwo = f.protocol.pendingProjectionAfter(pageOne.get(0), 1);
            assertThat(pageOne).hasSize(1);
            assertThat(pageTwo).hasSize(1);
            assertThat(pageOne.get(0)).isNotEqualTo(pageTwo.get(0));
            assertThat(f.protocol.pendingProjectionAfter(pageTwo.get(0), 1)).isEmpty();
            assertThat(f.protocol.pendingProjectionAfter(null, 1)).isEqualTo(pageOne);
            assertThat(f.protocol.project(one.runId(), 256).settled()).isTrue();
            assertThat(f.protocol.project(two.runId(), 256).settled()).isTrue();
        }
    }

    private static Request request(String key) {
        return new Request(key, bytes("intent-" + key), "session", null, "immutable-definition/v1",
                bytes("payload-" + key), Instant.now().plusSeconds(60), Instant.now().plusSeconds(120));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static DurableStore.Emission fact(String value) {
        return new DurableStore.Emission("conformance.fact/v1", new DurableStore.Envelope(bytes(value)));
    }

    private static void failure(Runnable action, Failure expected) {
        assertThatThrownBy(action::run)
            .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> assertThat(failure.failure())
                .isEqualTo(expected));
    }

    private static final class Fixture implements AutoCloseable {
        final String scope = UUID.randomUUID().toString();
        final PostgresDurableStore store;
        final DefaultDurableProcessEngine engine;
        final PostgresDurableAdmission admission;
        final PostgresDurableAgentProtocol protocol;
        final PostgresDurableSubmissionQueue queue;

        Fixture() {
            this(database);
        }

        Fixture(DataSource transactionSource) {
            store = new PostgresDurableStore(transactionSource);
            engine = (DefaultDurableProcessEngine) DurableProcessEngineFactory.create(DurableProcessEngineConfig
                    .builder(store)
            .extensionResources(DurablePostgresFixture.controlOnlyResources(database, java.util.UUID.randomUUID().toString()))
                    .worker(new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(30),
                            Duration.ofMillis(100), Duration.ofSeconds(1), 100, 16, 1, 1, 1))
                    .build());
            admission = PostgresDurableAdmission.bind(engine);
            protocol = new PostgresDurableAgentProtocol(scope, admission);
            queue = new PostgresDurableSubmissionQueue(protocol);
        }

        PreparedAdmission prepare() {
            return new PreparedAdmission(admission.prepare(new ProcessRunId(UUID.randomUUID().toString()), DEFINITION,
                            Map.of()), fact("input"));
        }

        void complete(ProcessRunId run) {
            seal(run);
            assertThat(protocol.project(run, 256).settled()).isTrue();
        }

        void seal(ProcessRunId run) {
            var claim =
                    store
                .claimRun(new DurableStore.RunClaimRequest("queue-test", Duration.ofMinutes(1)))
                .orElseThrow();
            assertThat(claim.lease().runId()).isEqualTo(run);
            assertThat(store.commitTurn(claim.lease(),
                    new DurableStore.TurnCommit(List.of(), List.of(),
                            new DurableStore.SucceededTurn(new DurableStore.Envelope(bytes("{}"))),
                            List.of(fact("answer")))))
                .isTrue();
        }

        @Override
        public void close() {
            engine.close();
        }
    }

    private static DataSource lostAck(AtomicBoolean armed) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                 proxy,
                                                                                                                                 method,
                                                                                                                                 args
                                                                                                                         ) -> {
            try {
                Object result = method.invoke(database, args);
                if (!(result instanceof Connection connection)) {
                    return result;
                }
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                            ignored,
                                                                                                                            operation,
                                                                                                                            values
                                                                                                                    ) -> {
                    try {
                        if (operation.getName().equals("commit") && armed.compareAndSet(true, false)) {
                            connection.commit();
                            throw new SQLException("injected committed ACK loss");
                        }
                        return operation.invoke(connection, values);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
    }
}
