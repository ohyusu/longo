package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.*;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import javax.crypto.spec.SecretKeySpec;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated PG original-authority lifecycle only. No Workspace worker, tool dispatch or production qualification. */
@EnabledIfEnvironmentVariable(named = "LONGO_BOOTSTRAP_TEST_URL", matches = ".+")
class ManagedDomainPreloadLifecycleTest {
    @Test void originalLookupPreloadsBeforeWorkersAndFailedAssemblyClosesItsApplication() throws Exception {
        Path root = Path.of(System.getProperty("cfa.bootstrap.test.directory")).toRealPath();
        var database = new PGSimpleDataSource(); database.setURL(System.getenv("LONGO_BOOTSTRAP_TEST_URL"));
        database.setUser(System.getenv().getOrDefault("LONGO_BOOTSTRAP_TEST_USER", "postgres"));
        database.setConnectTimeout(3); database.setSocketTimeout(10);
        Flyway.configure().dataSource(database).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_evidence_schema_history").baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo/durable").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_session_schema_history").baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo/session").load().migrate();
        var ownerAllowed = new AtomicBoolean(true);
        var owner = new TrustedOwner(NativeWorkspaceConsumerTest.ACTOR, "sha256:" + "a".repeat(64),
                action -> action == TrustedOwner.Action.READ && ownerAllowed.get());
        CommandReply.Accepted<CommandReceipt.SessionCreated> created;
        var first = domain(database, root.resolve("first"));
        try (var service = ManagedAgentService.assemble(List.of(first.domain), 1)) {
            service.start();
            try (var http = new SessionHttpServer(service, token -> Optional.of(new SessionPrincipal(
                    NativeWorkspaceConsumerTest.SOURCE.tenantId(), NativeWorkspaceConsumerTest.SOURCE.applicationId(),
                    NativeWorkspaceConsumerTest.ACTOR, owner.ownerBindingRef(), EnumSet.allOf(SessionPrincipal.Permission.class))),
                    new InetSocketAddress("127.0.0.1", 0), 2, 8);
                 var client = AgentClient.open(ClientOptions.of(http.uri(), () -> "test", owner.actor().issuerId(),
                         owner.actor().subjectId(), ClientOptions.ActorKind.SERVICE, Duration.ofSeconds(10), 1_048_576, 1_048_576))) {
                var scope = ParentScopeRef.of(client.creationScope().toCompletableFuture().join().scope());
                @SuppressWarnings("unchecked") var accepted = (CommandReply.Accepted<CommandReceipt.SessionCreated>)
                        assertInstanceOf(CommandReply.Accepted.class, client.createSession(scope, CreateSessionRequest.defaults(),
                                CommandKey.of("original-before-restart")).toCompletableFuture().join());
                created = accepted;
            }
        }
        var source = new AtomicReference<ManagedDomain.OriginalSessionSource>();
        var hooks = new AtomicInteger();
        var second = domain(database, root.resolve("second"));
        var registered = second.domain.withOriginalSessionAssembly(NativeWorkspaceConsumerTest.SOURCE, original -> {
            hooks.incrementAndGet(); source.set(original);
            assertEquals(NativeWorkspaceConsumerTest.SOURCE, original.source());
            assertEquals(NativeWorkspaceConsumerTest.DOMAIN, original.executionScope());
            assertEquals(created.receipt(), original.lookup().read(owner, created.lookupRef()).commandView().orElseThrow().receipt());
        });
        assertThrows(IllegalArgumentException.class, () -> registered.withOriginalSessionAssembly(NativeWorkspaceConsumerTest.SOURCE, original -> {}));
        assertThrows(IllegalArgumentException.class, () -> second.domain.withOriginalSessionAssembly(
                new ScopeContext("another-authority", NativeWorkspaceConsumerTest.SOURCE.tenantId(),
                        NativeWorkspaceConsumerTest.SOURCE.applicationId()), original -> {}));
        try (var service = ManagedAgentService.assemble(List.of(registered), 1)) {
            assertEquals(1, hooks.get()); assertEquals(ManagedAgentService.State.ASSEMBLED, service.readiness().state());
            assertEquals(0, service.readiness().runningDomains()); assertFalse(service.readiness().ready());
            ownerAllowed.set(false);
            assertThrows(RuntimeException.class, () -> source.get().lookup().read(owner, created.lookupRef()));
            ownerAllowed.set(true);
            assertEquals(created.receipt(), source.get().lookup().read(owner, created.lookupRef()).commandView().orElseThrow().receipt());
        }
        assertThrows(RuntimeException.class, () -> source.get().lookup().read(owner, created.lookupRef()));
        var third = domain(database, root.resolve("third"));
        var failedSource = new AtomicReference<ManagedDomain.OriginalSessionSource>();
        var failing = third.domain.withOriginalSessionAssembly(NativeWorkspaceConsumerTest.SOURCE, original -> {
            failedSource.set(original);
            assertEquals(created.receipt(), original.lookup().read(owner, created.lookupRef()).commandView().orElseThrow().receipt());
            throw new IllegalStateException("controlled preload failure");
        });
        assertThrows(RuntimeException.class, () -> ManagedAgentService.assemble(List.of(failing), 1));
        assertNotNull(failedSource.get());
        assertThrows(RuntimeException.class, () -> failedSource.get().lookup().read(owner, created.lookupRef()));
        assertEquals(0, first.fixture.model.calls.get() + second.fixture.model.calls.get() + third.fixture.model.calls.get());
        try (var c = database.getConnection(); var q = c.createStatement(); var rows = q.executeQuery("SELECT count(*) FROM cf_durable_run")) {
            assertTrue(rows.next()); assertEquals(0, rows.getLong(1));
        }
    }

    private record FixtureDomain(ManagedDomain domain, NativeWorkspaceConsumerTest.Fixture fixture) {}
    private FixtureDomain domain(PGSimpleDataSource database, Path directory) throws Exception {
        Files.createDirectories(directory);
        var host = new NativeWorkspaceConsumerTest.Host(directory.resolve("retained"));
        var runtime = new PostgresManagedWorkspaceRuntime(host);
        var fixture = new NativeWorkspaceConsumerTest.Fixture(runtime);
        var publication = new NativeWorkspacePublication(); publication.prepare(fixture); host.initialize(publication, fixture);
        var catalog = ManagedReleaseCatalog.of(List.of(publication.rebind(fixture)));
        byte[] value = Files.readAllBytes(Path.of(System.getProperty("cfa.workspace.base.profile")));
        @SuppressWarnings("unchecked") var object = (Map<String,Object>) new tools.jackson.databind.json.JsonMapper().readValue(value, Map.class);
        @SuppressWarnings("unchecked") var execution = (Map<String,Object>) object.get("execution");
        execution.put("transactionDomainRef", NativeWorkspaceConsumerTest.DOMAIN);
        byte[] exact = NativeWorkspacePublication.canonical(object);
        var base = ProfileReaderV1.readEffective(NativeWorkspacePublication.canonical(Map.of("value", object,
                "digest", "sha256:" + WorkspaceResourceDocuments.digest(exact))), 1_048_576);
        var profile = EffectiveProfile.withWorkspaceOperations(EffectiveProfile.withSessionForks(base,
                EffectiveProfile.ForkLimits.standard()), 8);
        byte[] keyBytes = new byte[32]; Arrays.fill(keyBytes, (byte) 73);
        var key = new MaterialEnvelope.KeyMaterial("workspace-test-key", "key-1", new SecretKeySpec(keyBytes, "AES"));
        var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NativeWorkspaceConsumerTest.NAMESPACE,
                NativeWorkspaceConsumerTest.SOURCE), key, MaterialEnvelope.KeyRing.of(key));
        var settings = new SessionContractSettings(profile, publication.manifest().digest(), NativeWorkspaceConsumerTest.NAMESPACE,
                2, 8, 8, catalog, (actor, owner, action) -> actor.equals(NativeWorkspaceConsumerTest.ACTOR),
                (actor, interaction, action) -> actor.equals(NativeWorkspaceConsumerTest.ACTOR), runtime, Optional.of(protection), runtime, runtime);
        byte[] inbox = new byte[32]; Arrays.fill(inbox, (byte) 37);
        var domain = ManagedDomain.of(DomainKey.of(NativeWorkspaceConsumerTest.SOURCE.tenantId(), NativeWorkspaceConsumerTest.SOURCE.applicationId()),
                NativeWorkspaceConsumerTest.DOMAIN, database, inbox, catalog, publication.applicationArtifactDigest(),
                PostgresDurableAgentApplication.Settings.defaults(), settings, config -> config.runtimeMode(ProcessRuntimeMode.INTERPRETED), runtime);
        return new FixtureDomain(domain, fixture);
    }
}
