package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.TurnView;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import com.alibaba.compileflow.durable.api.effect.*;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import java.io.*;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import javax.crypto.spec.SecretKeySpec;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Real source PG/native Wait and fixed Git worker/file writer; explicitly integration-test scope only. */
class NativeWorkspaceConsumerTest {
    static final String EXECUTION_DOMAIN = "sha256:" + "d".repeat(64);
    static final String INPUT_SCHEMA = "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"expectedSha256\":{\"type\":\"string\"},\"content\":{\"type\":\"string\"}},\"required\":[\"path\",\"expectedSha256\",\"content\"],\"additionalProperties\":false}";
    static final String COMMAND_INPUT_SCHEMA = "{\"type\":\"object\",\"properties\":{\"argv\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},\"stdin\":{\"type\":\"string\"},\"timeoutSeconds\":{\"type\":\"integer\"}},\"required\":[\"argv\",\"stdin\",\"timeoutSeconds\"],\"additionalProperties\":false}";
    static boolean commandMode(){return "command".equals(System.getProperty("cfa.workspace.native.operation"));}
    static String toolName(){return commandMode()?"run_command":"write_file";}
    static String inputSchema(){return commandMode()?COMMAND_INPUT_SCHEMA:INPUT_SCHEMA;}
    static final String COMMAND_SCRIPT = "printf '%s' \"$EXACT\" > once; /bin/cat >> once; printf x >> dispatch-count";
    static final String OUTPUT_SCHEMA = "{\"type\":\"object\"}";
    static final ScopeContext SOURCE = new ScopeContext("workspace-test-source", "workspace-test-tenant", "workspace-test-app");
    static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("workspace-test-iam", "owner", CommandIntentInput.ActorKind.SERVICE);
    static final CommandIntentInput.IntentActor APPROVER = new CommandIntentInput.IntentActor("workspace-test-iam", "approver", CommandIntentInput.ActorKind.SERVICE);
    static final CommandIntentInput.IntentActor UNRELATED = new CommandIntentInput.IntentActor("workspace-test-iam", "unrelated", CommandIntentInput.ActorKind.SERVICE);
    static final String DOMAIN = "workspace-native-domain";
    static final String NAMESPACE = "workspace-native-source";
    static final String RAW = "opaque-bytes/v1";

