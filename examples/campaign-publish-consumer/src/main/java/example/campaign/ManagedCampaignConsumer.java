package example.campaign;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.admission.*;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.*;
import io.github.ohyusu.longo.service.application.release.*;
import io.github.ohyusu.longo.service.operations.DurableAgentOperations;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.work.ActiveWork;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.lang.reflect.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Independently packaged Managed campaign consumer backed by PostgreSQL.
 * Uses HTTP create/submit/read/respond/cancel and the original owner's Operations gate.
 * Every CLI phase can run in a fresh JVM; no enterprise or production qualification is claimed.
 */
public final class ManagedCampaignConsumer {
    static final String MODEL_ID = "controlled-managed-campaign-v1";
    private static final Duration OBSERVATION_TIMEOUT = Duration.ofSeconds(120);
    private static final DomainKey DOMAIN = DomainKey.of("campaign-fixture", "campaign-publisher");
    private static final ScopeContext SOURCE = new ScopeContext("managed-campaign-host", DOMAIN.tenant(), DOMAIN.application());
    private static final CommandIntentInput.IntentActor ACTOR =
            new CommandIntentInput.IntentActor("campaign-fixture-idp", "reviewer", CommandIntentInput.ActorKind.HUMAN);
    private static final ActorRef HUMAN = new ActorRef(ACTOR.issuerId(), ACTOR.subjectId(), ActorRef.Kind.HUMAN);
    private static final ActorRef EXECUTOR = new ActorRef("campaign-fixture-idp", "campaign-service", ActorRef.Kind.SERVICE);
    private static final String TOKEN = "owned-campaign-fixture-local-token";
    private static final Set<ManagementPrincipal.Permission> OPS = Set.of(ManagementPrincipal.Permission.READ_OPERATIONS,
            ManagementPrincipal.Permission.INSPECT_RECOVERY_PAYLOAD, ManagementPrincipal.Permission.RECONCILE_TOOL_RESULT);
    private static final ManagementPrincipal OPERATOR = new ManagementPrincipal(DOMAIN.tenant(), DOMAIN.application(), ACTOR, OPS);
    private final String phase, scope, campaign, businessKey, input;
    private final Path root, stateFile, outputFile;
    private final Map<String,Object> configuration, state, report = new LinkedHashMap<>();
    private final PGSimpleDataSource database = new PGSimpleDataSource();
    private final AtomicBoolean dispatchEnabled = new AtomicBoolean(true), disclosureEnabled = new AtomicBoolean(true);
    private final AtomicInteger permissionRevision = new AtomicInteger(1), targetConnections = new AtomicInteger();
    private final List<String> audits = new CopyOnWriteArrayList<>();
    private ManagedAgentService activeService;
    private SessionPrincipal activePrincipal;

