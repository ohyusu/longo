package example.managedcontext;

import java.io.IOException;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.context.*;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.*;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;

/** Explicit controlled development Host; no production or task-quality qualification is issued here. */
public final class ManagedContextHost {
    private static final String DOMAIN = "context-http-execution", NAMESPACE = "context-http-materials";
    private static final ScopeContext SCOPE = new ScopeContext("context-source", "context-tenant", "context-application");
    private static final IntentActor ACTOR = new IntentActor("context-consumer", "context-owner", ActorKind.SERVICE);
    private static final String OWNER = InternalMaterialCodec.encode(Map.of("owner", "context-owner"), 1024).digest();
    private ManagedContextHost() {}

    /** prepare CONFIG | serve CONFIG | install INSTALL_CONFIG (explicit existing-database migrations only). */
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Exact mode and configuration required");
        if (args[0].equals("install")) { ManagedApplications.adminInstall(Path.of(args[1])); return; }
        JsonNode config = ContextApplicationFactory.JSON.readTree(bounded(Path.of(args[1]), 65536));
        require(config.propertyNames().equals(Set.of("schema", "bundleDirectory", "definitionFile", "profileFile",
                "controlDirectory", "jdbcUrl", "jdbcUser", "jdbcPasswordFile", "businessTokenFile",
                "modelCredentialFile", "materialKeyFile", "inboxKeyFile", "listenPort")), "Host configuration fields");
        require(text(config, "schema").equals("example.managed-context-host/1"), "Host configuration schema");
        Path controls = Path.of(text(config, "controlDirectory"));
        require(Files.isDirectory(controls, LinkOption.NOFOLLOW_LINKS), "Dedicated controls directory required");
        var probe = new ContextApplicationFactory.Probe(controls);
        var factory = new ContextApplicationFactory(probe);
        Path bundle = Path.of(text(config, "bundleDirectory"));
        if (args[0].equals("prepare")) {
            var prepared = ManagedApplications.prepareContext(factory, bounded(Path.of(text(config, "definitionFile")), 65536));
            prepared.write(bundle);
            System.out.println("PREPARED " + prepared.releaseRef()); return;
        }
        require(args[0].equals("serve"), "Unknown Host mode");
        var prepared = ManagedApplications.load(factory, bundle);
        var opened = ManagedApplications.open(prepared, factory, ref -> {
            require(ref.equals(ContextApplicationFactory.CREDENTIAL), "Undeclared credential");
            try { return secret(config, "modelCredentialFile"); } catch (Exception e) { throw new IllegalStateException("Model credential unavailable"); }
        }, SCOPE);
        ExecutorService reader = Executors.newSingleThreadExecutor();
        HikariDataSource database = null;
        boolean launched = false;
        try {
            var source = new ContextRetrievalBinding("catalog", "g1",
                    query -> ACTOR.equals(query.actor()) && query.maxItems() == 1, query -> {
                long entry = probe.increment("sourceReads");
                try {
                    Files.write(controls.resolve("source-query-" + entry + ".json"), ContextApplicationFactory.JSON.writeValueAsBytes(
                            Map.of("schema", "example.context-source-query/1", "sessionId", query.session().sessionId(),
                                    "scope", query.session().scope(), "commandId", query.operation().commandId(),
                                    "text", query.text(), "maxItems", query.maxItems(), "deadline", query.deadline().toString())),
                            StandardOpenOption.CREATE_NEW);
                    Files.write(controls.resolve("source-entered"), new byte[0], StandardOpenOption.CREATE_NEW);
                }
                catch (IOException failure) { return CompletableFuture.failedFuture(failure); }
                return CompletableFuture.supplyAsync(() -> {
                    try {
                        while (!Files.isRegularFile(controls.resolve("source-release"), LinkOption.NOFOLLOW_LINKS)) {
                            query.cancellation().throwIfCancellationRequested();
                            require(Instant.now().isBefore(query.deadline()), "Original source deadline elapsed");
                            Thread.sleep(20);
                        }
                        return List.of(new ContextRetrievedDocument("retention", "revision-1", ContextApplicationFactory.DOCUMENT, Optional.empty()));
                    } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new CompletionException(interrupted); }
                }, reader);
            }, (query, document) -> !Files.exists(controls.resolve("revoke-source")),
                    (query, document) -> { probe.increment("rankerEntries"); return 1; });
            var bindings = new PostgresContextRetrievalBindings(List.of(new ContextOptions.RetrievalPolicy("lookup", "p1",
                    List.of(source), query -> true)), query -> !Files.exists(controls.resolve("revoke-source")), Duration.ofMinutes(2));
            var registered = RegisteredManagedExecutionHost.create(List.of(opened.publication()), bindings);
            var key = new MaterialEnvelope.KeyMaterial("context-http-key", "k1", new SecretKeySpec(key(config, "materialKeyFile"), "AES"));
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE, SCOPE), key, MaterialEnvelope.KeyRing.of(key));
            var settings = new SessionContractSettings(profile(Path.of(text(config, "profileFile"))), prepared.releaseRef(), NAMESPACE,
                    2, 32, 32, registered.catalog(), (actor, owner, action) -> ACTOR.equals(actor) && OWNER.equals(owner),
                    InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection),
                    EffectDisclosure.ownerAuthorizedReads(new HashSet<>(opened.ownerReadGrants())), registered.runtime());
            var pool = new HikariConfig();
            require(text(config, "jdbcUrl").startsWith("jdbc:postgresql://127.0.0.1:"), "Owned loopback PostgreSQL required");
            pool.setJdbcUrl(text(config, "jdbcUrl")); pool.setUsername(text(config, "jdbcUser"));
            pool.setPassword(secret(config, "jdbcPasswordFile")); pool.setMaximumPoolSize(12); pool.setMinimumIdle(0);
            pool.setPoolName("managed-context-example"); database = new HikariDataSource(pool);
            var actual = OrderedRuntimeArtifacts.capture();
            var domain = ManagedDomain.of(DomainKey.of(SCOPE.tenantId(), SCOPE.applicationId()), DOMAIN, database,
                    key(config, "inboxKeyFile"), registered.catalog(), actual.artifact(ManagedServiceMain.class).content().digest().substring(7),
                    new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)), settings,
                    builder -> builder.runtimeMode(ProcessRuntimeMode.INTERPRETED)
                            .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "context-example-shutdown"))
                            .worker(new DurableProcessEngineConfig.Worker(true, "context-http-worker", Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 2, 4, 2)), registered.runtime());
            var permissions = Set.of(SessionPrincipal.Permission.CREATE_SESSION, SessionPrincipal.Permission.SUBMIT,
                    SessionPrincipal.Permission.READ, SessionPrincipal.Permission.PREPARE_CONTEXT,
                    SessionPrincipal.Permission.CANCEL_CONTEXT_WORK, SessionPrincipal.Permission.USE_CONTEXT);
            String businessToken = secret(config, "businessTokenFile");
            HikariDataSource ownedDatabase = database;
            var launch = new ManagedServiceLaunch(List.of(domain), 1, token -> token.equals(businessToken)
                    ? Optional.of(new SessionPrincipal(SCOPE.tenantId(), SCOPE.applicationId(), ACTOR, OWNER, permissions))
                    : Optional.empty(), new InetSocketAddress("127.0.0.1", config.get("listenPort").intValue()), 16, 128,
                    () -> {
                        close(opened, reader, ownedDatabase);
                        long pid = ProcessHandle.current().pid();
                        Files.write(controls.resolve("host-resources-closed-" + pid + ".json"),
                                ContextApplicationFactory.JSON.writeValueAsBytes(Map.of(
                                        "schema", "example.managed-context-stop/1", "pid", pid,
                                        "startedAt", ProcessHandle.current().info().startInstant().orElseThrow().toString(),
                                        "closedAt", Instant.now().toString())), StandardOpenOption.CREATE_NEW);
                    });
            System.out.println("MODE CONTROLLED_DEVELOPMENT; production and model quality NOT_EVALUATED");
            launched = true;
            ManagedServiceMain.run(launch);
        } finally {
            // Once handed off, the service owns borrower/resource shutdown and preserves an unconfirmed close.
            if (!launched) close(opened, reader, database);
        }
    }

    @SuppressWarnings("unchecked") private static EffectiveProfile profile(Path original) throws Exception {
        Map<String, Object> value = ContextApplicationFactory.JSON.readValue(bounded(original, 65536), Map.class);
        var declaration = InternalMaterialCodec.encode(Map.of("schema", "example.context-profile-input/1", "mode", "CONTROLLED_DEVELOPMENT",
                "productionQualification", "NOT_EVALUATED", "executionScope", DOMAIN, "originalTemplate", InternalMaterialCodec.encode(value, 65536).digest()), 65536);
        Map<String, Object> execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", DOMAIN); execution.put("qualificationRef", declaration.digest());
        var canonical = InternalMaterialCodec.encode(value, 65536);
        var base = ProfileReaderV1.readEffective(InternalMaterialCodec.encode(Map.of("value", value, "digest", canonical.digest()), 65536).bytes(), 65536);
        return EffectiveProfile.withManagedRetrieval(EffectiveProfile.withTurnPublication(
                EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(base, 4), 2)),
                EffectiveProfile.ContextLimits.standard(), List.of("lookup"));
    }
    private static void close(ManagedApplications.Opened opened, ExecutorService reader, HikariDataSource database) throws Exception {
        Exception problem = null;
        reader.shutdownNow();
        try { if (!reader.awaitTermination(10, TimeUnit.SECONDS)) throw new IllegalStateException("Source executor did not exit"); }
        catch (Exception failure) { problem = failure; }
        if (problem == null) {
            try { opened.close(); } catch (Exception failure) { problem = failure; }
        }
        if (problem == null && database != null) database.close();
        if (problem != null) throw problem;
    }
    private static byte[] key(JsonNode config, String field) throws Exception {
        byte[] bytes = bounded(Path.of(text(config, field)), 32); require(bytes.length == 32, "Persistent 32-byte key required"); return bytes;
    }
    private static String secret(JsonNode config, String field) throws Exception { return new String(bounded(Path.of(text(config, field)), 16384), StandardCharsets.UTF_8).strip(); }
    private static String text(JsonNode value, String field) { var item = value.get(field);require(item != null && item.isString() && !item.stringValue().isBlank(), "Text field required");return item.stringValue(); }
    private static byte[] bounded(Path path, int limit) throws Exception {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "Regular input required");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { byte[] bytes = input.readNBytes(limit + 1);require(bytes.length <= limit, "Input bound");return bytes; }
    }
    private static void require(boolean value, String reason) { if (!value) throw new IllegalArgumentException(reason); }
}
