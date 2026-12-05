package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.SessionTarget;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Real PostgreSQL barriers distinguish original intent from a later append candidate.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_APPLICATION_TEST_URL", matches = ".+")
class PostgresAdmissionRetryConformanceTest {
    private static DataSource database;

    @BeforeAll
    static void schema() {
        PostgresDurableApplicationConformanceTest.schema();
        database = PostgresDurableApplicationConformanceTest.database;
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void concurrentOriginalCommandReturnsWinnerBeforeOrAfterSettlement(boolean settled, boolean fixedHistory)
            throws Exception {
        var fixture = fixture();
        var original = fixture.command("original", "session");
        var command = new DurableAgentCommand(original.requestId(), original.definitionDigest(), original.request(),
                original.sessionId(), fixedHistory ? 0L : null, original.deadline());
        var barrier = new EmptyLookupBarrier(false);
        try (var application = application(fixture, barrier.source());
                var call = new AsyncCall()) {
            long before = nativeRunCount();
            var retry = call.submit(() -> {
                barrier.retryThread.set(Thread.currentThread());
                return application.submit(command);
            });
            DurableAgentReceipt accepted = null;
            try {
                await(barrier.observed, "empty initial receipt lookup");
                DurableAgentReceipt winner = application.submit(command);
                accepted = winner;
                if (settled) {
                    settle(application, winner);
                }
                barrier.release.countDown();
                assertThat(retry.get(30, TimeUnit.SECONDS)).isEqualTo(winner);
                assertOneAdmission(command, winner, before);
                if (!settled) {
                    settle(application, winner);
                }
                long laterHead = application.protocol().sessionHead(fixture.session);
                assertThatThrownBy(() -> application
                    .protocol()
                    .submit(command.requestId(), command.encode(), Optional.of(
                            new SessionTarget(fixture.session, laterHead)), () -> {
                        throw new AssertionError("Explicit target replay must not prepare");
                    }))
                    .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> assertThat(failure.failure())
                        .isEqualTo(Failure.INTENT_CONFLICT));
            } finally {
                barrier.release.countDown();
                if (accepted != null) {
                    settle(application, accepted);
                }
            }
        }
    }