    private ManagedCampaignConsumer(String phase, Path config, Path stateFile, Path output) throws Exception {
        this.phase = phase; configuration = CampaignConsumer.object(config);
        this.stateFile = stateFile.toAbsolutePath().normalize(); outputFile = output.toAbsolutePath().normalize();
        root = Path.of(text(configuration,"managedRoot")).toAbsolutePath().normalize(); Files.createDirectories(root);
        check(!Files.exists(outputFile) && !outputFile.equals(this.stateFile), "Distinct new phase output required");
        state = Files.exists(this.stateFile) ? CampaignConsumer.object(this.stateFile) : new LinkedHashMap<>();
        scope = text(configuration,"scope"); campaign = text(configuration,"campaignId");
        businessKey = text(configuration,"businessKey"); input = text(configuration,"input");
        check(scope.matches("campaign_[a-z0-9_]+"), "Explicitly owned fixture scope required");
        String url = Objects.requireNonNull(System.getenv("CAMPAIGN_TEST_DB_URL"));
        check(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[1-9][0-9]{0,4}/longo_campaign_[a-z0-9_]+"), "Dedicated owned loopback database required");
        check(java.net.URI.create(url.substring("jdbc:".length())).getPort() <= 65535, "Valid PostgreSQL port required");
        check("campaign_fixture".equals(System.getenv("CAMPAIGN_TEST_DB_USER")), "Dedicated campaign fixture role required");
        database.setURL(url); database.setUser("campaign_fixture");
        database.setPassword(System.getenv().getOrDefault("CAMPAIGN_TEST_DB_PASSWORD",""));
        database.setConnectTimeout(3); database.setSocketTimeout(15);
        report.put("schema","example.managed-campaign-phase/1"); report.put("phase",phase); report.put("pid",ProcessHandle.current().pid());
        report.put("scope","INTEGRATION_TEST_ONLY"); report.put("qualification","INTEGRATION_TEST_ONLY_NOT_PRODUCTION");
        report.put("observationTimeoutMillis",OBSERVATION_TIMEOUT.toMillis());
        report.put("externalProviderRequests",0); report.put("targetAtomicity","ONE_POSTGRES_TRANSACTION");
    }

    /** Arguments: phase, immutable case JSON, persistent state JSON, new phase report JSON. */
    public static void main(String[] args) throws Exception {
        check(args.length==4,"Expected phase, case.json, state.json, phase-report.json");
        var consumer = new ManagedCampaignConsumer(args[0],Path.of(args[1]),Path.of(args[2]),Path.of(args[3]));
        Throwable phaseFailure = null;
        try { consumer.run(); consumer.report.put("passed",true); }
        catch (Throwable failure) { phaseFailure = failure;
            consumer.report.put("passed",false); consumer.report.put("failureType",failure.getClass().getName());
            consumer.report.put("failureMessage",String.valueOf(failure.getMessage())); throw failure; }
        finally {
            try {
                consumer.report.put("originalFixtureState",new LinkedHashMap<>(consumer.state));
                Files.createDirectories(consumer.outputFile.getParent());
                Files.write(consumer.outputFile, CampaignConsumer.JSON.writeValueAsBytes(consumer.report), StandardOpenOption.CREATE_NEW);
            } catch (Throwable reportFailure) {
                if (phaseFailure == null) throw reportFailure;
                if (reportFailure != phaseFailure) phaseFailure.addSuppressed(reportFailure);
            }
        }
    }

    private void run() throws Exception {
        if (phase.equals("init")) { initialize(); return; }
        if (phase.equals("oracle")) { report.put("targetOracle",oracle()); return; }
        boolean initial = phase.equals("prepare");
        boolean write = Set.of("approve","approve-loss","approve-revoked","approve-denied","approve-untyped").contains(phase);
        dispatchEnabled.set(write);
        report.put("currentDispatchPermission",write);
        boolean loss = phase.equals("approve-loss");
        AtomicBoolean receipt = new AtomicBoolean(!loss);
        DataSource targetDatabase = phase.equals("approve-revoked") ? revokeBeforeMutation(database) : database;
        var target = new CampaignTarget(targetDatabase,scope,campaign,businessKey,write,loss);
        var resource = new TargetResource("owned-campaign-postgres",DOMAIN.tenant(),DOMAIN.application(),
                "owned-campaign-target","campaign","CAMPAIGN",campaign);
        var adapter = new ManagedCampaignAdapter(target,resource, () -> new ManagedCampaignAdapter.Permissions(
                permissionRevision.get(),Set.of(HUMAN),Set.of(HUMAN),disclosureEnabled.get()?Set.of(HUMAN):Set.of(),
                Set.of(EXECUTOR),dispatchEnabled.get(),receipt.get()),!phase.equals("approve-untyped"),
                !Set.of("approve-untyped","recover-untyped").contains(phase),() -> {
                    if(phase.equals("recover-query-revoked")) { receipt.set(false);permissionRevision.incrementAndGet(); }
                });
        var factory = new ManagedCampaignFactory(target,adapter,resource,initial);
        OrderedRuntimeArtifacts actual = OrderedRuntimeArtifacts.capture();
        String artifact = actual.artifact(ManagedCampaignConsumer.class).content().digest().substring(7);
        String runtimeArtifact = actual.artifact(ManagedServiceMain.class).content().digest().substring(7);
        byte[] definition = ManagedCampaignFactory.definition(scope,campaign,businessKey,input);
        io.github.ohyusu.longo.service.application.ManagedApplications.Prepared prepared;
        if (initial) {
            prepared = ManagedApplications.prepare(factory,definition);
            prepared.write(root.resolve("bundle"));
        } else {
            prepared = ManagedApplications.load(factory,root.resolve("bundle"));
            check(Arrays.equals(definition,prepared.definitionBytes()),"Original fixed campaign definition required");
        }
        retainBusinessCase(initial);
        var opened = ManagedApplications.open(prepared,factory,credential -> "owned-fixture-only",SOURCE);
        PublishedRelease publication = opened.publication();
        var manifest = ReleaseManifest.read(publication.manifest());
        Path retainedRoot = configuration.containsKey("retainedRoot")
                ? Path.of(text(configuration,"retainedRoot")).toAbsolutePath().normalize() : root;
        Path contentDirectory = Files.createDirectories(retainedRoot.resolve("content"));
        FileRetainedContent retained = FileRetainedContent.open(contentDirectory,Files.createDirectories(retainedRoot.resolve("pins")));
        var environment = manifest.executionArtifacts().platform().environmentContract();
        MeasuredRuntime measured = MeasuredRuntime.capture(contentDirectory,environment.schemaId(),environment.codecId(),List.of());
        var deploymentEvidence = RegisteredManagedExecutionHost.deploymentEvidence(List.of(publication),scope,SOURCE,measured.descriptor(),
                RegisteredManagedExecutionHost.DeploymentMode.CLEAN_DEPLOYMENT,Optional.empty());
        RuntimeCompatibility compatibility = qualification(publication,measured,retained,deploymentEvidence);
        ActorRef reviewer = new ActorRef("integration-test","managed-campaign-reviewer",ActorRef.Kind.SERVICE);
        var qualifications = FileRuntimeQualificationReader.open(root.resolve("qualification-registry.json"),retained,
                Set.of(reviewer),FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
        String ownerBinding = InternalMaterialCodec.encode(Map.of("schema","example.campaign-owner/1","scope",scope,
                "issuer",ACTOR.issuerId(),"subject",ACTOR.subjectId()),4096).digest();
        var principal = new SessionPrincipal(DOMAIN.tenant(),DOMAIN.application(),ACTOR,ownerBinding,Set.of(SessionPrincipal.Permission.READ,SessionPrincipal.Permission.CREATE_SESSION,SessionPrincipal.Permission.SUBMIT,
                            SessionPrincipal.Permission.RESPOND,SessionPrincipal.Permission.CANCEL_TURN));
        ManagedApplicationAccess access = new ManagedApplicationAccess() {
            public Optional<SessionPrincipal> authenticate(String token) { return TOKEN.equals(token)?Optional.of(principal):Optional.empty(); }
            public Optional<SessionPrincipal> currentOwner(CommandIntentInput.IntentActor actor,String originalOwner) {
                return ACTOR.equals(actor)&&ownerBinding.equals(originalOwner)?Optional.of(principal):Optional.empty();
            }
            public boolean permitsRead(SessionPrincipal owner,TargetResource exact) {
                return owner.actor().equals(ACTOR)&&ownerBinding.equals(owner.ownerBindingRef())&&resource.equals(exact);
            }
        };
        var registered = ManagedApplications.businessAssembly(List.of(opened),scope,measured,qualifications,
                Map.of(manifest.digest(),compatibility.digest()),Map.of(manifest.digest(),deploymentEvidence.digest()),
                new SecurityAuthority("campaign-fixture-idp","owned-fixture-policy"),EXECUTOR,retained,access);
        var businessRuntime = (PostgresManagedBusinessRuntime)registered.runtime();
        byte[] key = Files.readAllBytes(root.resolve("fixture-key.bin"));
        var aes = new SecretKeySpec(key,"AES");
        var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("managed-campaign-materials-"+scope,SOURCE),
                new MaterialEnvelope.KeyMaterial("owned-fixture-keys","one",aes),
                new MaterialEnvelope.KeyRing(Map.of(new MaterialEnvelope.KeyIdentity("owned-fixture-keys","one"),aes)));
        var profile = profile(scope,deploymentEvidence.digest());
        var sessionSettings = new SessionContractSettings(profile,manifest.digest(),protection.identity().storageNamespaceRef(),
                16,1024,1024,registered.catalog(),(actor,owner,action) -> actor.equals(ACTOR)&&owner.equals(ownerBinding),
                (actor,interaction,action) -> actor.equals(ACTOR),businessRuntime,Optional.of(protection),
                businessRuntime,businessRuntime);
        var domain = ManagedDomain.of(DOMAIN,scope,database,key,registered.catalog(),runtimeArtifact,
                PostgresDurableAgentApplication.Settings.defaults(),sessionSettings,builder -> builder
                    .shutdownTimeout(Duration.ofSeconds(5))
                    .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(200),"managed-campaign-consumer"))
                    .worker(new DurableProcessEngineConfig.Worker(true,null,Duration.ofSeconds(3),Duration.ofMillis(20),
                            Duration.ofMillis(100),10000,32,1,1,1))
                    .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(50),100)),registered.runtime())
                .withReleaseAdmissionPolicy(Set.of(manifest.digest()));
        if (!initial) {
            check(artifact.equals(text(state,"consumerArtifactDigest")),"Original consumer artifact required");
            check(manifest.digest().equals(text(state,"releaseRef")),"Original Release required");
            check(publication.binding().value().equals(text(state,"bindingDigest")),"Original deployment required");
        }
        state.put("consumerArtifactDigest",artifact); state.put("releaseRef",manifest.digest());
        state.put("bindingDigest",publication.binding().value());
        report.put("releaseRef",manifest.digest());
        report.put("runtimeDescriptorRef",measured.descriptor().digest()); report.put("compatibilityRef",compatibility.digest());
        report.put("qualificationProvider","FileRuntimeQualificationReader.Use.INTEGRATION_TEST");
        report.put("accessProvider","OWNED_LOCAL_CONTROLLED_POLICY_NOT_ENTERPRISE_SSO");
        report.put("deploymentEvidenceRef",deploymentEvidence.digest());
        report.put("effectiveProfileDigest",profile.digest());
        report.put("originalBindingDigest",publication.binding().value());
        report.put("retainedJdkDistributionRef",measured.descriptor().distributionDigest());
        report.put("runtimeEnvironmentRef",measured.descriptor().environment().content().digest());
        report.put("actualJavaVersion",System.getProperty("java.runtime.version"));
        Path profileFile=outputFile.resolveSibling(outputFile.getFileName()+".profile.json");
        Path descriptorFile=outputFile.resolveSibling(outputFile.getFileName()+".runtime-descriptor.json");
        Files.createDirectories(outputFile.getParent());
        Files.write(profileFile,ProfileCodec.encode(profile.value()).bytes(),StandardOpenOption.CREATE_NEW);
        Files.write(descriptorFile,measured.descriptor().bytes(),StandardOpenOption.CREATE_NEW);
        report.put("effectiveProfileFile",profileFile.toString());report.put("runtimeDescriptorFile",descriptorFile.toString());
        ManagedAgentService serviceOwner = null;
        Throwable phaseFailure = null;
        try {
            var service = ManagedAgentService.assemble(List.of(domain),1);
            serviceOwner = service;
            DurableAgentOperations gate = operations(service,registered);
            service.start();
            activeService = service; activePrincipal = principal;
            try (var server = new SessionHttpServer(service,token -> TOKEN.equals(token)?Optional.of(principal):Optional.empty(),
                    new InetSocketAddress("127.0.0.1",0),8,32);
                 var client = AgentClient.open(ClientOptions.of(server.uri(),()->TOKEN,ACTOR.issuerId(),ACTOR.subjectId(),
                         ClientOptions.ActorKind.HUMAN,Duration.ofSeconds(15),4194304,16777216))) {
                switch(phase) {
                    case "prepare" -> prepare(client);
                    case "approve","approve-loss","approve-revoked","approve-denied","approve-untyped" -> approve(client,gate,target,protection);
                    case "recover","recover-cancel","recover-replay" -> recover(client,gate,target);
                    case "cancel" -> cancel(client,gate);
                    case "inspect-unknown" -> inspectUnknown(client,gate);
                    case "recover-untyped","recover-query-revoked" -> refuseIncompleteProof(client,gate,target);
                    default -> throw new IllegalArgumentException("Unsupported Managed phase");
                }
                assertBusinessState();
            }
            service.drain();
        } catch (Throwable failure) {
            phaseFailure = failure;
            throw failure;
        } finally {
            try {
                // Keep the original application open when its workers cannot confirm shutdown.
                if (serviceOwner != null) serviceOwner.close();
                opened.close();
            } catch (Throwable cleanupFailure) {
                if (phaseFailure == null) { phaseFailure = cleanupFailure; throw cleanupFailure; }
                if (cleanupFailure != phaseFailure) phaseFailure.addSuppressed(cleanupFailure);
            } finally {
                try {
                    report.put("modelCalls",factory.modelCalls.get()); report.put("originalReadCalls",factory.readCalls.get()); report.put("targetExecutorEntries",target.executorEntries.get());
                    report.put("adapterDispatchCalls",adapter.dispatchCalls.get()); report.put("adapterReceiptQueries",adapter.receiptQueries.get());
                    report.put("targetMutationCallbacks",target.mutationCallbacks.get());
                    report.put("publicationInsertObservations",target.publicationsCreated.get());
                    report.put("lostCommitAcknowledgements",target.lostCommitAcknowledgements.get());
                    report.put("targetConnections",targetConnections.get()); report.put("audits",List.copyOf(audits));
                    report.put("targetOracle",oracle());
                } catch (Throwable observationFailure) {
                    if (phaseFailure == null) { phaseFailure = observationFailure; throw observationFailure; }
                    if (observationFailure != phaseFailure) phaseFailure.addSuppressed(observationFailure);
                } finally {
                    try {
                        if(state.containsKey("interactionId")) report.put("originalApprovalAdoption",approvalAdoption());
                    } catch (Throwable adoptionFailure) {
                        if (phaseFailure == null) throw adoptionFailure;
                        if (adoptionFailure != phaseFailure) phaseFailure.addSuppressed(adoptionFailure);
                    }
                }
            }
        }
        check(factory.readCalls.get()==(initial?1:0),"Only one original READ per Turn");
        int expectedModels = initial?2:Set.of("approve","approve-revoked","recover").contains(phase)?1:0;
        check(factory.modelCalls.get()==expectedModels,"Only original planned steps and final response may invoke the fixture model");
        saveState();
    }

    private void prepare(AgentClient client) throws Exception {
        check(!state.containsKey("turnId"),"A new case state is required");
        var parent = ParentScopeRef.of(await(client.creationScope()).scope());
        var created = accepted(await(client.createSession(parent,CreateSessionRequest.defaults(),CommandKey.of("campaign-create"))));
        SessionRef sessionRef = ((CommandReceipt.SessionCreated)created.result()).sessionRef();
        try (var session = client.session(sessionRef)) {
            var submitted = accepted(await(session.submit(SubmitRequest.text("Publish the reviewed exact campaign draft"),CommandKey.of("campaign-submit"))));
            TurnRef turn = ((CommandReceipt.TurnAccepted)submitted.result()).turnRef();
            state.put("scopeRef",sessionRef.scope()); state.put("sessionId",sessionRef.sessionId()); state.put("turnId",turn.turnId());
            state.put("submitReceiptDigest",CommandReceiptCodec.encode(submitted).digest());
            InteractionView interaction = waiting(session,turn);
            disclose(session,interaction);
            state.put("interactionId",interaction.interactionRef().interactionId()); state.put("preparedCallRef",interaction.preparedCallRef());
            state.put("runId",originalRun(turn).value());
            check(publications()==0,"Approval preparation must not mutate the target");
            report.put("preparedCallRef",interaction.preparedCallRef()); report.put("publicInteractionState",interaction.state().name());
            report.put("approvalPreparedWithoutMutation",true);
        }
    }

    private void approve(AgentClient client, DurableAgentOperations gate, CampaignTarget target,
            MaterialProtection protection) throws Exception {
        TurnRef turn = turn();
        try (var session = client.session(turn.sessionRef())) {
            InteractionView interaction = await(session.interaction(InteractionRef.of(turn,text(state,"interactionId")))).interaction();
            check(interaction.preparedCallRef().equals(text(state,"preparedCallRef")),"Exact original prepared operation retained");
            disclose(session,interaction);
            // A wrong digest cannot be accepted as approval for this original interaction.
            var wrong = await(session.respond(interaction.interactionRef(),RespondRequest.approve(interaction.revision(),
                    "sha256:"+"0".repeat(64)),CommandKey.of("campaign-wrong-approval")));
            check(wrong instanceof CommandReply.Rejected<?>,"Wrong prepared-operation digest must be rejected");
            report.put("wrongApprovalRejected",true);
            if (phase.equals("approve-denied")) { dispatchEnabled.set(false); permissionRevision.incrementAndGet(); }
            CommandReceipt approval=accepted(await(session.respond(interaction.interactionRef(),RespondRequest.approve(interaction.revision(),
                    interaction.preparedCallRef()),CommandKey.of("campaign-approve"))));
            state.put("approvalReceiptDigest",CommandReceiptCodec.encode(approval).digest());
            report.put("approvalReceiptDigest",state.get("approvalReceiptDigest"));
            if (Set.of("approve-loss","approve-untyped").contains(phase)) {
                ActiveEffect active = review(gate); saveEffect(active);
                check(publications()==expectedPublicationCount() && target.executorEntries.get()==1,"One real target decision must commit before its acknowledgement is unresolved");
                check(target.lostCommitAcknowledgements.get()==(phase.equals("approve-loss")?1:0),
                        "Only the ACK-loss scenario injects transport uncertainty");
                check(await(session.turn(turn)).turn().progress().state()!=TurnView.Progress.State.TERMINAL,"Uncertainty remains visible");
                assertEffect(session,EffectObservation.EffectKnowledge.UNKNOWN,false);
                report.put("committedTargetWithUnresolvedAcknowledgement",true);
                report.put("untypedTargetResultRefused",phase.equals("approve-untyped"));
            } else {
                TurnResponse completed = terminal(session,turn);
                var termination=completed.turn().progress().termination().orElseThrow();
                check(termination.reason()==(phase.equals("approve-denied")?TurnView.Termination.Reason.FAILED
                                :TurnView.Termination.Reason.COMPLETED),
                        "Dispatch denial must stop the Turn; an obtained target decision may complete it");
                report.put("publicTermination",Map.of("reason",termination.reason().name(),
                        "code",termination.code().orElse("ABSENT")));
                if (phase.equals("approve-denied")) {
                    check(target.executorEntries.get()==0 && target.mutationCallbacks.get()==0 && publications()==0,
                            "Current dispatch revocation must prevent all target execution");
                    check(new PostgresBusinessReceipts(database,scope,5).canonicalReceipt(operation()).isEmpty(),
                            "A pre-target rejection cannot fabricate a permanent target receipt");
                    assertEffect(session,EffectObservation.EffectKnowledge.UNKNOWN,false);
                    assertOriginalDispatchDenial(protection);
                    report.put("currentPermissionRevokedBeforeDispatchZeroWrite",true);
                } else readOutputs(session,completed);
                if (phase.equals("approve-denied")) {
                    report.put("businessRejectedBeforeTarget",true);
                } else if (phase.equals("approve-revoked")) {
                    check(!dispatchEnabled.get() && target.mutationCallbacks.get()==0 && publications()==0,
                            "Revocation after precheck and target admission must prevent mutation");
                    report.put("revokedAtMutationBoundary",true);
                } else {
                    boolean rejected=!expectedBusinessDecision().applied();
                    check(publications()==(rejected?0:1) && target.executorEntries.get()==1,"Exactly one original conditional target operation required");
                    report.put("businessRejectedWithCompletedTool",rejected);
                }
            }
            check(CommandReceiptCodec.encode(await(session.command(CommandKey.of("campaign-submit"))).commandView().orElseThrow().receipt())
                    .digest().equals(text(state,"submitReceiptDigest")),"Original command admission remains exact");
        }
    }

    /** Independent protected original tool observation; public payloads do not carry execution metadata. */
    private void assertOriginalDispatchDenial(MaterialProtection protection)throws Exception {
        String namespace=protection.identity().storageNamespaceRef();
        var documents=new EvidenceDocuments(new PostgresDurableEvidenceStore(database,namespace,5,Optional.of(protection)));
        int count=0,matching=0;
        try(Connection c=database.getConnection();var q=c.prepareStatement(
                "SELECT effect_id,request_digest,result_digest FROM cfa_durable_receipt "
                        +"WHERE tenant=? AND run_id=? AND operation='tool' ORDER BY effect_id LIMIT 9")) {
            q.setQueryTimeout(5);q.setString(1,namespace);q.setString(2,runId().value());
            try(var rows=q.executeQuery()) {
                while(rows.next()) {
                    check(++count<=8,"The owned fixture must have a bounded original tool receipt set");
                    String request=rows.getString(2),resultRef=rows.getString(3);
                    var original=documents.read(request,DurableAgentFrame.class);
                    var call=AgentObservationCodec.decodeToolCall(original.currentToolCall());
                    if(!call.toolName().equals(ManagedCampaignFactory.TOOL))continue;
                    var observed=documents.read(resultRef,DurableAgentProcessActions.Observation.class).frame();
                    check(call.input().equals(ToolInput.json(input))
                                    && original.bindingDigest().equals(text(state,"bindingDigest"))
                                    && observed.bindingDigest().equals(original.bindingDigest())
                                    && original.currentToolCall().equals(observed.currentToolCall())
                                    && original.preparedCall(call.id().value()).orElseThrow().equals(text(state,"preparedCallRef")),
                            "The denial must belong to the original final WRITE and approved preparation");
                    ToolResult result=AgentObservationCodec.decodeToolResult(observed.currentToolResult());
                    check(result.outcome()==ToolResult.Outcome.KNOWN_FAILURE
                                    && result.disposition()==ToolResult.Disposition.STOP
                                    && result.errorCode().equals("business.authorization_revoked"),
                            "Current dispatch revocation must be the exact retained terminal Tool failure");
                    check(++matching==1,"Only one original WRITE denial may be selected");
                    report.put("originalDispatchDenial",Map.of("effectId",rows.getString(1),
                            "requestRef","sha256:"+request,"resultRef","sha256:"+resultRef,
                            "preparedCallRef",text(state,"preparedCallRef"),"outcome",result.outcome().name(),
                            "resultAdmission",result.admission().name(),"disposition",result.disposition().name(),
                            "errorCode",result.errorCode()));
                }
            }
        }
        check(matching==1,"The exact original dispatch-denial Tool observation must be retained");
    }

    private void inspectUnknown(AgentClient client, DurableAgentOperations gate) throws Exception {
        try(var session=client.session(turn().sessionRef())) {
            ActiveEffect active=review(gate); saveEffect(active);
            check(publications()==expectedPublicationCount(),"The independently expected committed target state survives a fresh JVM");
            check(await(session.turn(turn())).turn().progress().state()!=TurnView.Progress.State.TERMINAL,"No fabricated completion");
            assertEffect(session,EffectObservation.EffectKnowledge.UNKNOWN,false);
            report.put("originalUnknownPreserved",true);
        }
    }

    private void refuseIncompleteProof(AgentClient client,DurableAgentOperations gate,CampaignTarget target)throws Exception{
        ActiveEffect original=review(gate);saveEffect(original);
        var command=new DurableAgentOperations.ReconcileCommand(runId(),original.effectId(),original.reviewRevision(),
                "Reject unavailable original receipt proof","campaign-incomplete-proof");
        if(phase.equals("recover-untyped")){
            boolean refused=false;
            try{gate.reconcile(OPERATOR,command,OPS::contains);}
            catch(IllegalStateException failure){
                if(!"Original permanent business receipt is required for a Managed result".equals(failure.getMessage()))throw failure;
                refused=true;report.put("untypedManualProofFailure",failure.getMessage());
            }
            check(refused,"An untyped Tool result cannot confirm a Managed business operation");
        }else{
            var result=gate.reconcile(OPERATOR,command,OPS::contains);
            check(!result.resultSubmitted() && result.proofKind()==BusinessProof.Kind.UNVERIFIABLE,
                    "Receipt permission revoked during I/O must prevent confirmation");
            report.put("receiptPermissionRevokedDuringQuery",true);
        }
        try(var session=client.session(turn().sessionRef())){
            check(await(session.turn(turn())).turn().progress().state()!=TurnView.Progress.State.TERMINAL,
                    "Refused proof cannot fabricate original completion");
        }
        check(review(gate).effectId().equals(original.effectId()) && publications()==expectedPublicationCount()
                && target.executorEntries.get()==0 && target.mutationCallbacks.get()==0,
                "Unverifiable original receipt retains review without another write");
    }

    private void recover(AgentClient client, DurableAgentOperations gate, CampaignTarget target) throws Exception {
        boolean cancelled=phase.equals("recover-cancel");
        try(var session=client.session(turn().sessionRef())) {
            if(cancelled) {
                var sealed=await(session.turn(turn())).turn().progress();
                check(sealed.state()==TurnView.Progress.State.TERMINAL
                                && sealed.termination().orElseThrow().reason()==TurnView.Termination.Reason.CANCELLED
                                && terminationFacts(sealed.termination().orElseThrow()).equals(state.get("cancelSessionTermination")),
                        "The original native execution seal must already select the unchanged Session cancellation");
                verifyOriginalCancellation(session);
            }
            if(!phase.equals("recover-replay")) {
                ActiveEffect current=review(gate);
                check(current.effectId().equals(text(state,"effectId")),
                        "The original unresolved Effect must remain current review work before its receipt is queried");
                if(cancelled)check(current.reviewRevision()==number(state,"cancelPostSealReviewRevision")
                                && number(state,"reviewRevision")==number(state,"cancelPostSealReviewRevision"),
                        "The first recovery command must use the original frozen post-seal review revision");
                report.put("originalRecoveryReview",Map.of("effectId",current.effectId(),
                        "previousRevision",number(state,"reviewRevision"),"selectedRevision",current.reviewRevision()));
                saveEffect(current);
            }
            var command=new DurableAgentOperations.ReconcileCommand(runId(),text(state,"effectId"),number(state,"reviewRevision"),
                    "Query the exact retained campaign receipt","campaign-original-recovery");
            var result=gate.reconcile(OPERATOR,command,OPS::contains);
            check(result.resultSubmitted(),"Original permanent receipt must be submitted through the original owner");
            var replay=gate.reconcile(OPERATOR,command,OPS::contains);
            check(replay.resultSubmitted(),"Original operator command replay remains idempotent");
            TurnResponse finalTurn=terminal(session,turn());
            if(cancelled) {
                check(finalTurn.turn().progress().termination().orElseThrow().reason()==TurnView.Termination.Reason.CANCELLED,
                        "Late target knowledge cannot reopen the already cancelled Session Turn");
                check(terminationFacts(finalTurn.turn().progress().termination().orElseThrow())
                                .equals(state.get("cancelSessionTermination")),
                        "Late receipt must retain the original public termination time, code and causal command");
                verifyOriginalCancellation(session);
                report.put("originalNativeCancellationAt",text(state,"cancelNativeCompletedAt"));
                report.put("sessionCancellationSelectedAt",finalTurn.turn().progress().termination().orElseThrow().at().toString());
                report.put("lateReceiptPreservesCancellation",true);
            } else {
                check(finalTurn.turn().progress().termination().orElseThrow().reason()==TurnView.Termination.Reason.COMPLETED,
                        "Original receipt adoption must complete the original Turn");
                readOutputs(session,finalTurn);
            }
            assertEffect(session,expectedEffectKnowledge(),true);
            check(gate.listActiveWork(OPERATOR,ActiveWorkQuery.firstPage(new ProcessRunId(runId().value()),200),OPS::contains)
                    .items().stream().noneMatch(value -> value instanceof ActiveEffect active
                            && active.effectId().equals(text(state,"effectId"))),"Settled original effect must leave ActiveWork");
            check(gate.reconcile(OPERATOR,command,OPS::contains).resultSubmitted(),
                    "Original operation replay remains idempotent after effect removal");
            report.put("settledEffectAbsentBeforeIdempotentReplay",true);
            if(cancelled) {
                var selected=finalTurn.turn().progress().termination().orElseThrow();
                var after=terminal(session,turn()).turn().progress().termination().orElseThrow();
                check(selected.reason()==after.reason() && selected.at().equals(after.at())
                                && selected.code().equals(after.code())
                                && selected.causalCommandRef().equals(after.causalCommandRef()),
                        "Exact receipt replay must preserve the selected Session cancellation and its original timestamp");
                verifyOriginalCancellation(session);
                report.put("cancelledTerminalStableAfterOriginalReplay",true);
            }
            check(publications()==expectedPublicationCount() && target.executorEntries.get()==0 && target.mutationCallbacks.get()==0,
                    "Receipt recovery cannot start another target operation");
            report.put("recoveredOriginalWithoutNewWrite",true);
        }
    }

    private void cancel(AgentClient client, DurableAgentOperations gate) throws Exception {
        ActiveEffect active=review(gate); saveEffect(active);
        try(var session=client.session(turn().sessionRef())) {
            var receipt=accepted(await(session.cancelTurn(turn(),CommandKey.of("campaign-cancel"))));
            state.put("cancelCommandId",receipt.commandRef().commandId());
            state.put("cancelReceiptDigest",CommandReceiptCodec.encode(receipt).digest());
            awaitAppliedCancellation(session);
            var cancelled=terminal(session,turn()).turn().progress().termination().orElseThrow();
            check(cancelled.reason()==TurnView.Termination.Reason.CANCELLED,
                    "The original bounded native seal closes execution without inventing target knowledge");
            state.put("cancelSessionTermination",terminationFacts(cancelled));
            var retained=review(gate);
            check(retained.effectId().equals(active.effectId()),"The original Effect remains current review work after native cancellation");
            check(retained.reviewRevision()>active.reviewRevision(),
                    "The original native seal must advance its retained Effect review revision");
            state.put("cancelPreSealReviewRevision",active.reviewRevision());
            state.put("cancelPostSealReviewRevision",retained.reviewRevision());
            saveEffect(retained);
            report.put("originalEffectRetainedAfterNativeCancellation",Map.of("effectId",retained.effectId(),
                    "preSealRevision",active.reviewRevision(),"postSealRevision",retained.reviewRevision(),
                    "currentActiveWork",true));
            check(publications()==expectedPublicationCount(),"Cancellation cannot change the original committed target decision");
            assertEffect(session,EffectObservation.EffectKnowledge.UNKNOWN,false);
            report.put("cancelledWithUnresolvedBusinessFact",true);
        }
    }

    private static Map<String,Object> terminationFacts(TurnView.Termination termination) {
        Map<String,Object> value=new LinkedHashMap<>();
        value.put("reason",termination.reason().name());value.put("at",termination.at().toString());
        value.put("code",termination.code().map(List::of).orElse(List.of()));
        value.put("causalCommand",termination.causalCommandRef()
                .map(command->Map.of("scope",command.scope(),"commandId",command.commandId())).orElse(Map.of()));
        return Map.copyOf(value);
    }

    private void awaitAppliedCancellation(SessionHandle session)throws Exception {
        long end=System.nanoTime()+OBSERVATION_TIMEOUT.toNanos();
        do {
            var command=await(session.command(CommandKey.of("campaign-cancel"))).commandView().orElseThrow();
            check(CommandReceiptCodec.encode(command.receipt()).digest().equals(text(state,"cancelReceiptDigest")),
                    "Cancellation observation must retain the original command admission");
            var control=command.control().orElseThrow().application();
            var facts=cancellationFacts();
            if(control.state()==ControlObservation.Application.State.APPLIED
                    && "CANCELLED".equals(facts.get("nativeStatus"))) {
                check(control.basis().orElseThrow()==ControlObservation.Application.Basis.CONTROL_AUTHORITY_ACK
                                && "CANCEL_CALL_ACK".equals(facts.get("ackBasis"))
                                && control.evidenceRef().orElseThrow().equals(facts.get("ackEvidenceRef")),
                        "Applied cancellation must join the original native acknowledgement");
                state.put("cancelControlEvidenceRef",control.evidenceRef().orElseThrow());
                state.put("cancelNativeCompletedAt",facts.get("nativeCompletedAt"));
                verifyOriginalCancellation(session);
                return;
            }
            check(control.state()!=ControlObservation.Application.State.NOT_APPLIED,
                    "The original cancellation cannot be rejected in this admitted fixture");
            Thread.sleep(100);
        }while(System.nanoTime()<end);
        throw new AssertionError("Original native cancellation acknowledgement not observed");
    }

    private void verifyOriginalCancellation(SessionHandle session)throws Exception {
        var original=await(session.command(CommandKey.of("campaign-cancel"))).commandView().orElseThrow();
        var control=original.control().orElseThrow().application();
        var facts=cancellationFacts();
        check(CommandReceiptCodec.encode(original.receipt()).digest().equals(text(state,"cancelReceiptDigest"))
                        && original.receipt().commandRef().commandId().equals(text(state,"cancelCommandId"))
                        && control.state()==ControlObservation.Application.State.APPLIED
                        && control.evidenceRef().orElseThrow().equals(text(state,"cancelControlEvidenceRef"))
                        && "APPLIED".equals(facts.get("application")) && "CANCELLED".equals(facts.get("nativeStatus"))
                        && text(state,"cancelNativeCompletedAt").equals(facts.get("nativeCompletedAt")),
                "Original cancellation identity, acknowledgement and native completion must remain fixed");
        report.put("originalCancellation",facts);
    }

    private Map<String,Object> cancellationFacts()throws SQLException {
        try(Connection c=database.getConnection();var q=c.prepareStatement(
                "SELECT t.first_cancel_command_id,c.application,c.ack_basis,c.ack_evidence_ref,c.receipt_digest,"
                        +"c.delivery_run_id,r.status,r.completed_at,r.unresolved_at_seal,t.state "
                        +"FROM cfa_durable_submission t JOIN cfa_durable_command c "
                        +"ON c.scope_id=t.scope_id AND c.command_id=t.first_cancel_command_id "
                        +"JOIN cf_durable_run r ON r.run_id=t.run_id "
                        +"WHERE t.scope_id=? AND t.session_id=? AND t.turn_id=?")) {
            q.setQueryTimeout(5);q.setString(1,scope);q.setString(2,text(state,"sessionId"));q.setString(3,text(state,"turnId"));
            try(var rows=q.executeQuery()) {
                check(rows.next(),"Original cancellation command and Run must be retained");
                check(rows.getString(1).equals(text(state,"cancelCommandId"))
                                && ("sha256:"+rows.getString(5)).equals(text(state,"cancelReceiptDigest")),
                        "The original Turn must remain bound to its first cancellation command");
                var delivery=rows.getObject(6);
                if(delivery!=null)check(delivery.toString().equals(runId().value()),"Cancellation acknowledgement must name the original Run");
                Map<String,Object> result=new LinkedHashMap<>();
                result.put("commandId",rows.getString(1));result.put("application",rows.getString(2));
                result.put("ackBasis",rows.getString(3));
                result.put("ackEvidenceRef",rows.getString(4)==null?null:"sha256:"+rows.getString(4));
                result.put("nativeStatus",rows.getString(7));
                result.put("nativeCompletedAt",rows.getTimestamp(8)==null?null:rows.getTimestamp(8).toInstant().toString());
                result.put("unresolvedAtNativeSeal",rows.getString(9));result.put("sessionSubmissionState",rows.getString(10));
                check(!rows.next(),"One original cancellation target required");
                return result;
            }
        }
    }

    private DurableAgentOperations operations(ManagedAgentService service, RegisteredManagedExecutionHost.Assembly registered) {
        var access=new DurableAgentOperations.AccessPolicy(){
            public boolean mayAccessRun(ManagementPrincipal principal,DomainKey domain,RunId run,ManagementPrincipal.Permission permission){
                if(!domain.equals(DOMAIN)||!principal.sameIdentity(OPERATOR)||!state.containsKey("runId")||!run.value().equals(text(state,"runId")))return false;
                try{return originalRun(turn()).equals(run);}catch(Exception failure){return false;}
            }
            public boolean mayAccessTool(ManagementPrincipal principal,DomainKey domain,DurableAgentRecovery.ToolInspection original,
                    ManagementPrincipal.Permission permission){
                return mayAccessRun(principal,domain,original.invocation().runId(),permission)
                        && original.bindingDigest().equals(registered.publications().get(text(state,"releaseRef")).binding().value())
                        && original.invocation().toolName().equals(ManagedCampaignFactory.TOOL);
            }
        };
        return service.operations(DOMAIN,access,ManagedApplications.businessProofs(registered,Duration.ofSeconds(10)),
                event->audits.add(event.stage().name()));
    }

    private void disclose(SessionHandle session,InteractionView interaction)throws Exception{
        var ref=PublicMaterialRef.of(interaction.preparedCallViewRef(),PublicMaterialRef.Kind.PREPARED_CALL_VIEW);
        PublicContent value=await(session.content(ref,ContentReadOptions.of(65536)));
        check(value instanceof PublicContent.PreparedCall && ((PublicContent.PreparedCall)value).view() instanceof PreparedBusinessView,
                "The public approval must disclose a typed business preparation");
        var business=((PublicContent.PreparedCall)value).view();
        var prepared=(PreparedBusinessView)business;
        check(prepared.finalInput().equals(input) && prepared.businessKey().equals(businessKey)
                && prepared.businessScope().equals(scope)
                && prepared.intentDigest().equals("sha256:"+operation().intentDigest())
                && prepared.target().authorityId().equals(targetResource().targetAuthorityId())
                && prepared.target().tenantId().equals(targetResource().tenantId())
                && prepared.target().applicationId().equals(targetResource().applicationId())
                && prepared.target().accountId().equals(targetResource().accountId())
                && prepared.target().namespace().equals(targetResource().namespace())
                && prepared.target().kind().equals(targetResource().kind())
                && prepared.target().resourceId().equals(campaign),
                "Exact final input, original business identity and full target must be disclosed");
        var raw=activeService.handle(activePrincipal,new SessionEndpoint.Request(SessionEndpoint.Operation.MATERIAL,
                Optional.of(interaction.interactionRef().turnRef().sessionRef().scope()),Optional.empty(),Optional.empty(),Optional.empty(),
                Optional.empty(),Optional.empty(),Optional.empty(),Optional.of(interaction.preparedCallViewRef()),Optional.empty(),Optional.empty()),
                activePrincipal.permissions()::contains);
        check(raw.status()==200 && ("sha256:"+CampaignConsumer.sha(raw.body())).equals(interaction.preparedCallViewRef()),
                "Authorized Interaction material must match the public original digest");
        Path viewFile=outputFile.resolveSibling(outputFile.getFileName()+".public-view.json");
        Files.createDirectories(viewFile.getParent());Files.write(viewFile,raw.body(),StandardOpenOption.CREATE_NEW);
        report.put("publicViewFile",viewFile.toString()); report.put("preparedCallViewRef",interaction.preparedCallViewRef());
        report.put("preparedCallRef",interaction.preparedCallRef());
        report.put("interaction",Map.of("scope",interaction.interactionRef().turnRef().sessionRef().scope(),
                "sessionId",interaction.interactionRef().turnRef().sessionRef().sessionId(),"turnId",interaction.interactionRef().turnRef().turnId(),
                "interactionId",interaction.interactionRef().interactionId(),"revision",Long.toString(interaction.revision())));
        report.put("publicViewSha256",CampaignConsumer.sha(raw.body()));
        var request=Map.of("scope",interaction.interactionRef().turnRef().sessionRef().scope(),
                "sessionId",interaction.interactionRef().turnRef().sessionRef().sessionId(),
                "turnId",interaction.interactionRef().turnRef().turnId(),"interactionId",interaction.interactionRef().interactionId(),
                "expectedRevision",Long.toString(interaction.revision()),"preparedCallRef",interaction.preparedCallRef(),
                "preparedCallViewRef",interaction.preparedCallViewRef());
        Path requestFile=outputFile.resolveSibling(outputFile.getFileName()+".prepared-view-request.json");
        Files.write(requestFile,CampaignConsumer.JSON.writeValueAsBytes(request),StandardOpenOption.CREATE_NEW);
        report.put("preparedViewRequestFile",requestFile.toString());
        disclosureEnabled.set(false);permissionRevision.incrementAndGet();
        boolean denied=false;
        try { await(session.content(ref,ContentReadOptions.of(65536))); }
        catch (ExecutionException failure) {
            if(failure.getCause() instanceof ReadFailure observed){
                report.put("disclosureReadFailure",observed.reason().name());
                observed.errorDeclaration().ifPresent(error->report.put("disclosureError",Map.of("code",error.code(),"phase",error.phase().name())));
            }
            if (!(failure.getCause() instanceof ReadFailure read) || read.reason()!=ReadFailure.Reason.AUTHORITY_ERROR
                    || read.errorDeclaration().isEmpty()
                    || !Set.of("FORBIDDEN","NOT_FOUND","VIEW_CHANGED").contains(read.errorDeclaration().orElseThrow().code())) throw failure;
            report.put("disclosureDenial",read.errorDeclaration().orElseThrow().code()); denied=true;
        }
        finally{disclosureEnabled.set(true);permissionRevision.incrementAndGet();}
        check(denied,"Cached prepared material must recheck current actual-viewer target permission");
        var restored=await(session.content(ref,ContentReadOptions.of(65536)));
        check(restored instanceof PublicContent.PreparedCall
                && ((PublicContent.PreparedCall)restored).view() instanceof PreparedBusinessView restoredBusiness
                && restoredBusiness.finalInput().equals(input)
                && restoredBusiness.businessKey().equals(businessKey),"Restored target READ permission must disclose the same original operation");
        report.put("currentPreparedDisclosureRevocationEnforced",true);
        report.put("currentPreparedDisclosureRestored",true);
    }

    private void readOutputs(SessionHandle session,TurnResponse response)throws Exception{
        var page=await(session.outputs(OutputCursor.first(response),PageReadLimits.maximum()));
        boolean exact=false;
        for(var output:page.items()){
            var content=await(session.content(PublicMaterialRef.from(output),ContentReadOptions.of(65536)));
            if(content instanceof PublicContent.ToolResult result){
                exact |= result.payload().structuredJson().orElse("").equals(receiptText());
                report.put("publicToolReceiptDigest",CampaignConsumer.sha(result.payload().structuredJson().orElse("").getBytes(StandardCharsets.UTF_8)));
            }
        }
        check(exact,"Public history must contain the exact original target receipt");
        assertEffect(session,expectedEffectKnowledge(),true);
    }

    private void assertEffect(SessionHandle session,EffectObservation.EffectKnowledge expected,boolean requiresReceipt)throws Exception{
        Optional<BusinessReceipt> original=targetReceipt();
        long deadline=System.nanoTime()+OBSERVATION_TIMEOUT.toNanos();
        do {
            var response=await(session.turn(turn()));
            var effects=await(session.effects(EffectCursor.first(response),PageReadLimits.maximum()));
            check(effects.nextPageRef().isEmpty(),"Owned campaign fixture must have a bounded single effects page");
            var writes=effects.items().stream().filter(value->value.effectKind()==EffectObservation.EffectKind.WRITE).toList();
            check(writes.size()<=1,"Only one original public WRITE identity is allowed");
            if(writes.size()==1 && writes.get(0).effectKnowledge()==expected){
                var observation=writes.get(0);boolean receiptEvidence=false;
                var sources=new TreeSet<String>();var bases=new TreeSet<String>();
                for(String reference:observation.evidenceRefs()){
                    var content=await(session.content(PublicMaterialRef.of(reference,PublicMaterialRef.Kind.EFFECT_EVIDENCE),
                            ContentReadOptions.of(65536)));
                    check(content instanceof PublicContent.EffectEvidence,"Typed public effect evidence required");
                    var evidence=((PublicContent.EffectEvidence)content).evidence();
                    check(evidence.operationRef().equals(observation.operationRef()),"Public evidence must bind the original scoped operation");
                    sources.addAll(evidence.sourceRefs());bases.add(evidence.basis().name());
                    if(evidence.basis()==EffectEvidence.Basis.TARGET_RECEIPT){
                        check(evidence.sourceRefs().contains(original.orElseThrow().digest()),"Target receipt evidence must retain the exact database receipt digest");
                        check(evidence.effectKnowledge()==expected,"Receipt knowledge must remain independent of handler acknowledgement");
                        receiptEvidence=true;
                    }
                }
                check(receiptEvidence==requiresReceipt,"A public target claim requires the retained original receipt");
                report.put("publicWriteEffect",Map.of("knowledge",expected.name(),
                        "dispatchKnowledge",observation.dispatchKnowledge().name(),"targetReceiptRef",original.map(BusinessReceipt::digest).orElse("ABSENT"),
                        "receiptEvidencePresent",receiptEvidence,"evidenceBases",bases,"evidenceSourceRefs",sources));
                report.put("publicEffectKnowledgeBoundary","EXPLICIT_ORIGINAL_TARGET_RECEIPT; INDEPENDENT_COMMITTED_SQL_ORACLE");
                return;
            }
            Thread.sleep(100);
        }while(System.nanoTime()<deadline);
        throw new AssertionError("Original public WRITE did not reach expected independent effect knowledge: "+expected);
    }

    private ActiveEffect review(DurableAgentOperations gate)throws Exception{
        long end=System.nanoTime()+OBSERVATION_TIMEOUT.toNanos();
        do{
            var page=gate.listActiveWork(OPERATOR,ActiveWorkQuery.firstPage(new ProcessRunId(runId().value()),200),OPS::contains);
            for(var value:page.items())if(value instanceof ActiveEffect effect && effect.reviewRequired()
                    && (!state.containsKey("effectId") || effect.effectId().equals(text(state,"effectId"))))return effect;
            Thread.sleep(100);
        }while(System.nanoTime()<end);
        throw new AssertionError("Original Tool did not reach operator review");
    }
    private InteractionView waiting(SessionHandle session,TurnRef turn)throws Exception{
        long end=System.nanoTime()+OBSERVATION_TIMEOUT.toNanos();
        do{
            var response=await(session.turn(turn));var refs=response.turn().progress().interactionRefs();
            report.put("latestObservedTurn",Map.of("state",response.turn().progress().state().name(),
                    "interactionCount",refs.size(),"observedAt",Instant.now().toString()));
            if(!refs.isEmpty())return await(session.interaction(refs.get(0))).interaction();
            if(response.turn().progress().state()==TurnView.Progress.State.TERMINAL){
                var termination=response.turn().progress().termination().orElseThrow();
                throw new AssertionError("Turn terminated before the original approval: reason="+termination.reason()+"; code="+termination.code());
            }
            Thread.sleep(100);
        }while(System.nanoTime()<end);
        throw new AssertionError("Original approval not observed");
    }
    private TurnResponse terminal(SessionHandle session,TurnRef turn)throws Exception{
        long started=System.nanoTime(), budget=OBSERVATION_TIMEOUT.toNanos();
        int changedCuts=0;
        while(true){
            long remaining=budget-(System.nanoTime()-started);
            if(remaining<=0)throw new java.util.concurrent.TimeoutException("Original Turn observation budget elapsed");
            try{
                TurnResponse result=SessionReads.awaitTerminal(session,turn,Duration.ofNanos(remaining));
                report.put("latestObservedTurn",Map.of("state",result.turn().progress().state().name(),
                        "interactionCount",result.turn().progress().interactionRefs().size(),"observedAt",Instant.now().toString()));
                return result;
            }catch(ExecutionException failure){
                boolean changed=false;
                if(failure.getCause() instanceof ReadFailure observed){
                    report.put("terminalReadFailure",observed.reason().name());
                    observed.errorDeclaration().ifPresent(error->report.put("terminalReadError",
                            Map.of("code",error.code(),"phase",error.phase().name())));
                    changed=observed.reason()==ReadFailure.Reason.AUTHORITY_ERROR
                            && observed.errorDeclaration().filter(error->error.code().equals("VIEW_CHANGED")
                                    && error.phase().name().equals("OBSERVE")).isPresent();
                }
                if(!changed)throw failure;
                // Refresh only this failed read cut, under the original total budget. Never retry a command.
                report.put("observationViewChanges",++changedCuts);
                remaining=budget-(System.nanoTime()-started);
                if(remaining>0)TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(100),remaining));
            }
        }
    }
    private RunId originalRun(TurnRef turn)throws Exception{
        long end=System.nanoTime()+Duration.ofSeconds(15).toNanos();
        do{
            try(Connection c=database.getConnection();var q=c.prepareStatement(
                    "SELECT run_id::text FROM cfa_durable_submission WHERE session_id=? AND turn_id=?")){
                q.setQueryTimeout(5);q.setString(1,turn.sessionRef().sessionId());q.setString(2,turn.turnId());
                try(var rows=q.executeQuery()){if(rows.next()){String value=rows.getString(1);check(!rows.next(),"Unique original Run");
                    if(value!=null)return RunId.of(value);}}
            }
            Thread.sleep(100);
        }while(System.nanoTime()<end);
        throw new AssertionError("Original Session execution identity unavailable");
    }

    private void initialize()throws Exception{
        check(!Files.exists(root.resolve("fixture-key.bin")),"Only a new isolated fixture may be initialized");
        Flyway.configure().dataSource(database).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        for(var item:List.of(Map.entry("cfa_evidence_schema_history","classpath:db/longo/durable"),
                Map.entry("cfa_session_schema_history","classpath:db/longo/session"),
                Map.entry("cfa_business_schema_history","classpath:db/longo-business/postgres")))
            Flyway.configure().dataSource(database).table(item.getKey()).baselineOnMigrate(true).baselineVersion("0")
                    .locations(item.getValue()).load().migrate();
        String ddl;
        try(var stream=ManagedCampaignConsumer.class.getResourceAsStream("/business-schema.sql")){
            ddl=new String(Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8);
        }
        try(Connection c=database.getConnection();var statement=c.createStatement()){statement.setQueryTimeout(5);statement.execute(ddl.replace("CREATE TABLE ","CREATE TABLE IF NOT EXISTS "));}
        String content=text(configuration,"content");
        try(Connection c=database.getConnection();var q=c.prepareStatement(
                "INSERT INTO campaign_draft(scope,campaign_id,revision,state,content_digest,content_text) VALUES(?,?,?,'DRAFT',?,?)")){
            q.setString(1,scope);q.setString(2,campaign);q.setLong(3,number(configuration,"initialRevision"));
            q.setString(4,CampaignConsumer.sha(content.getBytes(StandardCharsets.UTF_8)));q.setString(5,content);q.executeUpdate();
        }
        byte[] key=new byte[32];new SecureRandom().nextBytes(key);
        Files.write(root.resolve("fixture-key.bin"),key,StandardOpenOption.CREATE_NEW);Arrays.fill(key,(byte)0);
        assertBusinessState();
        report.put("initializedOwnedDatabase",true);report.put("targetOracle",oracle());
    }
    private RuntimeCompatibility qualification(PublishedRelease publication,MeasuredRuntime measured,FileRetainedContent content,
            CanonicalMaterial deploymentEvidence)throws Exception{
        Path file=root.resolve("compatibility.json");RuntimeCompatibility result;
        if(Files.exists(file)){
            result=RuntimeCompatibility.read(Files.readAllBytes(file));
            check(result.releaseRef().equals(ReleaseManifest.read(publication.manifest()).digest())
                    && result.runtimeDescriptorRef().equals(measured.descriptor().digest())
                    && result.evidence().stream().anyMatch(blob -> blob.digest().equals(deploymentEvidence.digest())),
                    "Fresh JVM must use original qualified artifact, runtime and deployment");
        }else{
            byte[] evidence=InternalMaterialCodec.encode(Map.of("scope","INTEGRATION_TEST_ONLY","releaseRef",ReleaseManifest.read(publication.manifest()).digest(),
                    "runtimeDescriptorRef",measured.descriptor().digest(),"exclusions",List.of("production-qualification","enterprise-IAM","HA","PITR")),16384).bytes();
            String ref=content.put(evidence);
            check(content.put(deploymentEvidence.bytes()).equals(deploymentEvidence.digest()),"Exact deployment evidence retained");
            result=new RuntimeCompatibility(ReleaseManifest.read(publication.manifest()).digest(),measured.descriptor().digest(),
                    new ActorRef("integration-test","managed-campaign-reviewer",ActorRef.Kind.SERVICE),"integration-test-managed-campaign",
                    Instant.now().truncatedTo(ChronoUnit.MICROS),List.of(new Blob(ref,evidence.length,"application/json"),
                            new Blob(deploymentEvidence.digest(),deploymentEvidence.bytes().length,"application/json")));
            content.put(result.bytes());Files.write(file,result.bytes(),StandardOpenOption.CREATE_NEW);
            Files.write(root.resolve("qualification-registry.json"),InternalMaterialCodec.encode(Map.of("schema",FileRuntimeQualificationReader.SCHEMA,
                    "revision","1","records",List.of(Map.of("compatibilityRef",result.digest(),"status","ACTIVE","scope","INTEGRATION_TEST_ONLY"))),16384).bytes(),
                    StandardOpenOption.CREATE_NEW);
        }
        return result;
    }
    @SuppressWarnings("unchecked") private static EffectiveProfile profile(String executionScope,String deploymentEvidenceRef)throws Exception{
        Map<String,Object> value;
        try(var stream=ManagedCampaignConsumer.class.getResourceAsStream("/managed-read/read-profile.value.json")){
            value=CampaignConsumer.JSON.readValue(Objects.requireNonNull(stream).readAllBytes(),Map.class);
        }
        Map<String,Object> execution=(Map<String,Object>)value.get("execution");
        execution.put("transactionDomainRef",executionScope);execution.put("qualificationRef",deploymentEvidenceRef);
        var encoded=InternalMaterialCodec.encode(value,65536);
        return EffectiveProfile.withBusinessOperations(ProfileReaderV1.readEffective(
                InternalMaterialCodec.encode(Map.of("value",value,"digest",encoded.digest()),65536).bytes(),65536),2);
    }
    private DataSource revokeBeforeMutation(DataSource source){
        return (DataSource)Proxy.newProxyInstance(DataSource.class.getClassLoader(),new Class<?>[]{DataSource.class},(proxy,method,args)->{
            Object result;try{result=method.invoke(source,args);}catch(InvocationTargetException failure){throw failure.getCause();}
            if(result instanceof Connection && targetConnections.incrementAndGet()==2){
                dispatchEnabled.set(false);permissionRevision.incrementAndGet();
            }
            return result;
        });
    }
    /** Pins only the owned fixture oracle inputs; the original Release and database remain authoritative. */
    private void retainBusinessCase(boolean initial){
        var original=Map.of("scope",scope,"campaignId",campaign,"businessKey",businessKey,"input",input,
                "initialRevision",Long.toString(number(configuration,"initialRevision")),
                "content",text(configuration,"content"),
                "expectedOutcome",configuration.containsKey("expectedOutcome")?text(configuration,"expectedOutcome"):"UNSPECIFIED");
        String digest=InternalMaterialCodec.encode(original,65536).digest();
        if(initial)state.put("businessCaseDigest",digest);
        else check(digest.equals(text(state,"businessCaseDigest")),"Original fixed campaign oracle inputs required");
    }

    private record BusinessDecision(boolean applied,String reason,Long actualRevision){
        String outcome(){return applied?"PUBLISHED":"REJECTED";}
        BusinessReceipt.Knowledge knowledge(){
            return applied?BusinessReceipt.Knowledge.APPLIED:BusinessReceipt.Knowledge.NOT_APPLIED;
        }
    }

    /** Independently derives the target decision from the fixed draft and exact original request. */
    private BusinessDecision expectedBusinessDecision(){
        long initialRevision=number(configuration,"initialRevision");
        var request=CampaignConsumer.JSON.readTree(input);
        String originalDigest=CampaignConsumer.sha(text(configuration,"content").getBytes(StandardCharsets.UTF_8));
        BusinessDecision decision;
        if(request.get("expectedRevision").asLong()!=initialRevision)
            decision=new BusinessDecision(false,"STALE_REVISION",initialRevision);
        else if(!request.get("contentDigest").asText().equals(originalDigest))
            decision=new BusinessDecision(false,"CONTENT_DIGEST_CONFLICT",initialRevision);
        else decision=new BusinessDecision(true,"CONDITIONAL_PUBLISH",Math.addExact(initialRevision,1));
        if(configuration.containsKey("expectedOutcome"))
            check(decision.outcome().equals(text(configuration,"expectedOutcome")),
                    "Configured business outcome must match the fixed original draft and input");
        // This explicit fault withdraws permission before any business-state comparison or mutation.
        return phase.equals("approve-revoked")?new BusinessDecision(false,"AUTHORIZATION_REVOKED",null):decision;
    }

    private long expectedPublicationCount(){return expectedBusinessDecision().applied()?1:0;}
    private EffectObservation.EffectKnowledge expectedEffectKnowledge(){
        return expectedBusinessDecision().applied()?EffectObservation.EffectKnowledge.APPLIED:EffectObservation.EffectKnowledge.NOT_APPLIED;
    }

    private void assertBusinessReceipt(BusinessReceipt receipt,BusinessDecision decision,String publicationId){
        check(receipt.knowledge()==decision.knowledge(),
                "Explicit receipt knowledge must agree with the independent committed business state");
        check(receipt.result().outcome()==ToolResult.Outcome.SUCCEEDED
                        && receipt.result().admission().name().equals("NOT_APPLICABLE"),
                "An obtained permanent business decision is a successful original target Tool result");
        var request=CampaignConsumer.JSON.readTree(input);
        Map<String,Object> expected=new LinkedHashMap<>();
        expected.put("outcome",decision.outcome());expected.put("reason",decision.reason());
        expected.put("campaignId",campaign);expected.put("businessKey",businessKey);
        expected.put("contentDigest",request.get("contentDigest").asText());
        expected.put("expectedRevision",request.get("expectedRevision").asLong());
        expected.put("actualRevision",decision.actualRevision());expected.put("publicationId",publicationId);
        var actual=CampaignConsumer.JSON.readTree(receipt.result().structuredJson().orElseThrow());
        check(actual.equals(CampaignConsumer.JSON.readTree(CampaignConsumer.JSON.writeValueAsBytes(expected))),
                "Every original structured business receipt field must match the independent case and committed publication");
        report.put("originalTargetResult",expected);
    }

    /** Expectations come from this case's admitted intent and phase, independently of any receipt/result. */
    private void assertBusinessState()throws Exception{
        BusinessDecision decision=expectedBusinessDecision();
        boolean receiptExpected=!Set.of("init","prepare","approve-denied").contains(phase);
        boolean applied=receiptExpected && decision.applied();
        long initialRevision=number(configuration,"initialRevision");
        String originalContent=text(configuration,"content");
        String originalDigest=CampaignConsumer.sha(originalContent.getBytes(StandardCharsets.UTF_8));
        var request=CampaignConsumer.JSON.readTree(input);
        String publicationId=null;
        try(Connection c=database.getConnection()){
            try(var q=c.prepareStatement("SELECT revision,state,content_digest,content_text FROM campaign_draft WHERE scope=? AND campaign_id=?")){
                q.setQueryTimeout(5);q.setString(1,scope);q.setString(2,campaign);
                try(var rows=q.executeQuery()){
                    check(rows.next(),"The original independent draft row must exist");
                    check(rows.getLong(1)==(applied?Math.addExact(initialRevision,1):initialRevision)
                            && rows.getString(2).equals(applied?"PUBLISHED":"DRAFT")
                            && rows.getString(3).equals(originalDigest)
                            && rows.getString(4).equals(originalContent),
                            "Committed draft state, revision and exact content must match the independent original intent");
                    check(!rows.next(),"One original draft row required");
                }
            }
            try(var q=c.prepareStatement("SELECT business_key,publication_id::text,content_digest,from_revision,published_revision FROM campaign_publication WHERE scope=? AND campaign_id=?")){
                q.setQueryTimeout(5);q.setString(1,scope);q.setString(2,campaign);
                try(var rows=q.executeQuery()){
                    check(rows.next()==applied,"Publication presence must match the independently expected business outcome");
                    if(applied){
                        check(request.get("campaignId").asText().equals(campaign)
                                && request.get("expectedRevision").asLong()==initialRevision
                                && request.get("contentDigest").asText().equals(originalDigest),
                                "Applied target input must name the original draft version and content");
                        check(rows.getString(1).equals(businessKey) && rows.getString(3).equals(originalDigest)
                                && rows.getLong(4)==initialRevision && rows.getLong(5)==Math.addExact(initialRevision,1),
                                "Committed publication key, content and revision transition must match the original request");
                        publicationId=rows.getString(2);UUID.fromString(publicationId);
                        if(state.containsKey("publicationId"))check(publicationId.equals(text(state,"publicationId")),
                                "Recovery must preserve the original committed publication identity");
                        state.put("publicationId",publicationId);
                        check(!rows.next(),"Only one committed publication is permitted");
                    }
                }
            }
        }
        var receipt=targetReceipt();
        check(receipt.isPresent()==receiptExpected,"Only an executed target decision must retain its permanent original receipt");
        if(receiptExpected)assertBusinessReceipt(receipt.orElseThrow(),decision,publicationId);
        report.put("expectedBusinessOutcome",decision.outcome());report.put("expectedBusinessReason",decision.reason());
        report.put("expectedTargetKnowledge",receiptExpected?decision.knowledge().name():"ABSENT");
        report.put("independentBusinessState",Map.of("expectedApplied",applied,
                "expectedRevision",applied?Math.addExact(initialRevision,1):initialRevision,"contentDigest",originalDigest,
                "publicationPresent",applied,"exactDraftAndPublicationVerified",true,
                "receiptPresent",receipt.isPresent(),"receiptSemanticFieldsVerified",receiptExpected));
    }

    private Map<String,Object> oracle()throws SQLException{
        Map<String,Object> result=new LinkedHashMap<>();result.put("publications",publications());
        var operation=operation();
        result.put("businessScope",operation.scope()); result.put("resourceKey",operation.resourceKey());
        result.put("businessKey",operation.businessKey()); result.put("intentDigest",operation.intentDigest());
        var receipt=targetReceipt();
        receipt.ifPresent(original->{result.put("typedReceiptRef",original.digest());
            result.put("targetKnowledge",original.knowledge().name()); result.put("resultDigest",original.resultDigest());});
        result.put("receiptPresent",receipt.isPresent());
        receipt.ifPresent(value->{result.put("receiptDigest",CampaignConsumer.sha(value.result().requireTextOnly().getBytes(StandardCharsets.UTF_8)));
            result.put("receiptOutcome",CampaignConsumer.JSON.readTree(value.result().requireTextOnly()).get("outcome").asText());
            result.put("targetOriginalToolOutcome",value.result().outcome().name());
            result.put("targetOriginalResultAdmission",value.result().admission().name());});
        try(Connection c=database.getConnection();var q=c.prepareStatement(
                "SELECT revision,state,content_digest FROM campaign_draft WHERE scope=? AND campaign_id=?")){
            q.setQueryTimeout(5);q.setString(1,scope);q.setString(2,campaign);try(var rows=q.executeQuery()){
                check(rows.next(),"Independent campaign row required");result.put("revision",rows.getLong(1));result.put("state",rows.getString(2));
                result.put("contentDigest",rows.getString(3));check(!rows.next(),"Unique campaign row required");
            }
        }
        return result;
    }
    private long publications()throws SQLException{
        try(Connection c=database.getConnection();var q=c.prepareStatement("SELECT count(*) FROM campaign_publication WHERE scope=? AND campaign_id=?")){
            q.setQueryTimeout(5);q.setString(1,scope);q.setString(2,campaign);try(var rows=q.executeQuery()){rows.next();return rows.getLong(1);}
        }
    }
    private BusinessOperation operation(){
        return new BusinessOperation(scope,campaign,businessKey,
                BusinessOperation.digest(scope,campaign,businessKey,ManagedCampaignFactory.TOOL,"Json",input));
    }
    private TargetResource targetResource(){
        return new TargetResource("owned-campaign-postgres",DOMAIN.tenant(),DOMAIN.application(),
                "owned-campaign-target","campaign","CAMPAIGN",campaign);
    }
    /** Independent committed rows are the oracle; no callback counters or handler outcomes prove a mutation. */
    private Optional<BusinessReceipt> targetReceipt()throws SQLException{
        try(Connection c=database.getConnection();var q=c.prepareStatement(
                "SELECT resource_key,intent_digest,result_text,receipt_json,receipt_digest FROM cfa_business_receipt WHERE scope=? AND business_key=?")){
            q.setQueryTimeout(5);q.setString(1,scope);q.setString(2,businessKey);
            try(var rows=q.executeQuery()){
                if(!rows.next())return Optional.empty();
                check(campaign.equals(rows.getString(1)) && operation().intentDigest().equals(rows.getString(2)),
                        "Committed receipt must belong to the exact original intent");
                String bytes=rows.getString(4),digest=rows.getString(5),result=rows.getString(3);
                check(!rows.next(),"One canonical target receipt per original business key");
                if(bytes==null)return Optional.empty();
                BusinessReceipt receipt=BusinessReceipt.read(bytes.getBytes(StandardCharsets.UTF_8),"sha256:"+digest);
                check(receipt.operation().equals(operation()) && receipt.resource().equals(targetResource()),
                        "Full target authority and original operation must match the committed receipt");
                check(new String(receipt.resultBytes(),StandardCharsets.UTF_8).equals(result),
                        "Committed Tool payload and target knowledge must share one original transaction");
                if(state.containsKey("targetReceiptRef"))check(receipt.digest().equals(text(state,"targetReceiptRef")),
                        "Fresh JVM query must preserve the exact original receipt bytes");
                state.put("targetReceiptRef",receipt.digest());
                return Optional.of(receipt);
            }
        }
    }
    private String receiptText()throws SQLException{return targetReceipt().orElseThrow().result().requireTextOnly();}
    private Map<String,Object> approvalAdoption()throws SQLException{
        Map<String,Object> result=new LinkedHashMap<>();
        String[] fields={"prepared_call_ref","prepared_call_view_ref","decision_ref","adoption_evidence_ref",
                "native_adoption_evidence_ref","approval_fact_ref","decided_response_command_id","interaction_state","close_basis"};
        try(Connection c=database.getConnection();var q=c.prepareStatement(
                "SELECT "+String.join(",",fields)+" FROM cfa_durable_inbox WHERE scope_id=? AND session_id=? AND turn_id=? AND interaction_id=?")){
            q.setQueryTimeout(5);q.setString(1,scope);q.setString(2,text(state,"sessionId"));
            q.setString(3,text(state,"turnId"));q.setString(4,text(state,"interactionId"));
            try(var rows=q.executeQuery()){
                check(rows.next(),"Original approval row required");
                for(int i=0;i<fields.length;i++) result.put(fields[i],rows.getString(i+1));
                check(!rows.next(),"One original approval row required");
            }
        }
        check(text(state,"preparedCallRef").equals("sha256:"+result.get("prepared_call_ref")),"Original approval preparation join");
        if(state.containsKey("approvalReceiptDigest")){
            check(result.get("native_adoption_evidence_ref")!=null && result.get("approval_fact_ref")!=null,
                    "Accepted approval must retain original native Wait adoption and authorization fact");
            result.put("approvalReceiptDigest",state.get("approvalReceiptDigest"));
        }
        return result;
    }
    private TurnRef turn(){return TurnRef.of(SessionRef.of(text(state,"scopeRef"),text(state,"sessionId")),text(state,"turnId"));}
    private RunId runId(){return RunId.of(text(state,"runId"));}
    private void saveEffect(ActiveEffect effect){state.put("effectId",effect.effectId());state.put("reviewRevision",effect.reviewRevision());}
    private void saveState()throws Exception{
        Files.createDirectories(stateFile.getParent());Path staged=stateFile.resolveSibling(stateFile.getFileName()+".tmp");
        Files.write(staged,CampaignConsumer.JSON.writeValueAsBytes(state));Files.move(staged,stateFile,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
    }
    private static String text(Map<String,Object> value,String name){return CampaignConsumer.text(value,name);}
    private static long number(Map<String,Object> value,String name){return CampaignConsumer.number(value,name);}
    private static void check(boolean condition,String message){CampaignConsumer.check(condition,message);}
    private static <T> T await(CompletionStage<T> value)throws Exception{return value.toCompletableFuture().get(20,TimeUnit.SECONDS);}
    private static CommandReceipt accepted(CommandReply<?> reply){
        if(reply instanceof CommandReply.Accepted<?> accepted)return accepted.receipt();
        if(reply instanceof CommandReply.Rejected<?> rejected)throw new AssertionError("Expected accepted command; rejected code="
                +rejected.error().code()+"; phase="+rejected.error().phase()+"; admission="+rejected.error().admissionKnowledge()
                +"; message="+rejected.error().message().orElse(""));
        throw new AssertionError("Expected accepted command; observed "+reply.getClass().getSimpleName());
    }

}
