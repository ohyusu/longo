package io.github.ohyusu.longo.durable.conformance;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.PostgresContextRetrievalBindings;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRuntime;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.PublishedRelease;
import io.github.ohyusu.longo.service.RegisteredManagedExecutionHost;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;

/**
 * Original selected-result recovery over real PostgreSQL with one borrowed connection.
 * CREATE/SUBMIT and native execution produce the retained identities and receipts.
 * The deterministic repository model and read tools make no external Provider calls.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_RESULT_CONNECTION_TEST_URL", matches = ".+")
class ManagedResultConnectionConformanceTest {
    private static final String DOMAIN = "managed-result-connection";
    private static final String NAMESPACE = "managed-result-materials";
    private static final AtomicInteger BORROWS = new AtomicInteger();
    private static HikariDataSource pool;
    private static DataSource database;
    private static ManagedV1Publication publication;
    private static PublishedRelease published;
    private static EffectiveProfile profile;
    private static MaterialProtection protection;
    private static List<Selected> selected;
    private static SessionRef session;
    private static long originalCalls, originalHead, originalReceipts;

    @BeforeAll
    static void prepareOriginalExecution() throws Exception {
        var configuration = new HikariConfig();
        configuration.setDataSource(DurablePostgresFixture.fromEnvironment("LONGO_MANAGED_RESULT_CONNECTION_TEST_URL"));
        configuration.setMaximumPoolSize(8);
        configuration.setMinimumIdle(0);
        configuration.setConnectionTimeout(1_000);
        pool = new HikariDataSource(configuration);
        database = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("getConnection")) BORROWS.incrementAndGet();
                    try { return method.invoke(pool, arguments); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
        DurablePostgresFixture.migrate(database);
        Flyway.configure().dataSource(database).table("cfa_session_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo/session").load().migrate();
        ManagedV1Fixture.seed(database, "RESULT-CONNECTION");
        publication = new ManagedV1Publication();
        published = publication.publish(new ManagedV1Fixture(database),
                (release, draft) -> draft.withExecutionRegistration(registration(release, draft)));
        profile = EffectiveProfile.withTurnPublication(profile());
        var key = new MaterialEnvelope.KeyMaterial("result-test-key", "1", new SecretKeySpec(new byte[32], "AES"));
        protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE,
                new ScopeContext("fixture-source", "tenant", "application")), key, MaterialEnvelope.KeyRing.of(key));
        String subject = UUID.randomUUID().toString();
        var actor = new IntentActor("result-connection-consumer", subject, ActorKind.HUMAN);
        var owner = new TrustedOwner(actor, "sha256:" + digest(subject.getBytes(StandardCharsets.UTF_8)), action -> true);
        try (Serving serving = open(true)) {
            var authority = serving.application().sessionAuthority();
            var created = authority.command(owner, commandKey(), document(Map.of()),
                    new CommandReadContext.Create(authority.creationScope(owner).scope(), actor, Optional.empty()));
            session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
            var submitted = authority.command(owner, commandKey(),
                    document(Map.of("input", Map.of("content", List.of(Map.of("type", "text", "text", "read order"))))),
                    new CommandReadContext.Submit(session, actor, Optional.empty()));
            TurnRef turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
            serving.application().start();
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                    turn.turnId()) == 0 && System.nanoTime() < deadline) Thread.sleep(25);
            assertTrue(serving.application().lastDeliveryFailure().isEmpty(),
                    () -> String.valueOf(serving.application().lastDeliveryFailure()));
            assertEquals(1, number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                    turn.turnId()));
            assertEquals(Optional.of(TurnView.TerminationReason.COMPLETED), authority.turn(owner, turn).termination());
        }
        var store = new PostgresDurableEvidenceStore(database, NAMESPACE, 10, Optional.of(protection));
        var documents = new EvidenceDocuments(store);
        var source = RegisteredManagedExecutionHost.create(List.of(published));
        var actions = new DurableAgentProcessActions(source.catalog(), store, Clock.systemUTC());
        var originals = new ArrayList<Selected>();
        // Read original receipts, then reconstruct the public STEP carrier from the exact retained input frame.
        try (var c = database.getConnection(); var s = c.prepareStatement(
                "SELECT run_id,effect_id,request_digest,result_digest FROM cfa_durable_receipt "
                + "WHERE tenant=? AND operation='materialize:result' ORDER BY effect_id")) {
            s.setString(1, NAMESPACE);
            try (var rows = s.executeQuery()) {
                while (rows.next()) originals.add(new Selected(rows.getString(1), rows.getString(2),
                        rows.getString(3), rows.getString(4), null));
            }
        }
        assertFalse(originals.isEmpty(), "Actual Context execution must retain selected materialization results");
        var complete = new ArrayList<Selected>();
        for (Selected value : originals) {
            var input = actions.initial(documents.read(value.request(), DurableAgentFrame.class));
            assertEquals(value.request(), input.frameRef());
            assertEquals(value.run(), input.runId());
            complete.add(new Selected(value.run(), value.effect(), value.request(), value.result(), input));
        }
        selected = List.copyOf(complete);
        originalCalls = number("SELECT count(*) FROM managed_v1_test.calls");
        originalHead = number("SELECT head_position FROM cfa_durable_session_head WHERE session_id=?", session.sessionId());
        originalReceipts = number("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=?", NAMESPACE);
        pool.setMaximumPoolSize(1);
        pool.getHikariPoolMXBean().softEvictConnections();
        assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
        System.out.println("ORIGINAL_RESULT_RECOVERY_SETUP receipts=" + selected.size());
    }

    @AfterAll static void closePool() { if (pool != null) pool.close(); }

    @AfterEach
    void originalFactsAndBorrowedResourcesRemainClosed() throws Exception {
        assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
        assertEquals(originalCalls, number("SELECT count(*) FROM managed_v1_test.calls"));
        assertEquals(originalHead, number("SELECT head_position FROM cfa_durable_session_head WHERE session_id=?",
                session.sessionId()));
        assertEquals(originalReceipts, number("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=?", NAMESPACE));
    }

    @Test
    void originalSelectedResultsUseTheOneSourceConnection() throws Exception {
        try (Serving serving = open(false)) {
            for (Selected value : selected) {
                int before = BORROWS.get();
                serving.runtime().verifyResult(value.input(), value.effect(), "materialize", value.result());
                assertEquals(1, BORROWS.get() - before, "The original source transaction is the only connection owner");
            }
        }
    }

    @Test
    void conflictingOriginalResultRemainsRejectedWithoutAnotherConnection() throws Exception {
        try (Serving serving = open(false)) {
            Selected value = selected.get(0);
            int before = BORROWS.get();
            var failure = assertThrows(IllegalStateException.class,
                    () -> serving.runtime().verifyResult(value.input(), value.effect(), "materialize", "f".repeat(64)));
            assertTrue(failure.getMessage().contains("original result selection"), failure.getMessage());
            assertEquals(1, BORROWS.get() - before);
        }
    }

    private static Serving open(boolean worker) throws Exception {
        var assembly = RegisteredManagedExecutionHost.create(List.of(published));
        var settings = new SessionContractSettings(profile, published.releaseRef(), NAMESPACE, 2, 8, 8,
                assembly.catalog(), (actor, owner, action) -> true, InteractionAuthorization.DENY,
                InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection),
                ManagedV1Publication.sourceOwnerReads(published), assembly.runtime());
        var application = new PostgresDurableAgentApplication(database, DOMAIN, new byte[32], assembly.catalog(),
                publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                builder -> builder.runtimeMode(ProcessRuntimeMode.INTERPRETED)
                        .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(100), "result-connection-test"))
                        .worker(new DurableProcessEngineConfig.Worker(worker, null, Duration.ofSeconds(3),
                                Duration.ofMillis(20), Duration.ofMillis(100), 10_000, 32, 1, 1, 1)),
                settings, assembly.runtime());
        return new Serving(application, assembly.runtime());
    }

    private static ExecutionRegistration registration(ReleaseManifest release, DurableAgentDeployment draft) {
        var modelCredential = release.credentialSlots().get("model-fixture");
        var readCredential = release.credentialSlots().get("database-fixture");
        var model = new ResolvedModelBinding("managed-v1-test-model", "in-process:managed-v1-test-model",
                "fixture-model", "fixture-account", "model-fixture", new CredentialRef("fixture-credentials", "model"),
                modelCredential.resolverContract().content().digest(), modelCredential.audience());
        var resource = new ResourceBinding("orders", "fixture-source", "tenant", "application", "fixture-account",
                "orders", "database-fixture", new CredentialRef("fixture-credentials", "orders"),
                readCredential.resolverContract().content().digest(), readCredential.audience());
        var actualModel = draft.models().get(0);
        Map<String, ExecutionRegistration.ToolRoute> tools = new LinkedHashMap<>();
        draft.tools().forEach(actual -> tools.put(actual.toolName(), new ExecutionRegistration.ReadRoute(
                actual.toolName(), actual.tool().provider(), "sha256:" + actual.implementationDigest(), "orders")));
        return new ExecutionRegistration(release.digest(), Map.of("orders", resource),
                Map.of("managed-v1-test-model", model), release.policies().context().configuration(),
                Map.of("managed-v1-test-model", new ExecutionRegistration.ModelRoute(actualModel.model().provider(),
                        actualModel.model().modelId(), "sha256:" + actualModel.implementationDigest())), tools);
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile() throws Exception {
        Map<String, Object> value;
        try (var input = ManagedResultConnectionConformanceTest.class.getResourceAsStream("/managed-v1/profile-template.value.json")) {
            assertNotNull(input);
            value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
        }
        var execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "managed-result-transaction");
        execution.put("qualificationRef", "sha256:" + digest(json(Map.of("kind", "TEST_INPUT_ONLY",
                "releaseRef", published.releaseRef(), "domain", DOMAIN))));
        return ProfileReaderV1.readEffective(json(Map.of("value", value, "digest", "sha256:" + digest(json(value)))), 1_048_576);
    }

    private static io.github.ohyusu.longo.protocol.json.RawJsonDocument document(Map<String, ?> value) {
        return StrictJsonReader.read(json(value), 1_048_576);
    }
    private static byte[] json(Object value) { return ManagedV1Publication.canonical(value); }
    private static String digest(byte[] value) { return EvidenceDigests.sha256(value); }
    private static String commandKey() { return "result-connection-" + UUID.randomUUID(); }
    private static long number(String sql, Object... values) throws Exception {
        try (var c = database.getConnection(); var s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            try (var r = s.executeQuery()) { assertTrue(r.next()); return r.getLong(1); }
        }
    }
    private record Selected(String run, String effect, String request, String result, DurableAgentContinuation input) {}
    private record Serving(PostgresDurableAgentApplication application, PostgresManagedRuntime runtime) implements AutoCloseable {
        @Override public void close() { application.close(); }
    }
}
