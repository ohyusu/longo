package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.admission.DurableAgentInbox;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionEndpoint;
import com.alibaba.compileflow.durable.api.DurableProcessEngine.WorkerState;
import com.alibaba.compileflow.durable.postgres.*;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.ClaimSelector;
import com.alibaba.compileflow.durable.spi.store.ExecutionRequirementRef;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Uses an explicitly supplied, owned PostgreSQL database. Each native Run has its own original
 * execution requirement, so a later fixture cannot acquire or rewrite an earlier fixture's facts.
 * No model or Tool is dispatched: the actual bundled Longo materialize Effect is the fault boundary.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_CLOSE_DRAIN_JDBC_URL", matches = ".+")
@Timeout(120)
class ManagedCloseDrainPostgresTest {
    private static DataSource database;
    private static DataSource applicationDatabase;
    private static final String ARTIFACT = "d".repeat(64);
    private static final String TENANT = "close-drain-evidence";
    private static final DomainKey DOMAIN = DomainKey.of("close-drain", "test");

    @BeforeAll static void installOwnedDatabase() throws Exception {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(Objects.requireNonNull(System.getenv("LONGO_CLOSE_DRAIN_JDBC_URL")));
        source.setUser(Objects.requireNonNull(System.getenv("LONGO_CLOSE_DRAIN_USER")));
        source.setPassword(Objects.requireNonNull(System.getenv("LONGO_CLOSE_DRAIN_PASSWORD")));
        database = source;
        PGSimpleDataSource applicationSource = new PGSimpleDataSource();
        applicationSource.setURL(Objects.requireNonNull(System.getenv("LONGO_CLOSE_DRAIN_APPLICATION_JDBC_URL")));
        applicationSource.setUser(Objects.requireNonNull(System.getenv("LONGO_CLOSE_DRAIN_USER")));
        applicationSource.setPassword(Objects.requireNonNull(System.getenv("LONGO_CLOSE_DRAIN_PASSWORD")));
        applicationDatabase = applicationSource;
        // Official application assembly cannot share the raw native-Run test database.
        for (DataSource installed : List.of(database, applicationDatabase)) {
            Flyway.configure().dataSource(installed)
                    .locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
            Flyway.configure().dataSource(installed).table("cfa_evidence_schema_history")
                    .baselineOnMigrate(true).baselineVersion("0")
                    .locations("classpath:db/longo/durable").load().migrate();
        }
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS cfa_close_drain_fixture ("
                    + "run_id uuid NOT NULL, effect_id uuid NOT NULL, original_frame char(64) NOT NULL,"
                    + "PRIMARY KEY(run_id,effect_id))");
        }
    }

    @Test void closeDrainsActualMaterializationBeforeClosingItsAdmissionGate() throws Exception {
        try (Materialization fixture = new Materialization(Duration.ofSeconds(5))) {
            fixture.start();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread closing = new Thread(() -> {
                try { fixture.host.close(); } catch (Throwable stopped) { failure.set(stopped); }
            }, "close-drain-owner");
            closing.start();
            await(() -> fixture.host.engine().workerState() == WorkerState.STOPPING,
                    "original worker acquisition did not enter stopping state");
            assertTrue(closing.isAlive(), "close must await the already admitted materialization");
            fixture.gate.release.countDown();
            closing.join(10_000);
            assertFalse(closing.isAlive());
            assertNull(failure.get());
            fixture.assertCommittedOriginal();
            assertThrows(IllegalStateException.class, fixture.host::start);
            assertInstanceOf(PostgresAdmissionResult.RolledBack.class,
                    fixture.admission.inTransaction(connection -> "new work after close"));
        }
    }

    @Test void timedOutCloseRetainsTheSameGenerationUntilItActuallyExits() throws Exception {
        try (Materialization fixture = new Materialization(Duration.ofMillis(100))) {
            fixture.start();
            assertUnconfirmedClose(fixture, false);
            fixture.assertOriginalAdmissionStillOpen();
            // A stopping generation is not a drain receipt. The original generation is still blocked.
            assertUnconfirmedClose(fixture, false);
            fixture.assertOriginalAdmissionStillOpen();
            assertThrows(IllegalStateException.class, fixture.host::start);
            assertEquals(1, fixture.gate.enteredCount.get());
            fixture.gate.release.countDown();
            await(() -> fixture.gate.finished.getCount() == 0, "original callback did not finish");
            fixture.host.engine().stopWorkersAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
            fixture.host.close();
            fixture.host.close();
            fixture.assertCommittedOriginal();
            assertThrows(IllegalStateException.class, fixture.host::start);
        }
    }

    @Test void interruptedCloseRetainsTheSameGenerationAndPreservesInterruption() throws Exception {
        try (Materialization fixture = new Materialization(Duration.ofMillis(100))) {
            fixture.start();
            assertUnconfirmedClose(fixture, true);
            fixture.assertOriginalAdmissionStillOpen();
            assertUnconfirmedClose(fixture, false);
            fixture.assertOriginalAdmissionStillOpen();
            assertThrows(IllegalStateException.class, fixture.host::start);
            fixture.gate.release.countDown();
            await(() -> fixture.gate.finished.getCount() == 0, "original callback did not finish");
            fixture.host.engine().stopWorkersAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
            fixture.host.close();
            fixture.assertCommittedOriginal();
        }
    }

    @Test void applicationRetriesDeliveryDrainBeforeClosingItsOriginalHost() throws Exception {
        try (Delivery fixture = new Delivery()) {
            interruptClose(fixture.application::close);
            fixture.assertAdmissionOpen();
            assertThrows(IllegalStateException.class, fixture.application::start);
            assertThrows(IllegalStateException.class, fixture.application::recoverOnce);
            interruptClose(fixture.application::close);
            fixture.assertAdmissionOpen();
            fixture.release();
            fixture.application.close();
            fixture.application.close();
            assertInstanceOf(PostgresAdmissionResult.RolledBack.class,
                    fixture.admission.inTransaction(connection -> "closed"));
        }
    }

    @Test void serviceRetriesTheSameApplicationAndRetainsProgressUntilConfirmed() throws Exception {
        try (Delivery fixture = new Delivery()) {
            ManagedModelProgress progress = new ManagedModelProgress();
            ManagedAgentService service = service(fixture.application, progress);
            set(service, "state", ManagedAgentService.State.RUNNING);
            interruptClose(service::close);
            assertEquals(ManagedAgentService.State.FAILED, service.readiness().state());
            assertEquals(false, field(progress, "closed"));
            fixture.assertAdmissionOpen();
            assertThrows(ManagedAgentService.LifecycleException.class, service::start);
            assertRefusesNewRequests(service);
            interruptClose(service::close);
            assertEquals(false, field(progress, "closed"));
            fixture.assertAdmissionOpen();
            fixture.release();
            service.close();
            service.close();
            assertEquals(ManagedAgentService.State.CLOSED, service.readiness().state());
            assertEquals(true, field(progress, "closed"));
            assertThrows(ManagedAgentService.LifecycleException.class, service::start);
            assertRefusesNewRequests(service);
        }
    }

    @Test void mainOwnerRetainsBorrowedResourcesForAnActuallyBlockedDelivery() throws Exception {
        try (Delivery fixture = new Delivery()) {
            ManagedAgentService service = service(fixture.application, new ManagedModelProgress());
            AtomicInteger borrowedClosed = new AtomicInteger();
            Class<?> ownerType = Class.forName(ManagedServiceMain.class.getName() + "$Owner");
            Constructor<?> constructor = ownerType.getDeclaredConstructor(AutoCloseable.class);
            constructor.setAccessible(true);
            Object owner = constructor.newInstance((AutoCloseable) borrowedClosed::incrementAndGet);
            set(owner, "service", service);
            Method shutdown = ownerType.getDeclaredMethod("shutdown");
            shutdown.setAccessible(true);
            Thread.currentThread().interrupt();
            try {
                shutdown.invoke(owner);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            shutdown.invoke(owner);
            assertEquals(0, borrowedClosed.get());
            assertEquals(true, field(owner, "failed"));
            assertEquals(ManagedAgentService.State.FAILED, service.readiness().state());
            fixture.assertAdmissionOpen();
            fixture.release();
            service.close();
            assertEquals(ManagedAgentService.State.CLOSED, service.readiness().state());
        }
    }

    private static void assertUnconfirmedClose(Materialization fixture, boolean interrupted) {
        long started = System.nanoTime();
        if (interrupted) Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, fixture.host::close);
            if (interrupted) assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3),
                "one close call must not append a second shutdown budget");
        assertEquals(1, fixture.gate.release.getCount());
    }

    private static void interruptClose(Runnable close) {
        Thread.currentThread().interrupt();
        try {
            assertThrows(RuntimeException.class, close::run);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static ManagedAgentService service(PostgresDurableAgentApplication application,
            ManagedModelProgress progress) throws Exception {
        // Isolate owner lifecycle, without inventing a new public registration/qualification path.
        Constructor<ManagedAgentService> constructor =
                ManagedAgentService.class.getDeclaredConstructor(Map.class, Map.class);
        constructor.setAccessible(true);
        return constructor.newInstance(Map.of(DOMAIN, application), Map.of(DOMAIN, progress));
    }

    private static void assertRefusesNewRequests(ManagedAgentService service) {
        var principal = new SessionPrincipal(DOMAIN.tenant(), DOMAIN.application(),
                new IntentActor("test-idp", "owner", ActorKind.HUMAN), "sha256:" + "a".repeat(64),
                EnumSet.allOf(SessionPrincipal.Permission.class));
        for (var operation : List.of(SessionEndpoint.Operation.CREATION_SCOPE,
                SessionEndpoint.Operation.CREATE_SESSION)) {
            var request = new SessionEndpoint.Request(operation, Optional.empty(), Optional.empty(),
                    Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                    Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
            assertEquals(503, service.handle(principal, request, permission -> true).status());
        }
    }

    private static final class Delivery implements AutoCloseable {
        final PostgresDurableAgentApplication application;
        final PostgresDurableAdmission admission;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "close-drain-delivery-fixture");
            thread.setDaemon(true);
            return thread;
        });

        Delivery() throws Exception {
            application = new PostgresDurableAgentApplication(applicationDatabase, "close-drain", new byte[32],
                    binding -> Optional.empty(), ARTIFACT, PostgresDurableAgentApplication.Settings.defaults(),
                    builder -> builder.worker(new DurableProcessEngineConfig.Worker(false, null,
                            Duration.ofSeconds(30), Duration.ofMillis(10), Duration.ofSeconds(1), 100, 64, 1, 1, 1)));
            DurableAgentHost host = (DurableAgentHost) field(application, "host");
            admission = PostgresDurableAdmission.bind(host.engine());
            worker.execute(() -> { entered.countDown(); uninterruptibly(release); });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            // The real scheduler is noncooperative; keep the same application and Host throughout.
            set(application, "worker", worker);
        }

        void assertAdmissionOpen() {
            assertInstanceOf(PostgresAdmissionResult.Committed.class, admission.inTransaction(connection -> 1));
        }

        void release() throws InterruptedException {
            release.countDown();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }

        @Override public void close() throws Exception {
            release.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
            Thread.interrupted();
            application.close();
        }
    }

    private static final class Materialization implements AutoCloseable {
        final RunId runId = RunId.of(UUID.randomUUID().toString());
        final Gate gate = new Gate(runId.value());
        final AtomicInteger modelCalls = new AtomicInteger();
        final DurableAgentHost host;
        final PostgresDurableAdmission admission;
        final DurableAgentDeployment deployment;

        Materialization(Duration shutdownTimeout) {
            AgentModel model = new AgentModel() {
                @Override public String id() { return "never-dispatched"; }
                @Override public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> events) {
                    modelCalls.incrementAndGet();
                    throw new AssertionError("This close-window fixture must not dispatch a model");
                }
            };
            Agent agent = Agent.builder().id("close-drain").version("1").instructions("Answer").model(model).build();
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
            ExecutionRequirementRef requirement = new ExecutionRequirementRef(
                    EvidenceDigests.sha256(runId.value().getBytes(StandardCharsets.UTF_8)));
            DurableAgentInbox inbox = (DurableAgentInbox) Proxy.newProxyInstance(DurableAgentInbox.class.getClassLoader(),
                    new Class<?>[]{DurableAgentInbox.class}, (proxy, method, args) -> {
                        if (method.getName().equals("expireDue")) return null;
                        throw new AssertionError("Unexpected Inbox call: " + method.getName());
                    });
            host = new DurableAgentHost(new PostgresDurableStore(database),
                    new PostgresDurableEvidenceStore(database, TENANT, 10), binding -> Optional.of(deployment),
                    event -> {}, inbox, Clock.systemUTC(),
                    builder -> builder.shutdownTimeout(shutdownTimeout)
                            .worker(new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(30),
                                    Duration.ofMillis(10), Duration.ofSeconds(1), 100, 64, 1, 1, 1)
                                    .withClaimSelector(ClaimSelector.registered(Set.of(requirement)))),
                    ARTIFACT, gate, DurableAgentPublication.NONE);
            admission = PostgresDurableAdmission.bind(host.engine());
            gate.admission = admission;
            var nativeStart = host.agents().prepareNative(
                    host.agents().prepare(runId, deployment, AgentRequest.text("materialize once")));
            var prepared = admission.prepare(nativeStart.runId(), nativeStart.definition(), nativeStart.input(), requirement);
            assertInstanceOf(PostgresAdmissionResult.Committed.class,
                    admission.inTransaction(connection -> admission.stage(connection, prepared, false)));
        }

        void start() throws InterruptedException {
            host.start();
            assertTrue(gate.entered.await(60, TimeUnit.SECONDS), "Actual materialize Effect did not enter");
        }

        void assertOriginalAdmissionStillOpen() {
            assertInstanceOf(PostgresAdmissionResult.Committed.class, admission.inTransaction(connection -> 1));
            assertEquals(1, gate.release.getCount());
        }

        void assertCommittedOriginal() throws Exception {
            assertInstanceOf(PostgresAdmissionResult.Committed.class, gate.outcome.get());
            assertEquals(1, gate.enteredCount.get());
            assertEquals(0, modelCalls.get());
            try (Connection connection = database.getConnection()) {
                try (var statement = connection.prepareStatement(
                        "SELECT original_frame FROM cfa_close_drain_fixture WHERE run_id=? AND effect_id=?")) {
                    statement.setObject(1, UUID.fromString(runId.value()));
                    statement.setObject(2, UUID.fromString(gate.effectId.get()));
                    try (var rows = statement.executeQuery()) {
                        assertTrue(rows.next());
                        assertEquals(gate.frame.get(), rows.getString(1));
                        assertFalse(rows.next());
                    }
                }
                try (var statement = connection.prepareStatement(
                        "SELECT status,dispatch_attempts FROM cf_durable_effect WHERE run_id=? AND effect_id=?")) {
                    statement.setObject(1, UUID.fromString(runId.value()));
                    statement.setObject(2, UUID.fromString(gate.effectId.get()));
                    try (var rows = statement.executeQuery()) {
                        assertTrue(rows.next());
                        assertEquals("COMPLETED", rows.getString(1));
                        assertEquals(1, rows.getInt(2));
                    }
                }
            }
            var evidence = new PostgresDurableEvidenceStore(database, TENANT, 10);
            assertTrue(evidence.receipt(runId.value(), gate.effectId.get(), "materialize", gate.frame.get()).isPresent());
            assertTrue(evidence.receipt(runId.value(), gate.effectId.get(), "materialize:result", gate.frame.get()).isPresent());
        }

        @Override public void close() throws Exception {
            gate.release.countDown();
            gate.finished.await(10, TimeUnit.SECONDS);
            Thread.interrupted();
            host.close();
        }
    }

    private static final class Gate implements DurableAgentManagedRuntime {
        final String expectedRun;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicInteger enteredCount = new AtomicInteger();
        final AtomicReference<String> effectId = new AtomicReference<>();
        final AtomicReference<String> frame = new AtomicReference<>();
        final AtomicReference<PostgresAdmissionResult<Integer>> outcome = new AtomicReference<>();
        PostgresDurableAdmission admission;

        Gate(String expectedRun) { this.expectedRun = expectedRun; }

        @Override public Optional<String> captureMaterialization(DurableAgentContinuation input, String effect,
                DurableAgentFrame observed, DurableEffectContext actual) {
            assertEquals(expectedRun, input.runId());
            assertEquals(expectedRun, observed.agentRunId());
            effectId.set(effect);
            frame.set(input.frameRef());
            enteredCount.incrementAndGet();
            entered.countDown();
            try {
                uninterruptibly(release);
                PostgresAdmissionResult<Integer> original = admission.inTransaction(connection -> {
                    try (var statement = connection.prepareStatement(
                            "INSERT INTO cfa_close_drain_fixture(run_id,effect_id,original_frame) VALUES(?,?,?)")) {
                        statement.setObject(1, UUID.fromString(input.runId()));
                        statement.setObject(2, UUID.fromString(effect));
                        statement.setString(3, input.frameRef());
                        return statement.executeUpdate();
                    }
                });
                outcome.set(original);
                if (!(original instanceof PostgresAdmissionResult.Committed<?>)) {
                    throw new IllegalStateException("Original materialization transaction was not committed: " + original);
                }
                return Optional.empty();
            } finally {
                finished.countDown();
            }
        }
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), message);
    }

    private static void uninterruptibly(CountDownLatch latch) {
        for (;;) {
            try { latch.await(); return; }
            catch (InterruptedException ignored) { /* Deliberately noncooperative fault-window fixture. */ }
        }
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
