package example.research;

import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.durable.session.TurnView;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.management.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.*;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.skill.*;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.json.JsonMapper;

/** Explicit integration-test qualification owner; production approval is never issued here. */
public final class SkillPromotionHost {
    public static final String DOMAIN = "skill-promotion-execution";
    private static final String NAMESPACE = "skill-promotion-materials";
    private static final ScopeContext SCOPE = new ScopeContext("research-source", "research-tenant", "skill-promotion-app");
    private static final IntentActor READER = new IntentActor("research-auth", "reader", ActorKind.HUMAN);
    private static final IntentActor OPERATOR = new IntentActor("research-auth", "operator", ActorKind.HUMAN);
    private static final ActorRef QUALIFIER = new ActorRef("research-qualification", "controlled-integration-owner", ActorRef.Kind.SERVICE);
    private static final String OWNER = InternalMaterialCodec.encode(Map.of("owner", "skill-promotion-reader"), 1024).digest();
    private static final SkillPromotionFactory FACTORY = new SkillPromotionFactory();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private SkillPromotionHost() { }

    /** prepare definition captured-blue captured-green new-assets; serve assets; queue-revoke assets state */
    public static void main(String[] args) {
        try {
            if (args.length == 5 && args[0].equals("prepare")) prepare(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Path.of(args[4]));
            else if (args.length == 2 && args[0].equals("serve")) {
                Owned owned = open(Path.of(args[1]));
                ManagedServiceLaunch launch;
                try {
                    launch = new ManagedServiceLaunch(List.of(owned.domain()), 1, credential -> credential.equals(env("LONGO_SKILL_BUSINESS"))
                            ? Optional.of(new SessionPrincipal(SCOPE.tenantId(), SCOPE.applicationId(), READER, OWNER,
                                    Set.of(SessionPrincipal.Permission.CREATE_SESSION, SessionPrincipal.Permission.SUBMIT, SessionPrincipal.Permission.READ)))
                            : Optional.empty(), new InetSocketAddress("127.0.0.1", 0), 16, 128, owned)
                            .withManagementAuthenticator(credential -> credential.equals(env("LONGO_SKILL_MANAGEMENT"))
                                    ? Optional.of(new ManagementPrincipal(SCOPE.tenantId(), SCOPE.applicationId(), OPERATOR,
                                            managementPermissions())) : Optional.empty());
                } catch (Exception | Error failure) {
                    try { owned.close(); } catch (Exception | Error cleanup) {
                        if (cleanup != failure) failure.addSuppressed(cleanup);
                    }
                    throw failure;
                }
                // The formal service owner now decides when its dependencies may be released.
                ManagedServiceMain.run(launch);
            } else if (args.length == 3 && args[0].equals("queue-revoke")) queued(Path.of(args[1]), Path.of(args[2]));
            else if (args.length == 3 && args[0].equals("inspect-stops")) inspectStops(Path.of(args[1]), Path.of(args[2]));
            else throw new IllegalArgumentException("Invalid reviewed Skill Host command");
        } catch (Exception failure) {
            System.err.println("Reviewed Skill integration Host failed: " + failure.getClass().getSimpleName());
            Throwable value = failure;
            for (int depth = 0; value != null && depth < 8; depth++, value = value.getCause()) {
                int shown = 0;
                for (var frame : value.getStackTrace()) if ((frame.getClassName().startsWith("io.github.ohyusu.longo.") || frame.getClassName().startsWith("com.alibaba.compileflow.") || frame.getClassName().startsWith("example.research.")) && shown++ < 6) {
                    System.err.println("Failure location " + frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber());
                }
            }
            System.exit(1);
        }
    }
    private static void prepare(Path definitionFile, Path blue, Path green, Path assets) throws Exception {
        Files.createDirectory(assets); Files.createDirectory(assets.resolve("content")); Files.createDirectory(assets.resolve("pins"));
        byte[] definition = SkillPromotionMaterials.bounded(definitionFile, ResearchSpec.MAX_BYTES);
        ResearchSpec.read(definition);
        Map<String, String> empty;
        try (var database = database(); var connection = database.getConnection()) {
            empty = new TreeMap<>();
            for (String table : List.of("cf_durable_run", "cfa_durable_session_head", "cfa_durable_submission", "cfa_release_admission_policy_fact")) {
                try (var statement = connection.prepareStatement("SELECT count(*) FROM " + table); var rows = statement.executeQuery()) {
                    require(rows.next() && rows.getLong(1) == 0, "CLEAN_SOURCE_REQUIRED"); empty.put(table, "0");
                }
            }
        }
        var sourceCheck = sourceCheck(empty);
        var retained = FileRetainedContent.open(assets.resolve("content"), assets.resolve("pins")); retained.put(sourceCheck.bytes());
        MeasuredRuntime actual = measure(assets);
        OrderedRuntimeArtifacts artifacts = OrderedRuntimeArtifacts.capture();
        var policy = new SkillReview.Policy("controlled-skill-review", "1", Set.of(SkillReview.Check.MANIFEST_LINT, SkillReview.Check.CONTENT_SCAN),
                Set.of(OPERATOR), Duration.ofHours(2));
        var policyMaterial = SkillReviewCodec.policy(policy); retained.put(policyMaterial.bytes());
        var releases = new LinkedHashMap<String, String>(); var compatibility = new TreeMap<String, String>(); var deployment = new TreeMap<String, String>();
        var openedPublications = new ArrayList<ManagedApplications.Opened>();
        var reviewMaterials = new HashMap<String, CanonicalMaterial>(); var checkMaterials = new HashMap<String, CanonicalMaterial>();
        CanonicalMaterial topology;
        try {
        for (var entry : Map.of("r1", blue, "r2", green).entrySet()) {
            SkillSnapshot snapshot = SkillPromotionMaterials.read(entry.getValue());
            require(snapshot.revisions().size() == 1 && snapshot.activeNames().equals(Set.of("retention-style")), "EXACT_CONTROLLED_PACKAGE");
            // These checks are bounded fixture checks, not malware scanning or online model evaluation.
            for (var file : snapshot.files("retention-style")) require(file.path().equals("SKILL.md") || file.path().equals("references/policy.txt"), "CONTROLLED_CONTENT_FILES_ONLY");
            var check = InternalMaterialCodec.encode(Map.of("schema", "cfa.skill-fixture-review-checks/1", "snapshotRef", snapshot.manifest().digest(),
                    "checks", List.of("PUBLIC_SNAPSHOT_CANONICAL_AND_LOADER_VALIDATION", "EXACT_DECLARED_NONEXECUTABLE_FILE_SET"),
                    "scope", "CONTROLLED_FIXTURE_ONLY_NO_HUMAN_OR_MODEL_QUALITY_CLAIM"), 8192);
            retained.put(check.bytes());
            Instant at = Instant.now().truncatedTo(ChronoUnit.MICROS);
            var evidence = new SkillReview.EvidenceRef(check.digest(), check.bytes().length, "application/json");
            var subject = new SkillReview.Subject(snapshot.manifest().digest(), policyMaterial.digest(),
                    artifacts.artifact(SkillLoader.class).content().digest(), SkillLoader.class.getName(), SkillPublicationInputs.LOADER_ABI,
                    actual.descriptor().digest());
            var review = new SkillReview("controlled-" + entry.getKey(), subject, OPERATOR, at, at, at.plus(Duration.ofHours(2)),
                    List.of(new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT, SkillReview.Verdict.PASS, List.of(evidence)),
                            new SkillReview.Finding(SkillReview.Check.CONTENT_SCAN, SkillReview.Verdict.PASS, List.of(evidence))));
            var reviewMaterial = SkillReviewCodec.review(review); retained.put(reviewMaterial.bytes());
            var inputs = new SkillPublicationInputs(snapshot, policy, review, Map.of(check.digest(), check.bytes()));
            var prepared = ManagedApplications.prepare(FACTORY, definition, inputs); prepared.write(assets.resolve(entry.getKey()));
            releases.put(entry.getKey(), prepared.releaseRef());
            openedPublications.add(ManagedApplications.open(prepared, FACTORY, credentials(definition), SCOPE));
            reviewMaterials.put(prepared.releaseRef(), reviewMaterial); checkMaterials.put(prepared.releaseRef(), check);
        }
        topology = RegisteredManagedExecutionHost.deploymentEvidence(openedPublications.stream().map(ManagedApplications.Opened::publication).toList(), DOMAIN, SCOPE,
                RegisteredManagedExecutionHost.DeploymentMode.CLEAN_DEPLOYMENT, Optional.empty()); retained.put(topology.bytes());
        for (var entry : releases.entrySet()) {
            String release = entry.getValue();
            var original = new RuntimeCompatibility(release, actual.descriptor().digest(), QUALIFIER,
                    "controlled-original-" + entry.getKey(), Instant.now().truncatedTo(ChronoUnit.MICROS),
                    List.of(blob(topology), blob(reviewMaterials.get(release)), blob(policyMaterial), blob(sourceCheck), blob(checkMaterials.get(release))));
            retained.put(original.bytes()); compatibility.put(release, original.digest()); deployment.put(release, topology.digest());
        }
        } finally {
            Exception first = null;
            for (int i = openedPublications.size() - 1; i >= 0; i--) try { openedPublications.get(i).close(); }
            catch (Exception failure) { if (first == null) first = failure; else first.addSuppressed(failure); }
            if (first != null) throw first;
        }
        save(assets, "profile.json", ProfileCodec.encode(profile(topology.digest()).value()).bytes());
        save(assets, "publications.json", InternalMaterialCodec.encode(Map.of("schema", "cfa.skill-fixture-publications/1", "releases", releases,
                "compatibilityRefs", compatibility, "deploymentEvidenceRefs", deployment, "runtimeDescriptorRef", actual.descriptor().digest(),
                "profileQualificationRef", topology.digest()), 32768).bytes());
        save(assets, "qualification-registry.json", InternalMaterialCodec.encode(Map.of("schema", FileRuntimeQualificationReader.SCHEMA, "revision", "1",
                "records", compatibility.values().stream().map(ref -> Map.of("compatibilityRef", ref, "status", "ACTIVE", "scope", "INTEGRATION_TEST_ONLY")).toList()), 32768).bytes());
        System.out.println(new String(InternalMaterialCodec.encode(Map.of("prepared", true, "releases", releases, "qualificationScope", "INTEGRATION_TEST_ONLY"), 4096).bytes(), StandardCharsets.UTF_8));
    }
    private static MeasuredRuntime measure(Path assets) {
        return MeasuredRuntime.capture(assets.resolve("content"), "cfa.managed-read.environment/v1", "environment", List.of());
    }
    private static Set<ManagementPrincipal.Permission> managementPermissions() {
        String mode = System.getenv("LONGO_SKILL_MANAGEMENT_MODE");
        if ("DENIED".equals(mode)) return Set.of();
        if ("UPDATE_ONLY".equals(mode)) return Set.of(ManagementPrincipal.Permission.READ_OPERATIONS,
                ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY);
        require(mode == null || mode.equals("FULL"), "EXPLICIT_MANAGEMENT_MODE");
        return Set.of(ManagementPrincipal.Permission.READ_OPERATIONS, ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY,
                ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION);
    }
    @SuppressWarnings("unchecked") private static EffectiveProfile profile(String qualification) throws Exception {
        Map<String, Object> value;
        try (var input = SkillPromotionHost.class.getResourceAsStream("/managed-read/read-profile.value.json")) {
            require(input != null, "ORIGINAL_READ_PROFILE_TEMPLATE"); value = JSON.readValue(input.readAllBytes(), Map.class);
        }
        var execution = (Map<String, Object>) value.get("execution"); execution.put("transactionDomainRef", DOMAIN); execution.put("qualificationRef", qualification);
        var material = InternalMaterialCodec.encode(value, 65536);
        EffectiveProfile base = ProfileReaderV1.readEffective(InternalMaterialCodec.encode(Map.of("value", value, "digest", material.digest()), 65536).bytes(), 65536);
        return EffectiveProfile.withReviewedSkills(EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(base, 16), 2));
    }
    @SuppressWarnings("unchecked") private static Owned open(Path assets) throws Exception {
        var metadata = JSON.readTree(SkillPromotionMaterials.bounded(assets.resolve("publications.json"), 32768));
        require(metadata.get("schema").stringValue().equals("cfa.skill-fixture-publications/1"), "ORIGINAL_PUBLICATION_SET");
        MeasuredRuntime actual = measure(assets); require(actual.descriptor().digest().equals(metadata.get("runtimeDescriptorRef").stringValue()), "ACTUAL_RUNTIME_CHANGED");
        var compatibility = JSON.convertValue(metadata.get("compatibilityRefs"), Map.class);
        var deployment = JSON.convertValue(metadata.get("deploymentEvidenceRefs"), Map.class);
        String r1 = metadata.get("releases").get("r1").stringValue(), r2 = metadata.get("releases").get("r2").stringValue();
        var retained = FileRetainedContent.open(assets.resolve("content"), assets.resolve("pins"));
        var qualification = FileRuntimeQualificationReader.open(assets.resolve("qualification-registry.json"), retained, Set.of(QUALIFIER), FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
        List<ManagedApplications.Opened> opened = new ArrayList<>(); HikariDataSource database = null;
        try {
            var grants = new HashSet<EffectDisclosure.OwnerReadGrant>(); var publications = new ArrayList<PublishedRelease>();
            for (String name : List.of("r1", "r2")) {
                var prepared = ManagedApplications.load(FACTORY, assets.resolve(name));
                require(prepared.releaseRef().equals(name.equals("r1") ? r1 : r2), "ORIGINAL_RELEASE_IDENTITY");
                var current = ManagedApplications.open(prepared, FACTORY, credentials(prepared.definitionBytes()), SCOPE);
                opened.add(current); publications.add(current.publication()); grants.addAll(current.ownerReadGrants());
            }
            var registered = RegisteredManagedExecutionHost.createReviewed(publications, DOMAIN, SCOPE, actual, qualification, compatibility, deployment);
            var protection = protection();
            var settings = new SessionContractSettings(profile(metadata.get("profileQualificationRef").stringValue()), r1, NAMESPACE, 4, 16, 16,
                    registered.catalog(), (actor, owner, action) -> actor.equals(READER), InteractionAuthorization.DENY,
                    InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection), EffectDisclosure.ownerAuthorizedReads(grants), registered.runtime());
            database = database();
            return new Owned(database, opened, registered, settings, r1, r2,
                    OrderedRuntimeArtifacts.capture().artifact(ManagedServiceMain.class).content().digest().substring(7));
        } catch (Exception | Error failure) {
            for (int i = opened.size() - 1; i >= 0; i--) try { opened.get(i).close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            if (database != null) database.close(); throw failure;
        }
    }
    private static void queued(Path assets, Path state) throws Exception {
        Owned owned = open(assets);
        PostgresDurableAgentApplication application;
        try {
            application = owned.application();
        } catch (Exception | Error failure) {
            try { owned.close(); } catch (Exception | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        // A failed application close retains its dependencies; try-with-resources preserves the original failure.
        try (AutoCloseable cleanup = () -> { application.close(); owned.close(); }) {
            require(!application.isRunning(), "ORIGINAL_WORKERS_MUST_BE_STOPPED");
            var create = CommandReceiptReader.read(SkillPromotionMaterials.bounded(state.resolve("create-normal-2.receipt.json"), CommandReceiptCodec.MAX_BYTES));
            SessionRef session = ((CommandReceipt.SessionCreated) create.result()).sessionRef();
            var owner = new TrustedOwner(READER, OWNER, ignored -> true);
            var input = new CommandIntentInput.Submit(session, READER,
                    new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(List.of(MessageContent.text(
                            "Read the retention source and apply the active release skill. [skill-promotion:queued]")), Optional.empty()),
                            Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
            var receipt = application.sessionAuthority().command(owner, "skill-promotion-queued",
                    StrictJsonReader.read(CommandIntentCodec.encodeRequest(input).bytes(), 262_144), new CommandReadContext.Submit(session, READER, Optional.empty()));
            save(state, "queued.receipt.json", CommandReceiptCodec.encode(receipt).bytes());
            var before = application.releaseExecutionEligibility(owned.r2, () -> true);
            var request = new ReleaseExecutionRevocationRequest(before.executionRevision(), owned.r2);
            save(state, "revoke-r2.request.json", ManagementCodec.revocationRequest(request).bytes());
            byte[] policy = ManagementCodec.policy(application.releaseAdmissionPolicy(() -> true)).bytes();
            var revoke = application.revokeReleaseExecution(OPERATOR, "skill-promotion-revoke-r2", request, () -> true);
            save(state, "revoke-r2.management.json", ManagementCodec.receipt(revoke).bytes());
            require(Arrays.equals(policy, ManagementCodec.policy(application.releaseAdmissionPolicy(() -> true)).bytes()), "REVOKE_CHANGED_PUBLICATION_FACET");
            var turn = ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
            application.start(); long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            TurnView stopped;
            while (true) {
                stopped = application.sessionAuthority().turn(owner, turn);
                if (stopped.state() == TurnView.State.TERMINAL) break;
                require(System.nanoTime() < deadline, "ORIGINAL_QUEUED_TURN_DID_NOT_STOP"); Thread.sleep(100);
            }
            var result = stopped.result().orElseThrow();
            require(result.termination() == RunTermination.REJECTED && result.terminalFailure().orElseThrow().reasonCode().equals("release.execution-revoked"), "EXACT_QUEUED_REVOCATION_REASON");
            save(state, "queued-source-result.json", InternalMaterialCodec.encode(Map.of("runId", stopped.binding().orElseThrow().executionId(),
                    "termination", result.termination().name(), "reasonCode", result.terminalFailure().orElseThrow().reasonCode(),
                    "releaseRef", owned.r2, "transport", "DIRECT_PUBLIC_JAVA_AUTHORITY"), 8192).bytes());
            application.stop(); require(!application.isRunning(), "OWNED_WORKERS_EXIT_UNCONFIRMED");
        }
    }
    private static ManagedApplicationFactory.Credentials credentials(byte[] definition) {
        var model = ResearchSpec.read(definition).model();
        var expected = new ManagedApplicationFactory.Credential(model.credentialAuthorityId(), model.credentialLogicalId());
        return ref -> { require(ref.equals(expected), "UNDECLARED_PROVIDER_CREDENTIAL"); return env("LONGO_SKILL_PROVIDER"); };
    }
    /** Reads only original immutable facts; no workers, command writes, qualification refresh or response replay. */
    private static void inspectStops(Path assets, Path state) throws Exception {
        Owned owned = open(assets);
        PostgresDurableAgentApplication application;
        try {
            application = owned.application();
        } catch (Exception | Error failure) {
            try { owned.close(); } catch (Exception | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        // A failed application close retains its dependencies; try-with-resources preserves the original failure.
        try (AutoCloseable cleanup = () -> { application.close(); owned.close(); }) {
            require(!application.isRunning(), "STOP_INSPECTION_MUST_NOT_START_WORKERS");
            var owner = new TrustedOwner(READER, OWNER, ignored -> true);
            var documents = new EvidenceDocuments(new PostgresDurableEvidenceStore(owned.source, NAMESPACE, 3, owned.settings.materialProtection()));
            List<Map<String, Object>> facts = new ArrayList<>();
            for (String name : List.of("queued", "late-tool", "late-final")) {
                var receipt = CommandReceiptReader.read(SkillPromotionMaterials.bounded(state.resolve(name + ".receipt.json"), CommandReceiptCodec.MAX_BYTES));
                var turn = ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
                var retained = application.sessionAuthority().turn(owner, turn);
                require(retained.state() == TurnView.State.TERMINAL, "ORIGINAL_STOP_TERMINAL");
                var result = retained.result().orElseThrow(); String run = retained.binding().orElseThrow().executionId();
                require(result.runId().value().equals(run) && result.termination() == RunTermination.REJECTED
                        && result.terminalFailure().orElseThrow().reasonCode().equals("release.execution-revoked")
                        && result.text().isEmpty(), "EXACT_ORIGINAL_STOP_REASON_AND_RUN");
                Map<String, Object> fact = new TreeMap<>();
                fact.put("name", name); fact.put("sessionId", turn.sessionRef().sessionId()); fact.put("turnId", turn.turnId());
                fact.put("runId", run); fact.put("termination", result.termination().name());
                fact.put("reasonCode", result.terminalFailure().orElseThrow().reasonCode());
                try (var connection = owned.source.getConnection()) {
                    connection.setReadOnly(true); connection.setAutoCommit(false);
                    try (var query = connection.prepareStatement("SELECT effect_id,request_digest,result_digest,adoption_ref FROM cfa_durable_receipt "
                            + "WHERE tenant=? AND run_id=? AND operation='provider:result' ORDER BY effect_id LIMIT 2")) {
                        query.setQueryTimeout(3); query.setString(1, NAMESPACE); query.setString(2, run);
                        try (var rows = query.executeQuery()) {
                            if (name.equals("queued")) { require(!rows.next(), "QUEUED_STOP_HAS_NO_PROVIDER_RESULT"); fact.put("providerResults", "0"); }
                            else {
                                require(rows.next(), "ORIGINAL_PROVIDER_RESULT_REQUIRED");
                                String effect = rows.getString(1), input = rows.getString(2), selected = rows.getString(3), adoption = rows.getString(4);
                                require(adoption != null && !rows.next(), "ONE_ORIGINAL_PROVIDER_RESULT_AND_PROOF");
                                byte[] proofBytes = PostgresMaterialStorage.read(connection, NAMESPACE, owned.settings.materialProtection(), adoption,
                                        "cfa.release-result-adoption/1", 3);
                                var proof = StrictJsonReader.read(proofBytes, 8192).root().members();
                                require(proof.keySet().equals(Set.of("schema", "sourceDomainRef", "sessionId", "turnId", "runId", "effectId", "operation",
                                        "releaseRef", "inputFrameRef", "observationRef", "resultRef", "executionRevision", "checkedAt", "subjectRef", "decision", "reasonCode", "revocationReceiptRef")), "EXACT_ORIGINAL_ADOPTION_FIELDS");
                                var revoked = (ReleaseExecutionRevocationReceipt) ManagementCodec.readCommandReceipt(
                                        SkillPromotionMaterials.bounded(state.resolve("revoke-r1.management.json"), ManagementCodec.MAX_BYTES));
                                for (var pair : Map.ofEntries(Map.entry("schema", "cfa.release-result-adoption/1"), Map.entry("sourceDomainRef", DOMAIN),
                                        Map.entry("sessionId", turn.sessionRef().sessionId()), Map.entry("turnId", turn.turnId()), Map.entry("runId", run),
                                        Map.entry("effectId", effect), Map.entry("operation", "provider"), Map.entry("releaseRef", owned.r1),
                                        Map.entry("inputFrameRef", "sha256:" + input), Map.entry("resultRef", "sha256:" + selected),
                                        Map.entry("subjectRef", revoked.result().subjectRef()), Map.entry("decision", "STOP"),
                                        Map.entry("reasonCode", "release.execution-revoked"), Map.entry("revocationReceiptRef", ManagementCodec.receipt(revoked).digest())).entrySet())
                                    require(proofText(proof, pair.getKey()).equals(pair.getValue()), "ORIGINAL_ADOPTION_JOIN:" + pair.getKey());
                                require(WireScalars.parseWideUInt(proofText(proof, "executionRevision"), "executionRevision") >= revoked.result().executionRevision()
                                        && !WireScalars.parseMicroInstant(proofText(proof, "checkedAt")).isBefore(revoked.acceptedAt()), "ORIGINAL_REVOCATION_CUT");
                                String observation = new PostgresDurableEvidenceStore(owned.source, NAMESPACE, 3, owned.settings.materialProtection())
                                        .receipt(run, effect, "provider", input).orElseThrow();
                                require(proofText(proof, "observationRef").equals("sha256:" + observation), "ORIGINAL_RESPONSE_RECEIPT_JOIN");
                                var observed = documents.read(observation, DurableAgentProcessActions.Observation.class);
                                var response = AgentObservationCodec.decodeResponse(observed.frame().providerResponse(), "originalProviderResponse");
                                require(observed.frame().agentRunId().equals(run) && response.providerResponseId().orElseThrow().equals("skill-" + name + "-0"), "EXACT_ORIGINAL_PROVIDER_RESPONSE");
                                var usage = response.usage();
                                require(usage.inputTokens() == 101 && usage.outputTokens() == 11 && usage.inputTokensReported() && usage.outputTokensReported()
                                        && !usage.costReported() && result.usage().equals(usage), "ORIGINAL_CONTROLLED_USAGE_RETAINED");
                                if (name.equals("late-tool")) {
                                    require(response.message().toolCalls().size() == 1, "EXACT_LATE_TOOL_RESPONSE");
                                    var call = response.message().toolCalls().get(0);
                                    require(call.id().value().equals("read-skill-late-tool") && call.toolName().equals("read_source"), "ORIGINAL_LATE_TOOL_IDENTITY");
                                } else require(response.message().toolCalls().isEmpty() && response.message().requireTextOnly().equals("FORBIDDEN_LATE_FINAL_FROM_ORIGINAL_RESPONSE"), "EXACT_LATE_FINAL_RESPONSE");
                                var continuation = documents.read(selected, DurableAgentContinuation.class);
                                var stopped = documents.read(continuation.frameRef(), DurableAgentFrame.class);
                                require(continuation.runId().equals(run) && continuation.done() && stopped.agentRunId().equals(run)
                                        && stopped.outcome().terminal() && stopped.outcome().termination() == RunTermination.REJECTED
                                        && stopped.outcome().reasonCode().equals("release.execution-revoked")
                                        && AgentObservationCodec.decodeUsage(stopped.agentState().get("usage")).equals(usage), "SELECTED_STOP_AND_ORIGINAL_USAGE");
                                fact.put("adoptionRef", "sha256:" + adoption); fact.put("adoptionBytes", Integer.toString(proofBytes.length));
                                fact.put("effectId", effect); fact.put("inputFrameRef", "sha256:" + input); fact.put("observationRef", "sha256:" + observation);
                                fact.put("selectedContinuationRef", "sha256:" + selected); fact.put("selectedFrameRef", "sha256:" + continuation.frameRef());
                                fact.put("revocationReceiptRef", ManagementCodec.receipt(revoked).digest()); fact.put("subjectRef", revoked.result().subjectRef());
                                fact.put("providerResponseId", response.providerResponseId().orElseThrow());
                                fact.put("usage", usageSummary(usage));
                            }
                        }
                    }
                    connection.commit();
                }
                facts.add(fact);
            }
            var summary = InternalMaterialCodec.encode(Map.of("schema", "cfa.skill-consumer-stop-proof/1", "facts", facts,
                    "scope", "ORIGINAL_PROTECTED_SOURCE_EVIDENCE_CONTROLLED_USAGE"), 32768);
            Path target = state.resolve("stopped-source-proof.json");
            if (Files.exists(target)) require(Arrays.equals(SkillPromotionMaterials.bounded(target, 32768), summary.bytes()), "ORIGINAL_STOP_PROOFS_CHANGED_AFTER_RESTART");
            else Files.write(target, summary.bytes(), StandardOpenOption.CREATE_NEW);
            System.out.println("ORIGINAL_STOP_PROOFS_VERIFIED");
        }
    }
    private static CanonicalMaterial sourceCheck(Map<String, String> counts) {
        return InternalMaterialCodec.encode(Map.of("schema", "cfa.skill-fixture-clean-source/1", "domainRef", DOMAIN,
                "scope", Map.of("authorityId", SCOPE.authorityId(), "tenantId", SCOPE.tenantId(), "applicationId", SCOPE.applicationId()),
                "rowCounts", counts, "qualificationScope", "INTEGRATION_TEST_ONLY"), 8192);
    }
    private static Map<String, Object> usageSummary(ModelUsage usage) {
        return Map.of("inputTokens", Long.toString(usage.inputTokens()), "outputTokens", Long.toString(usage.outputTokens()),
                "cost", usage.cost().toPlainString(), "inputTokensReported", usage.inputTokensReported(),
                "outputTokensReported", usage.outputTokensReported(), "costReported", usage.costReported());
    }
    private static String proofText(Map<String, RawJsonValue> proof, String key) {
        require(proof.get(key) instanceof RawJsonValue.StringValue, "ORIGINAL_PROOF_STRING:" + key);
        return ((RawJsonValue.StringValue) proof.get(key)).value();
    }
    private static HikariDataSource database() {
        var config = new HikariConfig(); config.setJdbcUrl(env("LONGO_PACKAGE_TEST_URL")); config.setUsername(env("LONGO_PACKAGE_TEST_USER"));
        config.setPassword(env("LONGO_PACKAGE_TEST_PASSWORD")); config.setMaximumPoolSize(16); config.setMinimumIdle(2);
        config.setConnectionTimeout(3000); config.setValidationTimeout(1000); config.addDataSourceProperty("connectTimeout", "3");
        config.addDataSourceProperty("socketTimeout", "20"); config.setPoolName("skill-promotion-owned-source"); return new HikariDataSource(config);
    }
    private static MaterialProtection protection() {
        var key = new MaterialEnvelope.KeyMaterial("skill-fixture-key-authority", "original-key", new SecretKeySpec(key("LONGO_SKILL_MATERIAL_KEY"), "AES"));
        return new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE, SCOPE), key, MaterialEnvelope.KeyRing.of(key));
    }
    private static byte[] key(String name) { byte[] value = Base64.getDecoder().decode(env(name)); require(value.length == 32, "ORIGINAL_KEY_LENGTH"); return value; }
    private static Blob blob(CanonicalMaterial material) { return new Blob(material.digest(), material.bytes().length, "application/json"); }
    private static String env(String name) { String value = System.getenv(name); require(value != null && !value.isBlank(), "DECLARED_ENVIRONMENT_REQUIRED"); return value; }
    private static void save(Path directory, String name, byte[] value) throws Exception { Files.write(directory.resolve(name), value, StandardOpenOption.CREATE_NEW); }
    private static void require(boolean okay, String code) { if (!okay) throw new IllegalStateException(code); }
    private static final class Owned implements AutoCloseable {
        final HikariDataSource source; final List<ManagedApplications.Opened> opened;
        final RegisteredManagedExecutionHost.Assembly registered; final SessionContractSettings settings; final String r1, r2, artifact;
        boolean closed;
        Owned(HikariDataSource source, List<ManagedApplications.Opened> opened, RegisteredManagedExecutionHost.Assembly registered,
                SessionContractSettings settings, String r1, String r2, String artifact) {
            this.source = source; this.opened = List.copyOf(opened); this.registered = registered; this.settings = settings; this.r1 = r1; this.r2 = r2; this.artifact = artifact;
        }
        ManagedDomain domain() { return ManagedDomain.of(DomainKey.of(SCOPE.tenantId(), SCOPE.applicationId()), DOMAIN, source, key("LONGO_SKILL_INBOX_KEY"),
                registered.catalog(), artifact, new PostgresDurableAgentApplication.Settings(256, 32, 16, Duration.ofMillis(20)), settings,
                ignored -> {}, registered.runtime()).withReleaseAdmissionPolicy(Set.of(r1, r2)); }
        PostgresDurableAgentApplication application() { return new PostgresDurableAgentApplication(source, DOMAIN, key("LONGO_SKILL_INBOX_KEY"), registered.catalog(), artifact,
                new PostgresDurableAgentApplication.Settings(256, 32, 16, Duration.ofMillis(20)), ignored -> {}, settings, registered.runtime(), Set.of(r1, r2)); }
        @Override public synchronized void close() throws Exception {
            if (closed) return; closed = true; Exception first = null;
            for (int i = opened.size() - 1; i >= 0; i--) try { opened.get(i).close(); } catch (Exception failure) { if (first == null) first = failure; else first.addSuppressed(failure); }
            source.close(); if (first != null) throw first;
        }
    }
}
