package io.github.ohyusu.longo.durable.conformance;

import java.util.HashSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.admission.DurableAgentBackgroundJob;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Real transaction cuts and notification semantics, sharing the official application fixture.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_APPLICATION_TEST_URL", matches = ".+")
class BackgroundDeliveryConformanceTest {
    @BeforeAll
    static void schema() {
        PostgresDurableApplicationConformanceTest.schema();
    }

    @Test
    void handoffCommitAckLossReturnsOriginalJobAndOneNativeAdmission() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        var fault = new Fault(FaultMode.HANDOFF_ACK);
        try (var application = application(fixture, fault)) {
            long before = count("public.cf_durable_run");
            DurableAgentCommand child = fixture.command("child", null);
            DurableAgentBackgroundJob accepted = application
                .background()
                .start(parent, "once", child, fixture.session);
            assertThat(fault.mode.get()).isEqualTo(FaultMode.NONE);
            assertThat(application.background().start(parent, "once", child, fixture.session)).isEqualTo(accepted);
            assertThat(count("public.cf_durable_run")).isEqualTo(before + 1);
            assertThat(application.background().job(accepted.jobRef())).isEqualTo(accepted);
            fixture.model.enqueue(answer("child_answer"));
            application.start();
            awaitNotifications(application, fixture.session, 1);
            assertThat(fixture.model.requests()).hasSize(2);
        }
    }

    @Test
    void handoffLinkFailureRollsBackAlreadyInsertedNativeRunAndAllowsExactRetry() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        var fault = new Fault(FaultMode.BEFORE_HANDOFF_LINK);
        try (var application = application(fixture, fault)) {
            long runsBefore = count("public.cf_durable_run");
            long admissionsBefore = count("cfa_durable_admission");
            long jobsBefore = count("cfa_durable_background");
            DurableAgentCommand child = fixture.command("rollback", null);
            failure(() -> application.background().start(parent, "rollback", child, fixture.session),
                    Failure.STORE_UNAVAILABLE);
            assertThat(fault.mode.get()).isEqualTo(FaultMode.NONE);
            assertThat(count("public.cf_durable_run")).isEqualTo(runsBefore);
            assertThat(count("cfa_durable_admission")).isEqualTo(admissionsBefore);
            assertThat(count("cfa_durable_background")).isEqualTo(jobsBefore);
            var job = application.background().start(parent, "rollback", child, fixture.session);
            assertThat(count("public.cf_durable_run")).isEqualTo(runsBefore + 1);
            fixture.model.enqueue(answer("recovered_answer"));
            application.start();
            awaitNotifications(application, fixture.session, 1);
            assertThat(application.background().notifications(fixture.session, 0, 10).get(0).job()).isEqualTo(job);
        }
    }

    @Test
    void concurrentLogicalCallHasOneJobAndDifferentAcceptedIntentConflicts() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        try (var application = fixture.application()) {
            DurableAgentCommand child = fixture.command("concurrent", null);
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var first = pool.submit(() -> {
                    start.await();
                    return application.background().start(parent, "same-call", child, fixture.session);
                });
                var second = pool.submit(() -> {
                    start.await();
                    return application.background().start(parent, "same-call", child, fixture.session);
                });
                start.countDown();
                DurableAgentBackgroundJob accepted = first.get(30, TimeUnit.SECONDS);
                assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(accepted);
                failure(() -> application
                            .background()
                            .start(parent, "same-call", fixture.command("changed", null), fixture.session),
                        Failure.INTENT_CONFLICT);
                failure(() -> application.background().start(parent, "same-call", child, fixture.session + "_other"),
                        Failure.INTENT_CONFLICT);
                fixture.model.enqueue(answer("concurrent_answer"));
                application.start();
                awaitNotifications(application, fixture.session, 1);
                assertThat(fixture.model.requests()).hasSize(2);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void processCompletedAgentFailureIsPreservedInNotificationAndNeverAppearsAsSuccessfulAnswer() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        fixture.model.enqueue(
                new ModelResponse(AgentMessage.assistant(MessageId.of("rejected_answer"), "", List.of()),
                        Optional.empty(), ModelResponseStatus.REJECTED, "refusal", ModelUsage.unreported(), Map.of()));
        try (var application = fixture.application()) {
            var job =
                    application
                .background()
                .start(parent, "rejected", fixture.command("rejected", null), fixture.session);
            application.start();
            awaitNotifications(application, fixture.session, 1);
            var notice = application.background().notifications(fixture.session, 0, 10).get(0);
            assertThat(notice.job()).isEqualTo(job);
            assertThat(notice.terminalKind()).isEqualTo("COMPLETED");
            assertThat(notice.agentTermination()).isEqualTo("MODEL_FAILURE");
            assertThat(application.history().capture(fixture.session, 100).messages())
                .noneMatch(message -> message.id().value().equals("rejected_answer"));
            assertThat(fixture.model.requests()).hasSize(2);
        }
    }

    @Test
    void unreadableEarlierResultCannotStarveLaterNotificationAndRemainsRecoverable() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        var fault = new Fault(FaultMode.NONE);
        try (var application = application(fixture, fault)) {
            var blocked =
                    application
                .background()
                .start(parent, "blocked", fixture.command("blocked", null), fixture.session);
            var ready = application
                .background()
                .start(parent, "ready", fixture.command("ready", null), fixture.session);
            sealFailures(fixture, List.of(blocked.jobRef(), ready.jobRef()));
            fault.target = blocked.jobRef().value();
            fault.mode.set(FaultMode.READ_NATIVE_RUN);
            assertThatThrownBy(() -> application.background().deliver(1)).isInstanceOf(RuntimeException.class);
            assertThat(application.background().deliver(1)).isEqualTo(1);
            var first = application.background().notifications(fixture.session, 0, 10);
            assertThat(first).hasSize(1);
            assertThat(first.get(0).job()).isEqualTo(ready);
            assertThat(first.get(0).terminalKind()).isEqualTo("PROCESS_FAILED");
            assertThat(first.get(0).agentTermination()).isNull();
            fault.mode.set(FaultMode.NONE);
            assertThat(application.background().deliver(1)).isEqualTo(1);
            var restored = application.background().notifications(fixture.session, first.get(0).sequence(), 10);
            assertThat(restored).hasSize(1);
            assertThat(restored.get(0).job()).isEqualTo(blocked);
            assertThat(fixture.model.requests()).hasSize(1);
        }
    }

    @Test
    void recoveredEarlierResultIsRetriedWhileNewTerminalJobsKeepArriving() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        var fault = new Fault(FaultMode.NONE);
        try (var application = application(fixture, fault)) {
            var blocked =
                    application
                .background()
                .start(parent, "blocked", fixture.command("blocked", null), fixture.session);
            var ready = application
                .background()
                .start(parent, "ready", fixture.command("ready", null), fixture.session);
            sealFailures(fixture, List.of(blocked.jobRef(), ready.jobRef()));
            fault.target = blocked.jobRef().value();
            fault.mode.set(FaultMode.READ_NATIVE_RUN);
            assertThatThrownBy(() -> application.background().deliver(1)).isInstanceOf(RuntimeException.class);
            for (int index = 0; index < 6; index++) {
                var newcomer = application
                    .background()
                    .start(parent, "new_" + index, fixture.command("new_" + index, null), fixture.session);
                sealFailures(fixture, List.of(newcomer.jobRef()));
                if (index == 1) {
                    fault.mode.set(FaultMode.NONE);
                }
                assertThat(application.background().deliver(1)).isEqualTo(1);
                if (index >= 1) {
                    assertThat(application.background().notifications(fixture.session, 0, 256))
                        .anyMatch(notification -> notification.job().equals(blocked));
                }
            }
            int delivered = application.background().deliver(256);
            // Eight original jobs allow at most eight positive batches, followed by an empty scan.
            for (int positiveBatches = 0; delivered > 0 && positiveBatches < 8; positiveBatches++) {
                delivered = application.background().deliver(256);
            }
            assertThat(delivered).as("The eight original background jobs drain within eight positive batches").isZero();
            assertThat(application.background().notifications(fixture.session, 0, 256)).hasSize(8);
            assertThat(fixture.model.requests()).hasSize(1);
        }
    }

    @Test
    void emptyScanWithUnfinishedOlderJobDoesNotHideNewTerminalJob() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        try (var application = fixture.application()) {
            var unfinished =
                    application
                .background()
                .start(parent, "unfinished", fixture.command("unfinished", null), fixture.session);
            var held =
                    fixture.store
                .claimRun(new DurableStore.RunClaimRequest("unfinished", Duration.ofMinutes(1)))
                .orElseThrow();
            assertThat(held.lease().runId()).isEqualTo(new ProcessRunId(unfinished.jobRef().value()));
            assertThat(application.background().deliver(1)).isZero();
            var ready =
                    application
                .background()
                .start(parent, "new_ready", fixture.command("new_ready", null), fixture.session);
            sealFailures(fixture, List.of(ready.jobRef()));
            assertThat(application.background().deliver(1)).isEqualTo(1);
            assertThat(application.background().notifications(fixture.session, 0, 10))
                .singleElement()
                .satisfies(notification -> assertThat(notification.job()).isEqualTo(ready));
            assertThat(fixture.store.releaseRunAfterCapabilityLoss(held.lease(), Duration.ZERO)).isTrue();
            sealFailures(fixture, List.of(unfinished.jobRef()));
            assertThat(application.background().deliver(1)).isEqualTo(1);
            assertThat(application.background().notifications(fixture.session, 0, 10)).hasSize(2);
        }
    }

    @Test
    void backgroundCountAndDelegationDepthAreBoundedWithoutBreakingOriginalReceiptReplay() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        try (var application = fixture.application()) {
            List<DurableAgentBackgroundJob> children = new ArrayList<>();
            DurableAgentCommand original = fixture.command("child_0", null);
            for (int index = 0; index < 16; index++) {
                children.add(application
                    .background()
                    .start(parent, "child_" + index, index == 0 ? original : fixture.command("child_" + index, null),
                            fixture.session));
            }
            assertThat(application.background().start(parent, "child_0", original, fixture.session)).isEqualTo(children.get(
                    0));
            assertThatThrownBy(() -> application
                .background()
                .start(parent, "overflow", fixture.command("overflow", null), fixture.session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("16");
            assertThatThrownBy(() -> application
                .background()
                .start(children.get(0).jobRef(), "recursive", fixture.command("recursive", null), fixture.session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("recursive");
            sealFailures(fixture, children.stream().map(DurableAgentBackgroundJob::jobRef).toList());
            assertThat(application.background().deliver(256)).isEqualTo(16);
            assertThat(application.background().notifications(fixture.session, 0, 256)).hasSize(16);
            assertThat(fixture.model.requests()).hasSize(1);
        }
    }

    @Test
    void acknowledgementBeforeDeliveryFailsAndNeverDropsFutureNotification() throws Exception {
        var fixture = fixture();
        RunId parent = completedParent(fixture);
        try (var application = fixture.application()) {
            var job = application
                .background()
                .start(parent, "not-delivered", fixture.command("not-delivered", null), fixture.session);
            assertThatThrownBy(() -> application.background().acknowledge(job.jobRef()))
                .isInstanceOf(DurableAgentProtocolException.class);
            sealFailures(fixture, List.of(job.jobRef()));
            application.background().deliver(256);
            assertThat(application.background().notifications(fixture.session, 0, 10).get(0).acknowledgedAt()).isNull();
            application.background().acknowledge(job.jobRef());
            var acknowledged = application.background().notifications(fixture.session, 0, 10).get(0);
            application.background().acknowledge(job.jobRef());
            assertThat(application.background().notifications(fixture.session, 0, 10).get(0)).isEqualTo(acknowledged);
        }
    }

    private static PostgresDurableApplicationConformanceTest.Fixture fixture() {
        return new PostgresDurableApplicationConformanceTest.Fixture(ProcessRuntimeMode.INTERPRETED, false);
    }

    private static RunId completedParent(PostgresDurableApplicationConformanceTest.Fixture fixture) throws Exception {
        fixture.model.enqueue(answer("parent_answer"));
        try (var application = fixture.application()) {
            var receipt = application.submit(fixture.command("parent", "session"));
            application.start();
            DurableAgentFaultFixture.await(() -> application
                        .protocol()
                        .inspect(receipt.runId())
                        .orElseThrow()
                        .settled(), "parent settlement");
            return RunId.of(receipt.runId().value());
        }
    }

    private static ModelResponse answer(String id) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), id, List.of()));
    }

    private static void awaitNotifications(PostgresDurableAgentApplication application, String session, int count)
            throws Exception {
        DurableAgentFaultFixture.await(() -> application.background().notifications(session, 0, 256).size() == count,
                "background notifications");
    }

    private static void sealFailures(PostgresDurableApplicationConformanceTest.Fixture fixture, List<RunId> runs)
            throws Exception {
        for (RunId run : runs) {
            var claim = fixture.store
                .claimRun(new DurableStore.RunClaimRequest("background-test", Duration.ofMinutes(1)))
                .orElseThrow();
            assertThat(claim.lease().runId()).isEqualTo(new ProcessRunId(run.value()));
            assertThat(fixture.store.commitTurn(claim.lease(),
                    new DurableStore.TurnCommit(List.of(), List.of(),
                            new DurableStore.FailedTurn("injected-native-failure", "native failure fixture"), List.of())))
                .isTrue();
        }
        // FailedTurn requests native termination; its validation Turn seals the accepted prefix.
        // These fixtures use valid prepared continuations and issue no Effects or Waits.
        var remaining = new HashSet<>(runs
            .stream()
            .map(run -> new ProcessRunId(run.value()))
            .toList());
        while (!remaining.isEmpty()) {
            var lease = new AtomicReference<DurableStore.RunLease>();
            DurableAgentFaultFixture.await(() -> {
                if (lease.get() != null) {
                    return true;
                }
                var claim =
                        fixture.store.claimRun(
                                new DurableStore.RunClaimRequest("background-seal", Duration.ofMinutes(1)));
                claim.ifPresent(value -> lease.set(value.lease()));
                return claim.isPresent();
            }, "native failure seal eligibility");
            assertThat(remaining.remove(lease.get().runId())).isTrue();
            assertThat(fixture.store.commitRunTermination(lease.get())).isTrue();
        }
    }

    private static long count(String table) throws SQLException {
        try (var connection = PostgresDurableApplicationConformanceTest.database.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT count(*) FROM " + table)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static void failure(Runnable action, Failure expected) {
        assertThatThrownBy(action::run)
            .isInstanceOfSatisfying(DurableAgentProtocolException.class, failure -> assertThat(failure.failure())
                .isEqualTo(expected));
    }

    private static PostgresDurableAgentApplication application(PostgresDurableApplicationConformanceTest.Fixture fixture,
            Fault fault) {
        return new PostgresDurableAgentApplication(fault.database(), fixture.scope, new byte[32], binding -> binding
            .value()
            .equals(fixture.digest)
                ? Optional.of(fixture.deployment)
                : Optional.empty(), "e".repeat(64), new PostgresDurableAgentApplication.Settings(100, 16, 16,
                        Duration.ofMillis(20)), configuration -> configuration
            .runtimeMode(ProcessRuntimeMode.INTERPRETED)
            .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(1), "background-test"))
            .worker(
                    new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3), Duration.ofMillis(20),
                            Duration.ofMillis(100), 10000, 32, 1, 1, 1)));
    }

    private enum FaultMode {
        NONE,
        HANDOFF_ACK,
        BEFORE_HANDOFF_LINK,
        READ_NATIVE_RUN
    }

    private static final class Fault {
        final AtomicReference<FaultMode> mode;
        volatile String target;

        Fault(FaultMode mode) {
            this.mode = new AtomicReference<>(mode);
        }

        DataSource database() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                try {
                    Object result = method.invoke(PostgresDurableApplicationConformanceTest.database, args);
                    if (!(result instanceof Connection connection)) {
                        return result;
                    }
                    var handoff = new AtomicBoolean();
                    return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                ignored,
                                                                                                                                operation,
                                                                                                                                values
                                                                                                                        ) -> {
                        try {
                            if (operation.getName().equals("commit") && handoff.get()
                                    && mode.compareAndSet(FaultMode.HANDOFF_ACK, FaultMode.NONE)) {
                                connection.commit();
                                throw new SQLException("injected background committed ACK loss");
                            }
                            Object response = operation.invoke(connection, values);
                            if (operation.getName().equals("prepareStatement") && response instanceof PreparedStatement statement) {
                                String sql = values[0].toString();
                                boolean link = sql.startsWith("INSERT INTO cfa_durable_background");
                                boolean nativeRead =
                                        sql.contains("cf_durable_run") && sql.stripLeading().startsWith("SELECT");
                                var selected = new AtomicBoolean();
                                return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                                          p,
                                                                                                                                                          command,
                                                                                                                                                          parameters
                                                                                                                                                  ) -> {
                                    try {
                                        if (nativeRead && command.getName().startsWith("set") && parameters != null
                                                && parameters.length >= 2 && parameters[1] != null
                                                && parameters[1].toString().equals(target)) {
                                            selected.set(true);
                                        }
                                        if (command.getName().equals("executeQuery") && nativeRead && selected.get()
                                                && mode.get() == FaultMode.READ_NATIVE_RUN) {
                                            throw new SQLException("injected unreadable native result");
                                        }
                                        if (command.getName().equals("executeUpdate") && link) {
                                            if (mode.compareAndSet(FaultMode.BEFORE_HANDOFF_LINK, FaultMode.NONE)) {
                                                throw new SQLException("injected handoff link rollback");
                                            }
                                            handoff.set(true);
                                        }
                                        return command.invoke(statement, parameters);
                                    } catch (InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
                            }
                            return response;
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
}
