package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import io.github.ohyusu.longo.durable.DurableAgentEventDestination;
import java.time.Clock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.admission.DurableAgentInbox;
import io.github.ohyusu.longo.durable.admission.PostgresDurableAgentInbox;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Real encrypted records and deterministic scan cuts; no worker owns Inbox retirement.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class InboxExpiryConformanceTest {
    private static final Instant CREATED = Instant.parse("2020-01-01T00:00:00Z");
    private static final String SECRET = "private-wait-capability-and-prompt";

    @BeforeAll
    static void schema() {
        DurablePostgresFixture.migrate(DurablePostgresFixture.fromEnvironment());
    }

    @Test
    void unreadableFirstEventDoesNotBlockTheNextExpiredPrompt() throws Exception {
        try (var fixture = new Fixture()) {
            UUID broken = fixture.append();
            UUID healthy = fixture.append();
            fixture.corrupt(broken);

            assertThat(catchThrowable(() -> fixture.inbox.expireDue(fixture.host.agents()))).isInstanceOf(
                    RuntimeException.class);
            assertThat(fixture.resolved(broken)).isFalse();
            assertThat(fixture.resolved(healthy)).isTrue();
        }
    }

    @Test
    void aFullBadPageCannotStarveTheNextPageAndRepairIsRetried() throws Exception {
        try (var fixture = new Fixture()) {
            List<UUID> broken = fixture.append(100);
            UUID healthy = fixture.append();
            for (UUID id : broken) {
                fixture.corrupt(id);
            }

            assertThat(catchThrowable(() -> fixture.inbox.expireDue(fixture.host.agents()))).isInstanceOf(
                    RuntimeException.class);
            assertThat(fixture.resolved(healthy)).isFalse();
            assertThat(catchThrowable(() -> fixture.inbox.expireDue(fixture.host.agents()))).isInstanceOf(
                    RuntimeException.class);
            assertThat(fixture.resolved(healthy)).isTrue();
            for (UUID id : broken) {
                assertThat(fixture.resolved(id)).isFalse();
                fixture.repair(id);
            }

            fixture.inbox.expireDue(fixture.host.agents());
            for (UUID id : broken) {
                assertThat(fixture.resolved(id)).isTrue();
            }
        }
    }

    @Test
    void fixedCycleRetriesRepairedEarlierEventWhileNewExpiredPromptsArrive() throws Exception {
        try (var fixture = new Fixture()) {
            UUID broken = fixture.append();
            fixture.append(100);
            fixture.corrupt(broken);
            assertThat(catchThrowable(() -> fixture.inbox.expireDue(fixture.host.agents()))).isInstanceOf(
                    RuntimeException.class);
            fixture.append(100);
            fixture.repair(broken);

            assertThat(catchThrowable(() -> fixture.inbox.expireDue(fixture.host.agents()))).isInstanceOf(
                    RuntimeException.class);
            assertThat(fixture.resolved(broken)).isFalse();
            fixture.append(100);
            catchThrowable(() -> fixture.inbox.expireDue(fixture.host.agents()));
            assertThat(fixture.resolved(broken)).isTrue();
        }
    }

    @Test
    void replacementInboxRebuildsItsDisposableScanAndReachesLaterEvents() throws Exception {
        try (var fixture = new Fixture()) {
            List<UUID> broken = fixture.append(100);
            UUID healthy = fixture.append();
            for (UUID id : broken) {
                fixture.corrupt(id);
            }
            catchThrowable(() -> fixture.inbox.expireDue(fixture.host.agents()));
            var replacement = fixture.inbox(fixture.database);
            catchThrowable(() -> replacement.expireDue(fixture.host.agents()));
            catchThrowable(() -> replacement.expireDue(fixture.host.agents()));
            assertThat(fixture.resolved(healthy)).isTrue();
            for (UUID id : broken) {
                assertThat(fixture.resolved(id)).isFalse();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StorageCut.class)
    void storageFailureStopsTheBatchAndRetriesTheCurrentEvent(StorageCut cut) throws Exception {
        try (var fixture = new Fixture()) {
            UUID first = fixture.append();
            UUID second = fixture.append();
            var fault = new StorageFault(cut);
            var inbox = fixture.inbox(fault.wrap(fixture.database));

            Throwable failure = catchThrowable(() -> inbox.expireDue(fixture.host.agents()));
            assertThat(failure)
                .isInstanceOf(DurableAgentInbox.ExpiryFailure.class)
                .hasMessageContaining(first.toString())
                .hasMessageNotContaining(SECRET)
                .hasNoCause();
            assertThat(fault.attempts).hasValue(1);
            assertThat(fixture.resolved(first)).isFalse();
            assertThat(fixture.resolved(second)).isFalse();

            catchThrowable(() -> inbox.expireDue(fixture.host.agents()));
            assertThat(fixture.resolved(first)).isTrue();
            assertThat(fixture.resolved(second)).isTrue();
            inbox.expireDue(fixture.host.agents());
        }
    }

    @Test
    void hostRemainsUnhealthyAcrossHealthyPagesUntilACompleteCleanCycle() throws Exception {
        try (var fixture = new Fixture()) {
            List<UUID> broken = fixture.append(100);
            UUID healthy = fixture.append();
            for (UUID id : broken) {
                fixture.corrupt(id);
            }
            var controlled = new ControlledInbox(fixture.inbox);
            try (var host = fixture.host(controlled)) {
                host.start();
                controlled.poll();
                DurableAgentFaultFixture.await(() -> !host.interactionDeliveryHealthy(), "Inbox failure health");
                String originalFailure = host.interactionDeliveryFailure().orElseThrow();
                assertThat(originalFailure).contains("READ", broken.get(99).toString()).doesNotContain(SECRET);

                controlled.poll();
                assertThat(fixture.resolved(healthy)).isTrue();
                assertThat(host.interactionDeliveryHealthy()).isFalse();
                assertThat(host.interactionDeliveryFailure()).contains(originalFailure);
                for (UUID id : broken) {
                    assertThat(fixture.resolved(id)).isFalse();
                    fixture.repair(id);
                }

                controlled.poll();
                DurableAgentFaultFixture.await(host::interactionDeliveryHealthy, "Complete clean Inbox cycle");
                assertThat(host.interactionDeliveryFailure()).isEmpty();
                for (UUID id : broken) {
                    assertThat(fixture.resolved(id)).isTrue();
                }
            }
        }
    }

    @Test
    void decoratedDeliveryKeepsExplicitInteractionMaintenanceAndFailureHealth() throws Exception {
        try (var fixture = new Fixture()) {
            UUID expired = fixture.append();
            fixture.corrupt(expired);
            var controlled = new ControlledInbox(fixture.inbox);
            DurableAgentEventDestination decorated =
                    event -> fixture.inbox.deliver(event);
            assertThat(decorated).isNotInstanceOf(DurableAgentInbox.class);
            try (var host = new DurableAgentHost(new PostgresDurableStore(fixture.database), new PostgresDurableEvidenceStore(fixture.database,
                    fixture.tenant, 5), ignored -> Optional.empty(), decorated, controlled, Clock.systemUTC(), ignored -> {}, DurableAgentPublication.NONE)) {
                host.start();
                controlled.poll();
                DurableAgentFaultFixture.await(() -> !host.interactionDeliveryHealthy(), "Decorated Inbox failure");
                assertThat(host.interactionDeliveryFailure().orElseThrow()).contains(expired.toString());
                assertThat(fixture.resolved(expired)).isFalse();
                fixture.repair(expired);
                controlled.poll();
                DurableAgentFaultFixture.await(host::interactionDeliveryHealthy, "Decorated Inbox repair");
                assertThat(fixture.resolved(expired)).isTrue();
                assertThat(host.interactionDeliveryFailure()).isEmpty();
            }
        }
    }

    @Test
    void hostNeverExposesAnArbitraryInboxExceptionMessageOrCause() throws Exception {
        try (var fixture = new Fixture()) {
            var controlled = new ControlledInbox(new DurableAgentInbox() {
                public void deliver(OutboundEvent event) {}

                public void expireDue(DurableAgentService agents) {
                    throw new IllegalStateException(SECRET, new IllegalArgumentException(SECRET));
                }
            });
            try (var host = fixture.host(controlled)) {
                host.start();
                controlled.poll();
                DurableAgentFaultFixture.await(() -> !host.interactionDeliveryHealthy(), "Custom Inbox failure");
                assertThat(host.interactionDeliveryFailure().orElseThrow())
                    .contains(IllegalStateException.class.getName())
                    .doesNotContain(SECRET);
            }
        }
    }

    private enum StorageCut {
        READ("SELECT payload_digest,encrypted_payload"),
        RETIRE("UPDATE cfa_durable_inbox SET resolved");
        private final String prefix;

        StorageCut(String prefix) {
            this.prefix = prefix;
        }
    }

    private static final class StorageFault {
        private final StorageCut cut;
        private final AtomicBoolean armed = new AtomicBoolean(true);
        private final AtomicInteger attempts = new AtomicInteger();

        private StorageFault(StorageCut cut) {
            this.cut = cut;
        }

        DataSource wrap(DataSource source) {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                Object result = invoke(source, method, args);
                return result instanceof Connection connection ? connection(connection) : result;
            });
        }

        private Connection connection(Connection delegate) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     args
                                                                                                                             ) -> {
                Object result = invoke(delegate, method, args);
                if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
                        && sql.startsWith(cut.prefix)) {
                    return statement((PreparedStatement) result);
                }
                return result;
            });
        }

        private PreparedStatement statement(PreparedStatement delegate) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                                          proxy,
                                                                                                                                                          method,
                                                                                                                                                          args
                                                                                                                                                  ) -> {
                if (method.getName().startsWith("execute")) {
                    attempts.incrementAndGet();
                    if (armed.compareAndSet(true, false)) {
                        throw new SQLException(SECRET, "08006");
                    }
                }
                return invoke(delegate, method, args);
            });
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static final class ControlledInbox implements DurableAgentInbox {
        private final DurableAgentInbox delegate;
        private final LinkedBlockingQueue<CountDownLatch> polls = new LinkedBlockingQueue<>();

        private ControlledInbox(DurableAgentInbox delegate) {
            this.delegate = delegate;
        }

        public void deliver(OutboundEvent event) throws Exception {
            delegate.deliver(event);
        }

        public void expireDue(DurableAgentService agents) {
            CountDownLatch completed;
            try {
                completed = polls.take();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Controlled Inbox stopped");
            }
            try {
                delegate.expireDue(agents);
            } finally {
                completed.countDown();
            }
        }

        void poll() throws Exception {
            var completed = new CountDownLatch(1);
            polls.add(completed);
            assertThat(completed.await(10, TimeUnit.SECONDS)).as("A scheduled Inbox poll completed").isTrue();
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final DataSource database = DurablePostgresFixture.fromEnvironment();
        private final String tenant = UUID.randomUUID().toString();
        private final SecretKeySpec key = new SecretKeySpec(new byte[32], "AES");
        private final Map<UUID, byte[]> originals = new LinkedHashMap<>();
        private final PostgresDurableAgentInbox inbox = inbox(database);
        private final DurableAgentHost host = host(inbox);
        private int next;

        PostgresDurableAgentInbox inbox(DataSource source) {
            return new PostgresDurableAgentInbox(source, tenant, key);
        }

        DurableAgentHost host(DurableAgentInbox destination) {
            return new DurableAgentHost(new PostgresDurableStore(database),
                    new PostgresDurableEvidenceStore(database, tenant, 5), ignored -> Optional.empty(), destination, DurableAgentPublication.NONE);
        }

        UUID append() throws Exception {
            UUID id = UUID.randomUUID();
            var event = new OutboundEvent(id, ProcessRunId.random(), "default", "durable-agent", null, "WAIT_COMMITTED",
                    UUID.randomUUID(),
                    Map.of("elementId", "userQuestion", "waitToken", SECRET, "attributes",
                            Map.of("deadline", CREATED.minusSeconds(1).toString(), "interactionId", "question",
                                    "requestRef", "a".repeat(64))));
            inbox.deliver(event);
            try (var connection = database.getConnection();
                    var update =
                    connection.prepareStatement(
                            "UPDATE cfa_durable_inbox SET created_at=? WHERE tenant=? AND event_id=?");
                    var query =
                    connection.prepareStatement(
                            "SELECT encrypted_payload FROM cfa_durable_inbox WHERE tenant=? AND event_id=?")) {
                update.setTimestamp(1, Timestamp.from(CREATED.plusNanos(++next * 1_000L)));
                update.setString(2, tenant);
                update.setObject(3, id);
                assertThat(update.executeUpdate()).isEqualTo(1);
                query.setString(1, tenant);
                query.setObject(2, id);
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    originals.put(id, rows.getBytes(1));
                }
            }
            return id;
        }

        List<UUID> append(int count) throws Exception {
            List<UUID> events = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                events.add(append());
            }
            return events;
        }

        void corrupt(UUID id) throws Exception {
            payload(id, new byte[] {1});
        }

        void repair(UUID id) throws Exception {
            payload(id, originals.get(id));
        }

        void payload(UUID id, byte[] bytes) throws Exception {
            try (var connection = database.getConnection();
                    var update = connection.prepareStatement(
                            "UPDATE cfa_durable_inbox SET encrypted_payload=? WHERE tenant=? AND event_id=?")) {
                update.setBytes(1, bytes);
                update.setString(2, tenant);
                update.setObject(3, id);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
        }

        boolean resolved(UUID id) throws Exception {
            try (var connection = database.getConnection();
                    var query =
                    connection.prepareStatement("SELECT resolved FROM cfa_durable_inbox WHERE tenant=? AND event_id=?")) {
                query.setString(1, tenant);
                query.setObject(2, id);
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    return rows.getBoolean(1);
                }
            }
        }

        @Override
        public void close() throws Exception {
            host.close();
            try (var connection = database.getConnection();
                    var delete = connection.prepareStatement("DELETE FROM cfa_durable_inbox WHERE tenant=?")) {
                delete.setString(1, tenant);
                delete.executeUpdate();
            }
        }
    }
}