    @Test
    void concurrentDifferentIntentRemainsConflictAndNewRequestRemainsBusy() throws Exception {
        var fixture = fixture();
        var losing = fixture.command("same-key", "session");
        var winning = new DurableAgentCommand(losing.requestId(), losing.definitionDigest(),
                new AgentRequest(List.of(AgentMessage.user(MessageId.of("different-input"), "different input")),
                        Map.of(), losing.request().limits()), losing.sessionId(), null, losing.deadline());
        var barrier = new EmptyLookupBarrier(false);
        try (var application = application(fixture, barrier.source());
                var call = new AsyncCall()) {
            var retry = call.submit(() -> {
                barrier.retryThread.set(Thread.currentThread());
                return application.submit(losing);
            });
            DurableAgentReceipt accepted = null;
            try {
                await(barrier.observed, "empty lookup before a different intent wins");
                DurableAgentReceipt winner = application.submit(winning);
                accepted = winner;
                barrier.release.countDown();
                assertThatThrownBy(() -> retry.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DurableAgentProtocolException.class)
                    .satisfies(failure -> assertThat(((DurableAgentProtocolException) failure.getCause()).failure())
                        .isEqualTo(Failure.INTENT_CONFLICT));
                assertThatThrownBy(() -> application.submit(fixture.command("new-key", "session")))
                    .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> assertThat(failure.failure())
                        .isEqualTo(Failure.SESSION_BUSY));
                settle(application, winner);
            } finally {
                barrier.release.countDown();
                if (accepted != null) {
                    settle(application, accepted);
                }
            }
        }
    }

    @Test
    void failedWinnerReadbackReportsUnavailableInsteadOfDefinitiveBusy() throws Exception {
        var fixture = fixture();
        var command = fixture.command("unknown-winner", "session");
        var barrier = new EmptyLookupBarrier(true);
        try (var application = application(fixture, barrier.source());
                var call = new AsyncCall()) {
            var retry = call.submit(() -> {
                barrier.retryThread.set(Thread.currentThread());
                return application.submit(command);
            });
            DurableAgentReceipt accepted = null;
            try {
                await(barrier.observed, "empty lookup before unavailable winner readback");
                DurableAgentReceipt winner = application.submit(command);
                accepted = winner;
                barrier.release.countDown();
                assertThatThrownBy(() -> retry.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(DurableAgentProtocolException.class)
                    .satisfies(failure -> {
                        var primary = (DurableAgentProtocolException) failure.getCause();
                        assertThat(primary.failure()).isEqualTo(Failure.STORE_UNAVAILABLE);
                        assertThat(primary.getCause()).isInstanceOf(SQLException.class).hasMessageContaining(
                                "winner readback");
                        assertThat(primary.getSuppressed())
                            .singleElement()
                            .isInstanceOfSatisfying(DurableAgentProtocolException.class, original -> assertThat(original.failure())
                                .isEqualTo(Failure.SESSION_BUSY));
                    });
                settle(application, winner);
            } finally {
                barrier.release.countDown();
                if (accepted != null) {
                    settle(application, accepted);
                }
            }
        }
    }

    @Test
    void lostAdmissionAcknowledgementPreservesUnknownWhenBothReadbacksAreUnavailable() throws Exception {
        var fixture = fixture();
        var command = fixture.command("unknown-application", "session");
        var definitionLookups = new AtomicInteger();
        var definitionLookupsAtCommit = new AtomicInteger();
        var fault = new LostAdmissionAcknowledgement(() -> definitionLookupsAtCommit.set(definitionLookups.get()));
        try (var application = fixture.application(fault.source(), digest -> {
            definitionLookups.incrementAndGet();
            return Optional.of(fixture.deployment);
        }, 16)) {
            long before = nativeRunCount();
            try {
                assertThatThrownBy(() -> application.submit(command))
                    .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> {
                        assertThat(failure.failure()).isEqualTo(Failure.OUTCOME_UNKNOWN);
                        assertThat(failure.getCause()).isInstanceOf(SQLException.class)
                            .hasMessageContaining("committed admission ACK loss");
                        assertThat(failure.getSuppressed()).hasSize(2).allSatisfy(diagnostic ->
                            assertThat(diagnostic).isInstanceOfSatisfying(
                                DurableAgentProtocolException.class, unavailable ->
                                    assertThat(unavailable.failure()).isEqualTo(Failure.STORE_UNAVAILABLE)));
                    });
                assertThat(fault.lostAcknowledgements).hasValue(1);
                assertThat(fault.readbacks).hasValue(2);
                assertThat(definitionLookupsAtCommit.get()).isPositive();
                assertThat(definitionLookups).hasValue(definitionLookupsAtCommit.get());
                fault.failReadbacks.set(false);
                var original = application.protocol().lookup(command.requestId(), command.encode()).orElseThrow();
                assertOneAdmission(command, original, before);
                assertThat(application.submit(command)).isEqualTo(original);
                assertThat(definitionLookups).hasValue(definitionLookupsAtCommit.get());
            } finally {
                fault.failReadbacks.set(false);
                var original = application.protocol().lookup(command.requestId(), command.encode());
                if (original.isPresent()) {
                    settle(application, original.orElseThrow());
                }
            }
        }
    }

    @Test
    void preparationFailureResolvesAlreadyCommittedOriginalWinner() throws Exception {
        var fixture = fixture();
        var command = fixture.command("prepare-race", "session");
        var preparing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var retryThread = new AtomicReference<Thread>();
        try (var application = fixture.application(digest -> {
            if (Thread.currentThread() == retryThread.get()) {
                preparing.countDown();
                awaitUnchecked(release, "preparation failure release");
                return Optional.empty();
            }
            return Optional.of(fixture.deployment);
        });
                var call = new AsyncCall()) {
            var retry = call.submit(() -> {
                retryThread.set(Thread.currentThread());
                return application.submit(command);
            });
            DurableAgentReceipt accepted = null;
            try {
                await(preparing, "outside-transaction preparation");
                DurableAgentReceipt winner = application.submit(command);
                accepted = winner;
                release.countDown();
                assertThat(retry.get(30, TimeUnit.SECONDS)).isEqualTo(winner);
                settle(application, winner);
            } finally {
                release.countDown();
                if (accepted != null) {
                    settle(application, accepted);
                }
            }
        }
    }

    @Test
    void missingWinnerPreservesPreparationFailureAndAuthorizationIsNeverReplayed() throws Exception {
        var fixture = fixture();
        var missing = new IllegalStateException("original preparation unavailable");
        try (var application = fixture.application(digest -> {
            throw missing;
        })) {
            assertThatThrownBy(() -> application.submit(fixture.command("missing", "session"))).isSameAs(missing);
        }
        try (var application = fixture.application()) {
            var command = fixture.command("authorized-original", "session");
            DurableAgentReceipt winner = application.submit(command);
            assertThatThrownBy(() -> application.scoped(action -> false).submit(command)).isInstanceOf(
                    SecurityException.class);
            settle(application, winner);
        }
    }

    @Test
    void preparationSecurityFailureCannotBeHiddenByCommittedWinner() throws Exception {
        var fixture = fixture();
        var command = fixture.command("denied-race", "session");
        var preparing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var retryThread = new AtomicReference<Thread>();
        var denied = new SecurityException("current definition access denied");
        try (var application = fixture.application(digest -> {
            if (Thread.currentThread() == retryThread.get()) {
                preparing.countDown();
                awaitUnchecked(release, "denied preparation release");
                throw denied;
            }
            return Optional.of(fixture.deployment);
        });
                var call = new AsyncCall()) {
            var retry = call.submit(() -> {
                retryThread.set(Thread.currentThread());
                return application.submit(command);
            });
            DurableAgentReceipt accepted = null;
            try {
                await(preparing, "denied preparation");
                DurableAgentReceipt winner = application.submit(command);
                accepted = winner;
                release.countDown();
                assertThatThrownBy(() -> retry.get(30, TimeUnit.SECONDS)).hasCause(denied);
                settle(application, winner);
            } finally {
                release.countDown();
                if (accepted != null) {
                    settle(application, accepted);
                }
            }
        }
    }

    private static PostgresDurableApplicationConformanceTest.Fixture fixture() {
        var fixture = new PostgresDurableApplicationConformanceTest.Fixture(ProcessRuntimeMode.INTERPRETED, false);
        fixture.model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("retry-answer"), "answer",
                List.of())));
        return fixture;
    }

    private static PostgresDurableAgentApplication application(PostgresDurableApplicationConformanceTest.Fixture fixture,
            DataSource source) {
        return fixture.application(source, digest -> Optional.of(fixture.deployment), 16);
    }

    private static void settle(PostgresDurableAgentApplication application, DurableAgentReceipt receipt)
            throws Exception {
        application.start();
        DurableAgentFaultFixture.await(() -> application.protocol().inspect(receipt.runId()).orElseThrow().settled(),
                "retry winner settlement");
    }

    private static long nativeRunCount() throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows = query.executeQuery("SELECT count(*) FROM public.cf_durable_run")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static void assertOneAdmission(DurableAgentCommand command, DurableAgentReceipt receipt, long before)
            throws SQLException {
        assertThat(nativeRunCount()).isEqualTo(before + 1);
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT (SELECT count(*) FROM cfa_durable_admission WHERE request_id=?),"
                        + "(SELECT count(*) FROM cfa_durable_session_fact WHERE run_id=? AND origin_kind='INPUT')")) {
            query.setString(1, command.requestId());
            query.setObject(2, UUID.fromString(receipt.runId().value()));
            try (var rows = query.executeQuery()) {
                rows.next();
                assertThat(rows.getLong(1)).isEqualTo(1);
                assertThat(rows.getLong(2)).isEqualTo(1);
            }
        }
    }

    private static void await(CountDownLatch latch, String description) throws InterruptedException {
        assertThat(latch.await(30, TimeUnit.SECONDS)).as(description).isTrue();
    }

    private static void awaitUnchecked(CountDownLatch latch, String description) {
        try {
            await(latch, description);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(description, interrupted);
        }
    }

    private static Object invoke(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static final class LostAdmissionAcknowledgement {
        final AtomicInteger lostAcknowledgements = new AtomicInteger();
        final AtomicInteger readbacks = new AtomicInteger();
        final AtomicBoolean failReadbacks = new AtomicBoolean(true);
        private final Runnable onCommitted;

        LostAdmissionAcknowledgement(Runnable onCommitted) {
            this.onCommitted = onCommitted;
        }

        DataSource source() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getConnection") && lostAcknowledgements.get() != 0) {
                            readbacks.incrementAndGet();
                            if (failReadbacks.get()) {
                                throw new SQLException("injected original admission readback unavailable");
                            }
                        }
                        Object value = invoke(database, method, args);
                        return value instanceof Connection connection ? connection(connection) : value;
                    });
        }

        private Connection connection(Connection delegate) {
            var admissionWritten = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        Object value = invoke(delegate, method, args);
                        if (method.getName().equals("commit") && admissionWritten.get()
                                && lostAcknowledgements.compareAndSet(0, 1)) {
                            onCommitted.run();
                            throw new SQLException("injected committed admission ACK loss");
                        }
                        if (method.getName().equals("prepareStatement")
                                && args[0].toString().startsWith("INSERT INTO cfa_durable_admission")) {
                            return admissionInsert((PreparedStatement) value, admissionWritten);
                        }
                        return value;
                    });
        }

        private PreparedStatement admissionInsert(PreparedStatement delegate, AtomicBoolean admissionWritten) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        Object value = invoke(delegate, method, args);
                        if (method.getName().equals("executeUpdate")) {
                            admissionWritten.set(true);
                        }
                        return value;
                    });
        }
    }

    private static final class EmptyLookupBarrier {
        final AtomicReference<Thread> retryThread = new AtomicReference<>();
        final CountDownLatch observed = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger lookups = new AtomicInteger();
        final boolean failReadback;

        EmptyLookupBarrier(boolean failReadback) {
            this.failReadback = failReadback;
        }

        DataSource source() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                Object value = invoke(database, method, args);
                return value instanceof Connection connection ? connection(connection) : value;
            });
        }

        private Connection connection(Connection delegate) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                Object value = invoke(delegate, method, args);
                if (method.getName().equals("prepareStatement")
                        && args[0].equals("SELECT * FROM cfa_durable_admission WHERE scope_id=? AND request_id=?")) {
                    return query((PreparedStatement) value);
                }
                return value;
            });
        }

        private PreparedStatement query(PreparedStatement delegate) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                                          proxy,
                                                                                                                                                          method,
                                                                                                                                                          args
                                                                                                                                                  ) -> {
                if (!method.getName().equals("executeQuery") || Thread.currentThread() != retryThread.get()) {
                    return invoke(delegate, method, args);
                }
                int attempt = lookups.incrementAndGet();
                if (failReadback && attempt > 1) {
                    throw new SQLException("injected winner readback unavailable");
                }
                ResultSet rows = (ResultSet) invoke(delegate, method, args);
                if (attempt != 1) {
                    return rows;
                }
                return Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] {ResultSet.class}, (
                                                                                                                          ignored,
                                                                                                                          operation,
                                                                                                                          values
                                                                                                                  ) -> {
                    Object value = invoke(rows, operation, values);
                    if (operation.getName().equals("next") && Boolean.FALSE.equals(value)) {
                        observed.countDown();
                        awaitUnchecked(release, "initial lookup release");
                    }
                    return value;
                });
            });
        }
    }

    private static final class AsyncCall implements AutoCloseable {
        private final ExecutorService executor = Executors.newSingleThreadExecutor();

        <T> Future<T> submit(Callable<T> operation) {
            return executor.submit(operation);
        }

        @Override
        public void close() throws InterruptedException {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).as("retry caller stopped").isTrue();
        }
    }
}