    @Test void realCreateReadyNativeApprovalPreservesOriginalOperation() throws Exception {
        String url = System.getenv("LONGO_WORKSPACE_NATIVE_TEST_URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null, "Explicit isolated source PG required");
        Path root = Path.of(System.getProperty("cfa.workspace.native.directory")).toRealPath();
        var database = new PGSimpleDataSource(); database.setURL(url); database.setUser(System.getenv().getOrDefault("LONGO_WORKSPACE_NATIVE_TEST_USER", "postgres"));
        database.setPassword(System.getenv("LONGO_WORKSPACE_NATIVE_TEST_PASSWORD"));
        database.setConnectTimeout(3); database.setSocketTimeout(10);
        Flyway.configure().dataSource(database).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_evidence_schema_history").baselineOnMigrate(true).baselineVersion("0").locations("classpath:db/longo/durable").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_session_schema_history").baselineOnMigrate(true).baselineVersion("0").locations("classpath:db/longo/session").load().migrate();
        var host = new Host(root.resolve("retained"));
        var setup = setup(root, host, (Boolean.getBoolean("cfa.workspace.registered.host") || commandMode()));
        var runtime = setup.runtime(); var fixture = setup.fixture();
        var publication = setup.publication(); var catalog = setup.catalog();
        var profile = profile(root);
        assertTrue(profile.value().limits().forks().isEmpty());
        assertFalse(profile.value().execution().actions().contains(EffectiveProfile.Action.FORK_SESSION));
        byte[] keyBytes = new byte[32]; Arrays.fill(keyBytes, (byte) 73);
        var key = new MaterialEnvelope.KeyMaterial("workspace-test-key", "key-1", new SecretKeySpec(keyBytes, "AES"));
        var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE, SOURCE), key, MaterialEnvelope.KeyRing.of(key));
        var grantedInteraction = new AtomicReference<InteractionRef>();
        var settings = new SessionContractSettings(profile, publication.manifest().digest(), NAMESPACE, 2, 8, 8, catalog,
                (actor, owner, action) -> actor.equals(ACTOR),
                (actor, interaction, action) -> actor.equals(ACTOR)
                        || actor.equals(APPROVER) && interaction.equals(grantedInteraction.get()), runtime,
                Optional.of(protection), runtime, runtime);
        byte[] inbox = new byte[32]; Arrays.fill(inbox, (byte) 37);
        var domain = ManagedDomain.of(DomainKey.of(SOURCE.tenantId(), SOURCE.applicationId()), DOMAIN, database, inbox,
                catalog, publication.applicationArtifactDigest(), new PostgresDurableAgentApplication.Settings(100, 32, 16, Duration.ofMillis(20)), settings,
                config -> config.runtimeMode(ProcessRuntimeMode.INTERPRETED)
                        .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "workspace-native-test"))
                        .worker(new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3), Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1)), runtime);
        try (var service = ManagedAgentService.assemble(List.of(domain), 1)) {
            service.start();
            var exchangeNumber = new AtomicInteger();
            SessionEndpoint recording = (principal, request, authority) -> {
                int number = exchangeNumber.incrementAndGet();
                try {
                    var response = service.handle(principal, request, authority);
                    Files.write(root.resolve(String.format(Locale.ROOT,"http-%03d-%s-response.json",number,request.operation())), response.body());
                    Files.writeString(root.resolve(String.format(Locale.ROOT,"http-%03d-%s-status.txt",number,request.operation())), Integer.toString(response.status()));
                    return response;
                } catch (IOException failure) { throw new IllegalStateException(failure); }
            };
            try (var http = new SessionHttpServer(recording, NativeWorkspaceConsumerTest::authenticate,
                    new InetSocketAddress("127.0.0.1", 0), 4, 32);
                 var client = AgentClient.open(ClientOptions.of(http.uri(), () -> "test", ACTOR.issuerId(), ACTOR.subjectId(), ClientOptions.ActorKind.SERVICE, Duration.ofSeconds(15), 4_194_304, 4_194_304))) {
                setup.sessions().set(client);
                var scope = ParentScopeRef.of(client.creationScope().toCompletableFuture().join().scope());
                var created = accepted(client.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("workspace-create-1")).toCompletableFuture().join());
                SessionRef session = created.result().sessionRef();
                stage(root, "01-create-accepted", Map.of("sessionScope",session.scope(),"sessionId",session.sessionId(),"commandId",created.receipt().commandRef().commandId()));
                setup.owner().set(session);
                verifyRegistrationRootGuard(database, session, root);
                var ready = realReady(root, client, created, host, setup.store());
                host.resources.resolveRetained(session).toCompletableFuture().join();
                if (setup.registered() != null) setup.registered().preload(session).toCompletableFuture().join();
                stage(root, "02-workspace-ready", Map.of("sessionScope",session.scope(),"sessionId",session.sessionId(),"target",ready.executionWorkspace().toString(),"content",Files.readString(ready.executionWorkspace().resolve("hello.txt"))));
                assertEquals("before\n", Files.readString(ready.executionWorkspace().resolve("hello.txt")));
                try (var handle = client.session(session)) {
                    var submit = accepted(handle.submit(SubmitRequest.text("Replace hello.txt with the exact approved bytes"), CommandKey.of("workspace-submit-1")).toCompletableFuture().join());
                    TurnRef turn = submit.result().turnRef();
                    stage(root, "03-submit-accepted", Map.of("sessionId",session.sessionId(),"turnId",turn.turnId()));
                    var waiting = await(database, handle, turn, view -> !view.progress().interactionRefs().isEmpty());
                    var interactionRef = waiting.progress().interactionRefs().get(0);
                    var pending = handle.interaction(interactionRef).toCompletableFuture().join().interaction();
                    assertEquals(InteractionView.State.PENDING, pending.state());
                    var disclosed = assertInstanceOf(PublicContent.PreparedCall.class, handle.content(PublicMaterialRef.of(pending.preparedCallViewRef(), PublicMaterialRef.Kind.PREPARED_CALL_VIEW), ContentReadOptions.of(1_048_576)).toCompletableFuture().join());
                    var publicView = assertInstanceOf(PreparedWorkspaceView.class, disclosed.view());
                    grantedInteraction.set(interactionRef);
                    verifyIndependentApprover(http.uri(), session, turn, pending, publicView, grantedInteraction);
                    stage(root, "04-native-approval-pending", Map.of("turnId",turn.turnId(),"preparedCallRef",pending.preparedCallRef(),"interactionId",interactionRef.interactionId(),"writerEntries",Integer.toString(writeCount(database, host, setup.registered() != null))));
                    assertEquals(pending.preparedCallRef(), publicView.preparedCallRef());
                    assertEquals(interactionRef, publicView.interactionRef());
                    assertEquals(pending.revision(), publicView.interactionRevision());
                    assertEquals(session, publicView.target().sessionRef());
                    if (commandMode()) {
                        var command = assertInstanceOf(PreparedWorkspaceView.Command.class, publicView.operation());
                        assertEquals(List.of("/bin/sh","-c",COMMAND_SCRIPT),command.argv());
                        assertEquals(Duration.ofSeconds(5),command.requestedTimeout());
                        assertEquals(Duration.ofSeconds(5),command.effectiveTimeout());
                        assertEquals("sha256:"+WorkspaceResourceDocuments.digest("-stdin".getBytes(StandardCharsets.UTF_8)),command.stdin().digest());
                        assertFalse(Files.exists(ready.executionWorkspace().resolve("once")));
                        Files.write(root.resolve("approved-command-before-response.json"),setup.runtime().preparedOperation(pending.preparedCallRef()).bytes());
                        host.commandEnvironment.set("changed-current");
                    } else {
                        var mutation = assertInstanceOf(PreparedWorkspaceView.Mutation.class, publicView.operation());
                        assertEquals(1, mutation.changes().size());
                        assertEquals("hello.txt", mutation.changes().get(0).path());
                        assertEquals("sha256:" + WorkspaceResourceDocuments.digest("before\n".getBytes(StandardCharsets.UTF_8)), mutation.changes().get(0).before().content().orElseThrow().digest());
                        assertEquals("sha256:" + WorkspaceResourceDocuments.digest("after approved\n".getBytes(StandardCharsets.UTF_8)), mutation.changes().get(0).after().content().orElseThrow().digest());
                    }
                    assertEquals("before\n", Files.readString(ready.executionWorkspace().resolve("hello.txt")));
                    assertEquals(0, writeCount(database, host, setup.registered() != null));
                    var wrong = handle.respond(interactionRef, RespondRequest.approve(pending.revision(), "sha256:" + "0".repeat(64)), CommandKey.of("workspace-wrong-digest")).toCompletableFuture().join();
                    var rejected = assertInstanceOf(CommandReply.Rejected.class, wrong);
                    assertEquals("INTERACTION_PREPARED_CALL_MISMATCH", rejected.error().code());
                    stage(root,"05-wrong-digest-rejected",Map.of("code",rejected.error().code(),"writerEntries",Integer.toString(writeCount(database, host, setup.registered() != null))));
                    assertEquals(0, writeCount(database, host, setup.registered() != null));
                    accepted(handle.respond(interactionRef, RespondRequest.approve(pending.revision(), pending.preparedCallRef()), CommandKey.of("workspace-approve-1")).toCompletableFuture().join());
                    stage(root,"06-response-accepted",Map.of("preparedCallRef",pending.preparedCallRef()));
                    if(commandMode()){verifyUnknownCommand(root,database,setup,host,ready,session,turn,pending,handle,http.uri().toString());return;}
                    var completed = await(database, handle, turn, view -> view.progress().state() == TurnView.Progress.State.TERMINAL);
                    assertEquals(TurnView.Termination.Reason.COMPLETED, completed.progress().termination().orElseThrow().reason());
                    stage(root,"07-turn-completed",Map.of("turnId",turn.turnId(),"reason",completed.progress().termination().orElseThrow().reason().name(),"targetContent",Files.readString(ready.executionWorkspace().resolve("hello.txt"))));
                    assertEquals("after approved\n", Files.readString(ready.executionWorkspace().resolve("hello.txt")));
                    assertEquals("before\n", Files.readString(ready.sourceRepositoryRoot().resolve("workspace/hello.txt")));
                    assertEquals(1, writeCount(database, host, setup.registered() != null)); assertEquals(2, fixture.model.calls.get());
                    if (setup.registered() == null) assertEquals(pending.preparedCallRef(), host.dispatched.get().prepared().digest());
                    var finalResponse = handle.turn(turn).toCompletableFuture().join();
                    var effects = handle.effects(EffectCursor.first(finalResponse), PageReadLimits.maximum()).toCompletableFuture().join();
                    assertEquals(1, effects.items().size());
                    var effect = effects.items().get(0);
                    assertEquals(EffectObservation.EffectKnowledge.UNKNOWN, effect.effectKnowledge());
                    assertEquals(EffectObservation.DispatchKnowledge.ACKNOWLEDGED, effect.dispatchKnowledge());
                    assertEquals(1, writeCount(database, host, setup.registered() != null), "Observation must not execute the original writer");
                    var oracle = new TreeMap<String,Object>();
                    oracle.put("scope", "INTEGRATION_TEST_ONLY"); oracle.put("httpAuthority",http.uri().toString());
                    oracle.put("sessionScope",session.scope()); oracle.put("sessionId",session.sessionId()); oracle.put("turnId",turn.turnId());
                    oracle.put("preparedCallRef",pending.preparedCallRef());
                    oracle.putAll(nativeIdentity(database));
                    oracle.put("executionHost",setup.registered()==null?"TEST_HOST":"RegisteredManagedWorkspaceHost");
                    oracle.put("entryCountScope",setup.registered()==null?"HOST_WRITER_ENTRY":"ORIGINAL_NATIVE_TOOL_DISPATCH");
                    oracle.put("writerEntries",Integer.toString(writeCount(database, host, setup.registered() != null))); oracle.put("providerCalls",Integer.toString(fixture.model.calls.get()));
                    oracle.put("resourcePlan","ORIGINAL_REAL_GIT_READY");
                    oracle.put("targetPath",ready.executionWorkspace().resolve("hello.txt").toString());
                    oracle.put("targetContent",Files.readString(ready.executionWorkspace().resolve("hello.txt")));
                    oracle.put("sourceContent",Files.readString(ready.sourceRepositoryRoot().resolve("workspace/hello.txt")));
                    oracle.put("effectKnowledge",effect.effectKnowledge().name());oracle.put("dispatchKnowledge",effect.dispatchKnowledge().name());
                    oracle.put("wrongDigestRejected",true);oracle.put("beforeApprovalWriterEntries","0");
                    Files.write(root.resolve("consumer-oracle.json"),NativeWorkspacePublication.canonical(oracle));
                    System.out.println("NATIVE_WORKSPACE_SUCCESS session=" + session.sessionId() + " turn=" + turn.turnId()
                            + " prepared=" + pending.preparedCallRef() + " writes=" + writeCount(database, host, setup.registered() != null) + " providerCalls=" + fixture.model.calls.get());
                }
            }
        }
    }


    private static Optional<SessionPrincipal> authenticate(String token) {
        return switch (token) {
            case "test" -> Optional.of(new SessionPrincipal(SOURCE.tenantId(), SOURCE.applicationId(), ACTOR,
                    "sha256:" + "a".repeat(64), EnumSet.allOf(SessionPrincipal.Permission.class)));
            case "approver" -> Optional.of(new SessionPrincipal(SOURCE.tenantId(), SOURCE.applicationId(), APPROVER,
                    "sha256:" + "b".repeat(64), EnumSet.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.RESPOND)));
            case "unrelated" -> Optional.of(new SessionPrincipal(SOURCE.tenantId(), SOURCE.applicationId(), UNRELATED,
                    "sha256:" + "c".repeat(64), EnumSet.of(SessionPrincipal.Permission.READ)));
            default -> Optional.empty();
        };
    }

    private static void verifyIndependentApprover(java.net.URI uri, SessionRef session, TurnRef turn,
            InteractionView pending, PreparedWorkspaceView ownerView, AtomicReference<InteractionRef> grant) throws Exception {
        var owner = new SessionClient(uri, () -> "test", ACTOR, Duration.ofSeconds(15));
        var approver = new SessionClient(uri, () -> "approver", APPROVER, Duration.ofSeconds(15));
        var unrelated = new SessionClient(uri, () -> "unrelated", UNRELATED, Duration.ofSeconds(15));
        byte[] display = approver.material(session.scope(), pending.preparedCallViewRef());
        assertArrayEquals(owner.material(session.scope(), pending.preparedCallViewRef()), display,
                "An independent approver must see the exact original public material");
        var view = io.github.ohyusu.longo.protocol.decode.ContentMaterials
                .readPreparedCallView(display, pending.preparedCallViewRef(), display.length).view();
        assertEquals(ownerView, assertInstanceOf(PreparedWorkspaceView.class, view));
        assertEquals(404, assertThrows(SessionClientException.class,
                () -> approver.material("unrelated-scope", pending.preparedCallViewRef())).status());
        assertEquals(404, assertThrows(SessionClientException.class, () -> approver.turn(turn)).status());
        assertEquals(404, assertThrows(SessionClientException.class,
                () -> approver.material(session.scope(), pending.preparedCallRef())).status());
        assertEquals(404, assertThrows(SessionClientException.class,
                () -> unrelated.material(session.scope(), pending.preparedCallViewRef())).status());
        grant.set(null);
        assertEquals(404, assertThrows(SessionClientException.class,
                () -> approver.material(session.scope(), pending.preparedCallViewRef())).status(),
                "A previously read material must not retain a revoked approval grant");
        grant.set(pending.interactionRef());
    }

    private record ConsumerSetup(PostgresManagedWorkspaceRuntime runtime, Fixture fixture,
            NativeWorkspacePublication publication, ManagedReleaseCatalog catalog,
            RegisteredManagedWorkspaceHost registered, ProductResourceStore store,
            AtomicReference<SessionAccess> sessions, AtomicReference<SessionRef> owner) { }

    private static ConsumerSetup setup(Path root, Host fixtureHost, boolean productionHost) throws Exception {
        var sessions = new AtomicReference<SessionAccess>(); var owner = new AtomicReference<SessionRef>();
        var prototypeRuntime = new PostgresManagedWorkspaceRuntime(fixtureHost);
        var prototype = new Fixture(prototypeRuntime);
        var publication = new NativeWorkspacePublication(); publication.prepare(prototype);
        if (!productionHost) {
            fixtureHost.initialize(publication, prototype);
            return new ConsumerSetup(prototypeRuntime, prototype, publication,
                    ManagedReleaseCatalog.of(List.of(publication.rebind(prototype))), null, null, sessions, owner);
        }
        var store = initializeStore(root);
        var measured = MeasuredRuntime.capture(fixtureHost.retention.resolve("content"), "cfa.test.workspace-environment/1", "runtime-environment", List.of());
        byte[] review = NativeWorkspacePublication.canonical(Map.of("scope","INTEGRATION_TEST_ONLY",
                "releaseRef",publication.manifest().digest(),"descriptorRef",measured.descriptor().digest(),
                "purpose","real-native-registered-host-consumer"));
        var reviewBlob = new Blob(fixtureHost.content.put(review), review.length, "application/json");
        var compatibility = new RuntimeCompatibility(publication.manifest().digest(),measured.descriptor().digest(),
                new ActorRef("workspace-test-iam","integration-review",ActorRef.Kind.SERVICE),"registered-native-test",
                Instant.now().truncatedTo(ChronoUnit.MICROS),List.of(reviewBlob));
        RuntimeQualificationReader qualifications = (release, descriptor, original) -> {
            if (!fixtureHost.allowed.get() || !release.equals(compatibility.releaseRef())
                    || !descriptor.equals(compatibility.runtimeDescriptorRef()) || !original.equals(compatibility.digest()))
                throw new IllegalStateException("Original integration qualification unavailable");
            return new RuntimeQualificationReader.QualifiedRuntime(compatibility,Map.of(reviewBlob.digest(),review),1);
        };
        SessionAccess access = (SessionAccess) java.lang.reflect.Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                new Class<?>[]{SessionAccess.class}, (proxy,method,args) -> {
                    try { return method.invoke(Objects.requireNonNull(sessions.get(),"HTTP authority not started"),args); }
                    catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
                });
        EffectDisclosure disclosure = new EffectDisclosure() {
            public String viewRef(TrustedOwner viewer){return "sha256:"+(fixtureHost.allowed.get()?"1":"2").repeat(64);}
            public boolean permits(TrustedOwner viewer,TurnRef turn,PreparedCall call){return false;}
            public boolean permitsOperation(TrustedOwner viewer,TurnRef turn,PreparedOperation operation){
                return fixtureHost.allowed.get()&&viewer.currentAuthority().test(TrustedOwner.Action.READ)
                        &&turn.sessionRef().equals(owner.get())&&turn.equals(operation.source().turnRef());
            }
        };
        var config = new RegisteredManagedWorkspaceHost.Configuration(SOURCE,new SecurityAuthority("workspace-test-iam","workspace-native-test"),
                new ActorRef("workspace-test-iam","native-worker",ActorRef.Kind.SERVICE),store,access,EXECUTION_DOMAIN,
                (session, action)->{if(!fixtureHost.allowed.get()||!session.equals(owner.get()))throw new IllegalStateException("Original workspace access denied");},
                disclosure,fixtureHost.content,measured,qualifications,Duration.ofDays(7));
        var releaseClosure = publication.closure();
        var defaults = publication.schemaContent("session-defaults",NativeWorkspacePublication.canonical(Map.of("schema","cfa.test.workspace-defaults/1","kind","FIXED_TEST_DEFAULTS")),"cfa.test.workspace-defaults/1");
        fixtureHost.content.put(publication.content(defaults.content().digest()));
        var declared = publication.manifest().modelBindings().get("workspace-test-model");
        var credential = publication.manifest().credentialSlots().get(declared.credentialSlot());
        var model = new ResolvedModelBinding("workspace-test-model","in-process:workspace-test-model","integration-test-model","in-process-no-secret",
                declared.credentialSlot(),new CredentialRef("test-credentials","model"),credential.resolverContract().content().digest(),credential.audience());
        var actual = new AtomicReference<Fixture>();
        var registration = new RegisteredManagedWorkspaceHost.Registration(publication.manifest(),releaseClosure,compatibility.digest(),defaults,
                Map.of("workspace-test-model",model),Map.of(),
                commandMode()?Map.of("run_command",target->commandConfiguration(root,fixtureHost.commandEnvironment.get())):Map.of(),
                runtime->{var fixture=new Fixture(runtime);actual.set(fixture);return fixture.deployment;});
        var assembled=RegisteredManagedWorkspaceHost.create(config,List.of(registration));
        return new ConsumerSetup(assembled.runtime(),actual.get(),publication,assembled.catalog(),assembled.host(),store,sessions,owner);
    }
    private static ManagedWorkspaceCommandConfiguration commandConfiguration(Path root,String value){
        return new ManagedWorkspaceCommandConfiguration(CommandRunner.unconfinedHost(),root.resolve("command-home"),root.resolve("command-tmp"),
                true,"none",Duration.ofSeconds(10),Map.of("EXACT",value));
    }
    private static boolean inputBudgetUnchanged(Map<String, Object> facts) {
        return Integer.valueOf(1).equals(facts.get("originalMaxAttempts"))
                && Integer.valueOf(3).equals(facts.get("originalMaxReconcileAttempts"));
    }

    @Test void actualAttemptCountsCannotSubstituteForTheOriginalBudget() {
        var facts = new HashMap<String, Object>(Map.of("dispatchAttempts", 1, "reconcileAttempts", 3,
                "originalMaxAttempts", 1, "originalMaxReconcileAttempts", 3));
        assertTrue(inputBudgetUnchanged(facts));
        facts.put("originalMaxAttempts", 2);
        assertFalse(inputBudgetUnchanged(facts));
        facts.put("originalMaxAttempts", 1);
        facts.put("originalMaxReconcileAttempts", 4);
        assertFalse(inputBudgetUnchanged(facts));
    }

    private static void verifyUnknownCommand(Path root,javax.sql.DataSource database,ConsumerSetup setup,Host host,
            WorkspaceResourcePlan ready,SessionRef session,TurnRef turn,InteractionView pending,SessionHandle handle,String endpoint)throws Exception{
        var prepared=assertInstanceOf(PreparedWorkspaceCommand.class,setup.runtime().preparedOperation(pending.preparedCallRef()));
        var originalBytes=prepared.bytes();
        assertArrayEquals(Files.readAllBytes(root.resolve("approved-command-before-response.json")),originalBytes);
        Map<String,Object> attemptFacts=null;
        long end=System.nanoTime()+Duration.ofSeconds(45).toNanos();
        while(System.nanoTime()<end){
            try (var c = database.getConnection(); var sql = c.prepareStatement(
                    "SELECT run_id,effect_id,status,dispatch_attempts,reconcile_attempts,review_reason,max_attempts,max_reconcile_attempts "
                            + "FROM cf_durable_effect WHERE element_id='tool' AND run_id::text=?")) {
                sql.setString(1, prepared.source().occurrenceRef().runRef().runId());
                try (var rows = sql.executeQuery()) {
                    if (rows.next() && rows.getInt(5) >= 3 && "UNKNOWN".equals(rows.getString(3))
                            && "EFFECT_RECONCILE_ATTEMPTS_EXHAUSTED".equals(rows.getString(6))) {
                        attemptFacts = new TreeMap<>();
                        attemptFacts.put("nativeRunId", rows.getString(1));
                        attemptFacts.put("nativeEffectId", rows.getString(2));
                        attemptFacts.put("nativeStatus", rows.getString(3));
                        attemptFacts.put("dispatchAttempts", rows.getInt(4));
                        attemptFacts.put("reconcileAttempts", rows.getInt(5));
                        attemptFacts.put("reviewReason", rows.getString(6));
                        attemptFacts.put("originalMaxAttempts", rows.getInt(7));
                        attemptFacts.put("originalMaxReconcileAttempts", rows.getInt(8));
                        break;
                    }
                }
            }
            Thread.sleep(100);
        }
        assertNotNull(attemptFacts,"Original command did not reach its reconcile boundary");
        boolean inputBudgetUnchanged = inputBudgetUnchanged(attemptFacts);
        assertTrue(inputBudgetUnchanged, "The native effect must retain the configured dispatch and reconciliation limits");
        assertEquals("UNKNOWN",attemptFacts.get("nativeStatus"));assertEquals(1,attemptFacts.get("dispatchAttempts"));
        assertEquals(3,attemptFacts.get("reconcileAttempts"));assertEquals("EFFECT_RECONCILE_ATTEMPTS_EXHAUSTED",attemptFacts.get("reviewReason"));
        assertEquals("frozen-stdin",Files.readString(ready.executionWorkspace().resolve("once")));
        assertEquals("x",Files.readString(ready.executionWorkspace().resolve("dispatch-count")));
        assertEquals("before\n",Files.readString(ready.executionWorkspace().resolve("hello.txt")));
        assertEquals("before\n",Files.readString(ready.sourceRepositoryRoot().resolve("workspace/hello.txt")));
        assertEquals(1,setup.fixture().model.calls.get());
        var binding=host.resources.resolveRetained(session).toCompletableFuture().join();
        var operation=host.resources.operation(binding,DOMAIN,(String)attemptFacts.get("nativeRunId"),(String)attemptFacts.get("nativeEffectId"),prepared.digest());
        var adapter=new ManagedWorkspaceCommandAdapter(host.resources,"workspace","run_command",new ManagedWorkspaceFileAdapter.Materials(){
            public void retain(String digest,byte[] bytes){throw new AssertionError("Observation cannot prepare materials");}
            public byte[] read(String digest){return host.content.content(digest,RAW);}
        },target->commandConfiguration(root,host.commandEnvironment.get()),Clock.systemUTC(),Duration.ofDays(7),FaultInjector.NONE);
        var spec=adapter.retained(prepared);assertEquals(Map.of("EXACT","frozen"),spec.environment());
        assertArrayEquals("-stdin".getBytes(StandardCharsets.UTF_8),spec.stdin());
        assertAllWorkspacesHeld(operation);
        var original=host.resources.observePrepared(binding,operation,spec.originalCommandDigest()).toCompletableFuture().join();
        assertEquals("FINISHED",original.checkpointState());assertFalse(original.writerSettled());
        assertEquals(ToolResult.Outcome.UNKNOWN,original.result().orElseThrow().outcome());
        assertEquals(original,host.resources.observePrepared(binding,operation,spec.originalCommandDigest()).toCompletableFuture().join());
        var originalCall=new ToolInvocation(RunId.of((String)attemptFacts.get("nativeRunId")),TurnId.of("observation-only"),
                ToolCallId.of(prepared.source().sourceToolCallId()),"run_command",ToolInput.json("{}"),Map.of());
        var repeat=host.resources.executePrepared(binding,operation,originalCall,spec,prepared.expectedWorkspaceDigest(),commandConfiguration(root,"current-must-not-run"),
                new ToolExecutionContext(Instant.now().plusSeconds(30),()->false),()->fail("Existing original may never dispatch again"),Clock.systemUTC(),Duration.ofDays(7),FaultInjector.NONE).toCompletableFuture().join();
        assertEquals(original,repeat);assertEquals("x",Files.readString(ready.executionWorkspace().resolve("dispatch-count")));
        Files.write(root.resolve("original-command-operation.json"),operation.bytes());
        Files.write(root.resolve("original-command-checkpoint.json"),NativeWorkspacePublication.canonical(original.checkpointFields()));
        Files.write(root.resolve("original-command-environment.json"),host.content.content(prepared.command().environment().content().digest(),RAW));
        Files.write(root.resolve("original-command-runner.json"),host.content.content(prepared.command().runner().content().digest(),RAW));
        Files.write(root.resolve("original-command-stdin.bin"),spec.stdin());
        assertAllWorkspacesHeld(operation);
        assertArrayEquals(originalBytes,setup.runtime().preparedOperation(pending.preparedCallRef()).bytes());
        try(var c=database.getConnection();var sql=c.prepareStatement("SELECT count(*),count(DISTINCT input_digest),count(DISTINCT effect_id),count(*) FILTER (WHERE operation='DISPATCH'),count(*) FILTER (WHERE operation='RECONCILE') FROM cf_durable_effect_attempt WHERE element_id='tool' AND run_id::text=? AND effect_id::text=?")){
            sql.setString(1,(String)attemptFacts.get("nativeRunId"));
            sql.setString(2,(String)attemptFacts.get("nativeEffectId"));
            try(var rows=sql.executeQuery()){
            rows.next();assertEquals(4,rows.getInt(1));assertEquals(1,rows.getInt(2));assertEquals(1,rows.getInt(3));assertEquals(1,rows.getInt(4));assertEquals(3,rows.getInt(5));
            attemptFacts.put("attemptsShareOriginalInputDigest",true);
            }
        }
        var current=handle.turn(turn).toCompletableFuture().join();
        var effects=handle.effects(EffectCursor.first(current),PageReadLimits.maximum()).toCompletableFuture().join();assertEquals(1,effects.items().size());
        assertEquals(EffectObservation.EffectKnowledge.UNKNOWN,effects.items().get(0).effectKnowledge());
        var oracle=new TreeMap<String,Object>(attemptFacts);oracle.put("scope","INTEGRATION_TEST_ONLY");oracle.put("workPackage","M1b");
        oracle.put("executionHost","RegisteredManagedWorkspaceHost");oracle.put("httpAuthority",endpoint);oracle.put("sessionScope",session.scope());oracle.put("sessionId",session.sessionId());oracle.put("turnId",turn.turnId());
        oracle.put("preparedCallRef",prepared.digest());oracle.put("preparationEffectId",prepared.source().occurrenceRef().effectId());
        oracle.put("originalPreparedAt",prepared.source().preparedAt().toString());oracle.put("originalExpiresAt",prepared.source().expiresAt().toString());
        oracle.put("requestedTimeout",spec.requestedTimeout().toString());oracle.put("effectiveTimeout",spec.effectiveTimeout().toString());
        oracle.put("frozenEnvironment",spec.environment());oracle.put("currentEnvironment",host.commandEnvironment.get());oracle.put("frozenStdin","-stdin");
        oracle.put("commandOutput",Files.readString(ready.executionWorkspace().resolve("once")));oracle.put("dispatchCountFile",Files.readString(ready.executionWorkspace().resolve("dispatch-count")));
        oracle.put("writerSettled",original.writerSettled());oracle.put("checkpointState",original.checkpointState());oracle.put("allWorkspacesHeld",operation.requiredWorkspaces().stream().map(Path::toString).toList());
        oracle.put("repeatedObservationAndExecuteChangedResult",false);oracle.put("wrongDigestRejected",true);oracle.put("preparedBytesUnchanged",true);oracle.put("providerCalls",setup.fixture().model.calls.get());
        oracle.put("nativeInputBudgetUnchanged",inputBudgetUnchanged);oracle.put("effectKnowledge",effects.items().get(0).effectKnowledge().name());oracle.put("dispatchKnowledge",effects.items().get(0).dispatchKnowledge().name());
        oracle.replaceAll((key,value)->value instanceof Number?value.toString():value);
        Files.write(root.resolve("command-consumer-oracle.json"),NativeWorkspacePublication.canonical(oracle));stage(root,"07-command-unknown-original-retained",oracle);
        System.out.println("NATIVE_COMMAND_UNKNOWN_SUCCESS prepared="+prepared.digest()+" dispatch=1 reconcile=3 fullW="+operation.requiredWorkspaces().size());
    }

    private static void assertAllWorkspacesHeld(WorkspaceOperationIdentity operation)throws Exception{
        for(Path path:operation.requiredWorkspaces()){
            var admission=ProductWorkspaceOccupancy.read(ProductWorkspaceOccupancy.lockPath(path)).orElseThrow();
            assertEquals(operation,WorkspaceOperationIdentity.from(admission));
            var contender=WorkspaceRunLeases.acquire(path,false,Optional.empty());
            if(contender.isPresent())contender.orElseThrow().close();
            assertTrue(contender.isEmpty(),"Original retained W must exclude another run: "+path);
        }
    }
    private static int writeCount(javax.sql.DataSource database,Host host,boolean registered)throws Exception{
        if(!registered)return host.writes.get();
        try(var c=database.getConnection();var sql=c.createStatement();var rows=sql.executeQuery("SELECT coalesce(sum(dispatch_attempts),0) FROM cf_durable_effect WHERE element_id='tool'")){rows.next();return rows.getInt(1);}
    }
    private static Map<String,Object> nativeIdentity(javax.sql.DataSource database)throws Exception{
        var facts=new TreeMap<String,Object>();
        try(var c=database.getConnection();var sql=c.createStatement();var rows=sql.executeQuery("SELECT run_id,effect_id,element_id FROM cf_durable_effect WHERE element_id IN ('tool','admission')")){
            while(rows.next()){facts.put("nativeRunId",rows.getString(1));facts.put(rows.getString(3).equals("tool")?"nativeEffectId":"preparationEffectId",rows.getString(2));}
        }
        return facts;
    }

    private static void stage(Path root,String stage,Map<String,Object> facts)throws IOException{Files.write(root.resolve("stage-"+stage+".json"),NativeWorkspacePublication.canonical(facts));}

    private static void verifyRegistrationRootGuard(javax.sql.DataSource database, SessionRef session, Path root) throws Exception {
        var results = new TreeMap<String,Object>();
        try (var c = database.getConnection(); var sql = c.createStatement()) {
            c.setAutoCommit(false);
            sql.execute("CREATE TEMP TABLE registration_guard_probe (LIKE cfa_durable_session_head) ON COMMIT DROP");
            sql.execute("CREATE CONSTRAINT TRIGGER registration_guard_probe AFTER INSERT ON registration_guard_probe "
                    + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION cfa_execution_registration_root()");
            var changes = new LinkedHashMap<String,String>();
            changes.put("original-current", "{}");
            changes.put("wrong-session", "{\"session_id\":\"another-session\"}");
            changes.put("wrong-scope", "{\"command_scope_ref\":\"another-scope\"}");
            changes.put("wrong-registration-digest", "{\"execution_registration_ref\":\"" + "0".repeat(64) + "\"}");
            changes.put("wrong-requirement-digest", "{\"execution_requirement_ref\":\"" + "0".repeat(64) + "\"}");
            changes.put("alternate-registration-schema", "{}");
            changes.put("unknown-registration-schema", "{}");
            for (var test : changes.entrySet()) {
                var point = c.setSavepoint();
                try {
                    if (test.getKey().endsWith("registration-schema")) {
                        try (var change = c.prepareStatement("UPDATE cfa_durable_material_root SET schema_id=? "
                                + "WHERE scope_ref=? AND owner_kind='SESSION' AND owner_id=? AND schema_id='cfa.execution-registration/1'")) {
                            change.setString(1, test.getKey().equals("alternate-registration-schema")
                                    ? "cfa.execution-registration/2" : "cfa.execution-registration/3");
                            change.setString(2, session.scope()); change.setString(3, session.sessionId());
                            assertEquals(1, change.executeUpdate());
                        }
                    }
                    try (var insert = c.prepareStatement("INSERT INTO registration_guard_probe SELECT (jsonb_populate_record(NULL::registration_guard_probe, "
                            + "to_jsonb(h) || ?::jsonb)).* FROM cfa_durable_session_head h WHERE command_scope_ref=? AND session_id=?")) {
                        insert.setString(1, test.getValue()); insert.setString(2, session.scope()); insert.setString(3, session.sessionId());
                        assertEquals(1, insert.executeUpdate());
                    }
                    sql.execute("SET CONSTRAINTS registration_guard_probe IMMEDIATE");
                    assertEquals("original-current", test.getKey(), "Changed original root must be rejected");
                    results.put(test.getKey(), "ACCEPTED");
                } catch (java.sql.SQLException rejected) {
                    assertNotEquals("original-current", test.getKey());
                    assertTrue(rejected.getMessage().contains("Original execution registration requires its own retained materials"), rejected.toString());
                    results.put(test.getKey(), "REJECTED");
                } finally {
                    c.rollback(point);
                }
            }
            c.rollback();
        }
        assertEquals(7, results.size());
        Files.write(root.resolve("registration-root-oracle.json"), NativeWorkspacePublication.canonical(results));
    }

    private static ProductResourceStore initializeStore(Path root) throws Exception {
        Path source = OwnerPrivateStateFiles.privateDirectory(root.resolve("source"), "test-source");
        Files.createDirectories(source.resolve("workspace")); Files.writeString(source.resolve("workspace/hello.txt"), "before\n");
        git(source, "init", "-b", "main"); git(source, "add", "--all"); git(source, "-c", "user.name=Workspace Test", "-c", "user.email=workspace@example.invalid", "commit", "-m", "original");
        Path data = root.resolve("product-data");
        return ProductResourceStore.initializeFresh(data, source.resolve("workspace"), ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
    }
    WorkspaceResourcePlan realReady(Path root, SessionAccess client, CommandReply.Accepted<CommandReceipt.SessionCreated> created, Host host) throws Exception {
        return realReady(root, client, created, host, initializeStore(root));
    }
    WorkspaceResourcePlan realReady(Path root, SessionAccess client, CommandReply.Accepted<CommandReceipt.SessionCreated> created, Host host, ProductResourceStore originalStore) throws Exception {
        var store = originalStore == null ? initializeStore(root) : originalStore;
        Path source = root.resolve("source"), data = root.resolve("product-data");
        SessionRef session = created.result().sessionRef(); String ownerKey = SessionStorageKey.of(ProductSessionIdentity.alias(session));
        Path target = root.resolve("managed-workspaces").resolve(store.storeId().toString()).resolve(WorkspaceResourceDocuments.digest(source.toString().getBytes(StandardCharsets.UTF_8))).resolve(ownerKey);
        var budget = new WorkspaceResourcePlan.MaterializationBudget(32L<<20, 64L<<20, 10000, 8L<<20, 128L<<20, 30, 10000, 15000, 1000, new BigDecimal("0.01"), 1);
        Path jdk = Path.of(System.getProperty("cfa.worker.jdk"));
        Path workerHome = Path.of(System.getProperty("user.home")).toRealPath();
        var classpath = Arrays.stream(System.getProperty("cfa.worker.classpath",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")))
                .split(File.pathSeparator)).map(Path::of).toList();
        var snapshot = GitResourceWorkerLauncher.inspectSource(jdk, classpath, workerHome, source, source.resolve("workspace"), budget);
        var plan = new WorkspaceResourcePlan(store.storeId(), 1, ProductSessionIdentity.alias(session), ownerKey, UUID.randomUUID(), snapshot.repositoryRoot(), snapshot.gitCommonDirectory(), snapshot.workspaceRelative(), snapshot.baseBranch(), snapshot.baseCommit(), snapshot.dirty(), snapshot.capabilityDigest(), snapshot.checkoutPolicy(), target, target.resolve(".git"), target.resolve("workspace"), "refs/heads/longo/task", budget, Instant.now().truncatedTo(ChronoUnit.MICROS));
        var worker = new GitResourceWorkerLauncher(jdk, classpath, workerHome, data, plan);
        WorkspaceResourceAdmission.CurrentResourceAccess permission = (s,p) -> { if (!host.allowed.get() || !s.equals(session)) throw new IllegalStateException("current workspace permission denied"); };
        var committed = new WorkspaceResourceAdmission(store, client, permission, worker).prepare(created.lookupRef(), session, plan, "");
        var execution = new WorkspaceResourceExecution(store, permission, worker);
        assertReadyOutcome(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED, execution.advance(committed));
        assertReadyOutcome(WorkspaceResourceExecution.Outcome.READY, execution.advance(committed));
        host.resources = new WorkspaceExecutionResources(store, client, EXECUTION_DOMAIN, (s,a) -> { if (!host.allowed.get() || !s.equals(session)) throw new IllegalStateException("workspace permission denied"); });
        host.adapter = new ManagedWorkspaceFileAdapter(host.resources, "workspace", "write_file", new ManagedWorkspaceFileAdapter.Materials() {
            public void retain(String digest, byte[] bytes) { assertEquals(digest, host.content.put(bytes)); }
            public byte[] read(String digest) { return host.content.content(digest, RAW); }
        }, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE);
        return plan;
    }
    static final class TestModel implements AgentModel {
        final AtomicInteger calls = new AtomicInteger();
        public String id() { return "workspace-test-model"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
            calls.incrementAndGet();
            if (request.messages().stream().anyMatch(m -> m.role() == MessageRole.TOOL))
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer-" + context.turnId().value()), "Approved file change completed", List.of())));
            String input = new String(WorkspaceResourceDocuments.encode(commandMode()
                    ?Map.of("argv",List.of("/bin/sh","-c",COMMAND_SCRIPT),"stdin","-stdin","timeoutSeconds",5)
                    :Map.of("path", "hello.txt", "expectedSha256", WorkspaceResourceDocuments.digest("before\n".getBytes(StandardCharsets.UTF_8)), "content", "after approved\n"), 4096), StandardCharsets.UTF_8);
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("proposal-" + context.turnId().value()), "", List.of(new ToolCall(ToolCallId.of("write-" + context.turnId().value()), toolName(), input)))));
        }
    }
    static final class Fixture {
        final TestModel model = new TestModel(); final Agent agent; DurableAgentDeployment deployment;
        Fixture(PostgresManagedWorkspaceRuntime runtime) {
            var tool = Tool.builder(toolName()).description(commandMode()?"Execute one exact approved command":"Apply one exact approved file replacement").effect(EffectKind.WRITE).inputSchema(inputSchema()).outputSchema(OUTPUT_SCHEMA)
                    .synchronous((i,c) -> { throw new AssertionError("No Local write fallback"); }).build();
            agent = Agent.builder().id("workspace-native-test").version("1").instructions(commandMode()?"Propose the exact command, await approval, retain uncertain outcomes":"Propose the exact file change, wait for approval, report original result").model(model).tool(tool).build();
            String implementation = classDigest(Fixture.class);
            var provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var policy = new DurableAgentHostPolicy(Optional.of(c -> CompletableFuture.completedFuture(DurableToolAdmissionDecision.requireApproval("workspace.approval", commandMode()?"Exact command requires approval":"Exact file change requires approval", "approval", Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS)))), Optional.empty(), implementation);
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), implementation,
                    List.of(DurableModelBinding.agentDefault(agent, classDigest(TestModel.class)).withResponseWindow(Duration.ofSeconds(30))),
                    List.of(DurableToolBinding.reconcile(new ResolvedTool(provider, tool), implementation, EffectRecoveryPlan.reconcile(1, 3, Duration.ofSeconds(2), Duration.ofSeconds(30)), runtime, runtime)), policy);
        }
    }
    static final class Host implements ManagedWorkspaceHost {
        final Path retention; final FileRetainedContent content; final AtomicBoolean allowed = new AtomicBoolean(true);
        final AtomicReference<String> commandEnvironment=new AtomicReference<>("frozen");
        final AtomicInteger writes = new AtomicInteger(); final AtomicReference<VerifiedWorkspaceDispatch<PreparedWorkspaceMutation>> dispatched = new AtomicReference<>();
        NativeWorkspacePublication publication; ExecutionRegistration registration; SchemaContent defaults;
        RuntimeEvidence evidence; WorkspaceExecutionResources resources; ManagedWorkspaceFileAdapter adapter;
        Host(Path retention) throws IOException { Files.createDirectories(retention.resolve("content")); Files.createDirectories(retention.resolve("pins")); this.retention = retention; content = FileRetainedContent.open(retention.resolve("content"), retention.resolve("pins")); }
        void initialize(NativeWorkspacePublication publication, Fixture fixture) {
            this.publication = publication; var release = publication.manifest();
            publication.closure().forEach((digest,bytes) -> assertEquals(digest, content.put(bytes)));
            defaults = publication.schemaContent("session-defaults", NativeWorkspacePublication.canonical(Map.of("schema","cfa.test.workspace-defaults/1","kind","FIXED_TEST_DEFAULTS")), "cfa.test.workspace-defaults/1");
            content.put(publication.content(defaults.content().digest()));
            var declared = release.modelBindings().get("workspace-test-model"); var credential = release.credentialSlots().get(declared.credentialSlot());
            var model = new ResolvedModelBinding("workspace-test-model", "in-process:workspace-test-model", "integration-test-model", "in-process-no-secret", declared.credentialSlot(), new CredentialRef("test-credentials", "model"), credential.resolverContract().content().digest(), credential.audience());
            var actualModel = fixture.deployment.models().get(0); var actualTool = fixture.deployment.tools().get(0);
            registration = new ExecutionRegistration(release.digest(), Map.of(), Map.of("workspace-test-model",model), defaults,
                    Map.of("workspace-test-model",new ExecutionRegistration.ModelRoute(actualModel.model().provider(),actualModel.model().modelId(),"sha256:"+actualModel.implementationDigest())),
                    Map.of("write_file",new ExecutionRegistration.WorkspaceRoute("write_file",actualTool.tool().provider(),"sha256:"+actualTool.implementationDigest(),"workspace", WorkspaceToolBinding.Operation.MUTATION, EXECUTION_DOMAIN)));
            registration.validateRelease(release); fixture.deployment = fixture.deployment.withExecutionRegistration(registration); content.put(registration.bytes());
            var measured = MeasuredRuntime.capture(retention.resolve("content"), "cfa.test.workspace-environment/1", "runtime-environment", List.of());
            var descriptor = measured.descriptor();
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            byte[] qualification = NativeWorkspacePublication.canonical(Map.of("scope","INTEGRATION_TEST_ONLY","releaseRef",release.digest(),"descriptorRef",descriptor.digest(),"checks",List.of("actual-JVM-distribution","actual-executable-closure","native-original-effect"),"excludedClaims",List.of("production-qualification","HA","PITR","SIGKILL-recovery")));
            String ref = content.put(qualification);
            var compatibility = new RuntimeCompatibility(release.digest(),descriptor.digest(),executor(),"workspace-integration-review",now,List.of(new Blob(ref,qualification.length,"application/json")));
            var attestation = new RuntimeAttestation(release.digest(),descriptor.digest(),compatibility.digest(),"workspace-native-worker",now);
            content.put(compatibility.bytes());content.put(attestation.bytes()); evidence = new RuntimeEvidence(attestation,compatibility,descriptor);
            MaterialJoins.runtime(attestation,compatibility,descriptor,release);
        }
        public ScopeContext sourceScope(){return SOURCE;}
        public SecurityAuthority securityAuthority(){return new SecurityAuthority("workspace-test-iam","workspace-native-test");}
        public ActorRef executor(){return new ActorRef("workspace-test-iam","native-worker",ActorRef.Kind.SERVICE);}
        public Set<String> releaseRefs(){return Set.of(publication.manifest().digest());}
        public ReleaseManifest publication(String ref){if(!publication.manifest().digest().equals(ref))throw new IllegalArgumentException("unknown release");return publication.manifest();}
        public void requireCurrentPublication(String ref){publication(ref);}
        public SessionBindingResolver.Prepared prepareSession(TrustedOwner owner,ReleaseManifest release,String definition,EffectiveProfile profile){
            try {
            owner.require(TrustedOwner.Action.CREATE_SESSION);var blocks=new LinkedHashMap<String,SessionBindingResolver.Block>();
            for(Blob blob:SessionBindingResolver.Prepared.requiredBlobs(release))blocks.putIfAbsent(blob.digest(),new SessionBindingResolver.Block(RAW,content(blob.digest(),RAW)));
            blocks.put(defaults.content().digest(),new SessionBindingResolver.Block(RAW,content(defaults.content().digest(),RAW)));
            return SessionBindingResolver.Prepared.closed(release,registration,definition,profile,Map.of(),registration.modelBindings(),defaults,List.copyOf(blocks.values()));
            } catch (RuntimeException | Error failure) { failure.printStackTrace(); throw failure; }
        }
        public void verifySessionBinding(SessionBinding frozen,ExecutionRegistration original){assertEquals(registration,original);original.validateSessionBinding(frozen);}
        public RuntimeEvidence materializationRuntime(ReleaseManifest release,DurableStepEvidence step,EffectInvocation actual){return actualRuntime(release.digest(),actual);}
        public RuntimeEvidence dispatchRuntime(PreparedWorkspaceMutation original,EffectInvocation actual){return actualRuntime(original.source().releaseRef(),actual);}
        private RuntimeEvidence actualRuntime(String ref,EffectInvocation actual){
            if(EffectInvocation.current().orElse(null)!=actual||!actual.operation().equals("DISPATCH")||!ref.equals(evidence.attestation().releaseRef())||actual.observedBeginInvocationAcceptedAt().isBefore(evidence.attestation().observedAt()))throw new IllegalStateException("native runtime mismatch");return evidence;
        }
        public WorkspaceTarget prepareWorkspaceTarget(PreparedOperationSource original,String slot){return adapter.prepareTarget(original,slot);}
        public WorkspaceTarget originalWorkspaceTarget(PreparedOperationSource original,String slot){return adapter.originalTarget(original,slot);}
        public PreparedWorkspaceMutation prepareMutation(Preparation original){return adapter.prepare(original);}
        public ToolResult executeMutation(VerifiedWorkspaceDispatch<PreparedWorkspaceMutation> dispatch){writes.incrementAndGet();dispatched.set(dispatch);return adapter.execute(dispatch);}
        public EffectReconcileOutcome<ToolResult> observeMutation(VerifiedWorkspaceReconciliation<PreparedWorkspaceMutation> original){return adapter.observe(original);}
        public String viewRef(TrustedOwner viewer){return "sha256:"+(allowed.get()?"1":"2").repeat(64);}
        public boolean permits(TrustedOwner viewer,TurnRef turn,PreparedCall call){return false;}
        public boolean permitsOperation(TrustedOwner viewer,TurnRef turn,PreparedOperation operation){return allowed.get()&&viewer.currentAuthority().test(TrustedOwner.Action.READ)&&turn.equals(operation.source().turnRef());}
        public byte[] content(String digest,String schema){return content.content(digest,schema);}
        public InputStream openArtifact(String digest){return content.openArtifact(digest);}
        public void retainArtifact(String digest,long length,TurnRef owner){content.retainArtifact(digest,length,owner);}
    }
    private static EffectiveProfile profile(Path root)throws Exception{
        byte[] value=Files.readAllBytes(Path.of(System.getProperty("cfa.workspace.base.profile")));
        var object=new tools.jackson.databind.json.JsonMapper().readValue(value,Map.class);
        ((Map<String,Object>)object.get("execution")).put("transactionDomainRef",DOMAIN);
        byte[] exact=NativeWorkspacePublication.canonical(object);
        var base=ProfileReaderV1.readEffective(NativeWorkspacePublication.canonical(Map.of("value",object,"digest","sha256:"+WorkspaceResourceDocuments.digest(exact))),1_048_576);
        return EffectiveProfile.withWorkspaceOperations(base,8);
    }
    private static String classDigest(Class<?> type){try(var input=type.getResourceAsStream("/"+type.getName().replace('.','/')+".class")){return WorkspaceResourceDocuments.digest(Objects.requireNonNull(input).readAllBytes());}catch(IOException e){throw new IllegalStateException(e);}}
    @SuppressWarnings("unchecked") private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply){
        if(reply instanceof CommandReply.AcceptanceUnconfirmed<?> unconfirmed)throw new AssertionError("Unconfirmed "+unconfirmed.reason()+" "+unconfirmed.errorDeclaration().map(e->e.code()).orElse("no-error"));
        if(reply instanceof CommandReply.Rejected<?> rejected)throw new AssertionError("Rejected "+rejected.error().code());
        return (CommandReply.Accepted<R>)assertInstanceOf(CommandReply.Accepted.class,reply);
    }
    private static TurnView await(javax.sql.DataSource database,SessionHandle handle,TurnRef turn,Predicate<TurnView> condition)throws Exception{
        long end=System.nanoTime()+Duration.ofSeconds(90).toNanos();TurnView last=null;
        while(System.nanoTime()<end){last=handle.turn(turn).toCompletableFuture().join().turn();if(condition.test(last))return last;if(last.progress().state()==TurnView.Progress.State.TERMINAL)throw new AssertionError("Unexpected terminal: "+last.progress().termination().orElseThrow().reason());try(var c=database.getConnection();var q=c.prepareStatement("SELECT fact_envelope FROM cf_durable_journal WHERE fact_type='EFFECT_OUTCOME_UNKNOWN' AND fact_envelope IS NOT NULL ORDER BY occurred_at LIMIT 1");var rows=q.executeQuery()){if(rows.next())throw new AssertionError("Native execution entered UNKNOWN: "+new String(Arrays.copyOfRange(rows.getBytes(1),4,rows.getBytes(1).length),StandardCharsets.UTF_8));}Thread.sleep(100);}
        throw new AssertionError("Native progress timeout: "+(last==null?"none":last.progress().state()));
    }
    private static void assertReadyOutcome(WorkspaceResourceExecution.Outcome expected,WorkspaceResourceExecution.Result actual){assertEquals(expected,actual.outcome(),()->actual.diagnostic().map(Throwable::toString).orElse("no diagnostic"));}
    private static void git(Path root,String...args)throws Exception{
        var command=new ArrayList<String>(List.of("/usr/bin/git","-C",root.toString()));command.addAll(List.of(args));
        var result=FixtureProcesses.run(new ProcessBuilder(command),Duration.ofSeconds(15),1<<20);
        assertEquals(0,result.exitCode(),result.output());
    }
}
