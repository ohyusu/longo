package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Actual public Inbox delivery and first-party approval joins over controlled retained JDBC rows.
 * Evidence blocks come only from EvidenceDocuments; no private-method reflection or database.
 * The in-memory model produces one fixed response; no provider adapter or workspace execution runs.
 */
class PostgresInteractionEvidenceTraversalTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test void shortApprovalEvidenceRegistersThroughThePublicInbox() throws Exception {
        try (var f = new Fixture("Edit A.java", "short")) {
            assertFalse(f.producedKinds().contains("json-string"));
            f.deliverAndCheck();
        }
    }

    @Test void longOriginalInputRetainsItsOriginalStringAndEveryByteChunk() throws Exception {
        try (var f = new Fixture("x".repeat(9_000), "short")) {
            f.assertFormalChunkedString();
            f.deliverAndCheck();
        }
    }

    @Test void longTextNestedInsideTheOriginalTranscriptRegistersThroughThePublicInbox() throws Exception {
        try (var f = new Fixture("Edit A.java " + "界".repeat(4_000), "short")) {
            f.assertFormalChunkedString();
            f.deliverAndCheck();
        }
    }

    @Test void formalCodecReadsItsProducedByteChunksAndNestedLongString() {
        var store = new TestEvidenceStore();
        var documents = new EvidenceDocuments(store);
        String original = "quoted \" text \\ and " + "界".repeat(4_000);
        var value = Map.of("outer", List.of(Map.of("text", original)));
        String root = documents.save(value);
        assertEquals(value, documents.read(root, Map.class));
        long chunks = store.content.values().stream()
                .filter(bytes -> JSON.readTree(bytes).path("kind").asString().equals("bytes")).count();
        assertTrue(chunks > 1);
        store.content.forEach((digest, bytes) -> {
            var block = JSON.readTree(bytes);
            if (block.path("kind").asString().equals("bytes")) {
                String encoded = documents.read(digest, String.class);
                assertEquals(block.path("value").asString(), encoded);
                assertTrue(Base64.getDecoder().decode(encoded).length <= 8_192);
            }
        });
    }

    private static final class Fixture implements AutoCloseable {
        static final String DOMAIN = "approval-evidence";
        static final String NAMESPACE = "approval-materials";
        static final byte[] INBOX_KEY = new byte[32];
        final CommandTrust trust = CommandTrust.read(resource("trustA"));
        final ApprovalPolicyMaterial policy = ApprovalPolicyMaterial.read(resource("policy"));
        final EffectiveProfile profile;
        final ReleaseManifest release;
        final SessionBinding binding;
        final CommandIntentInput.Submit submitted;
        final CommandMaterial command;
        final StepMaterial step;
        final PreparedWorkspaceMutation prepared;
        final WorkspaceTarget target;
        final MaterialEnvelope.KeyMaterial key;
        final MaterialProtection protection;
        final SessionContractSettings settings;
        final PostgresDurableAgentApplication application;
        final PostgresSessionAuthority authority;
        final PostgresManagedWorkspaceRuntime runtime;
        final TestEvidenceStore evidence = new TestEvidenceStore();
        final Map<String, Map<String, Object>> content = new HashMap<>();
        final Set<String> committedRuntimeRoots = new HashSet<>();
        final Set<String> schemasRead = new HashSet<>();
        final byte[] creation;
        final OutboundEvent event;
        final DurableAgentFrame frame;
        final String request;
        boolean assembling = true;
        int activeLoans, loans, commits, rollbacks, registered, hostTargetChecks, modelCalls, executions;

        Fixture(String prompt, String context) throws Exception {
            var base = ProfileReaderV1.readEffective(resource("readonly-profile"), 1_048_576);
            profile = EffectiveProfile.withWorkspaceOperations(
                    EffectiveProfile.withSessionForks(base, EffectiveProfile.ForkLimits.standard()), 2);
            var oldRelease = ReleaseManifest.read(resource("release"));
            var oldTool = (PgWriteToolBinding) oldRelease.toolBindings().get("refund");
            var oldResource = (PgResourceContract) oldRelease.resourceContracts().get("orders");
            var workspace = new WorkspaceToolBinding(WorkspaceToolBinding.Operation.MUTATION, oldTool.contract(),
                    oldTool.implementation(), oldTool.prepareImplementation(), oldTool.queryImplementation(),
                    oldTool.inputSchema(), oldTool.outputSchema(), "workspace");
            release = new ReleaseManifest(oldRelease.definition(), oldRelease.executionArtifacts(),
                    oldRelease.modelBindings(), Map.of("workspace", workspace), oldRelease.policies(),
                    oldRelease.codecs(), oldRelease.runtimeContract(),
                    Map.of("workspace", new WorkspaceResourceContract(oldResource.resolver(), oldResource.contract(),
                            digest('2'))), oldRelease.credentialSlots());
            var oldBinding = SessionBinding.read(resource("binding"));
            Map<String, ResolvedModelBinding> models = new LinkedHashMap<>();
            oldBinding.modelBindings().forEach((id, m) -> models.put(id, new ResolvedModelBinding(m.modelSlot(),
                    m.endpointUri(), m.endpointAuthorityId(), m.accountId(), m.credentialSlot(), m.credentialRef(),
                    release.credentialSlots().get(m.credentialSlot()).resolverContract().content().digest(), m.audience())));
            binding = new SessionBinding(oldBinding.sessionRef(), release.digest(), Map.of(), models, profile.digest(),
                    oldBinding.resolvedDefaults(), oldBinding.boundAt());
            submitted = new CommandIntentInput.Submit(binding.sessionRef(),
                    new CommandIntentInput.IntentActor("users", "A", CommandIntentInput.ActorKind.HUMAN),
                    new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(
                            List.of(MessageContent.text(prompt)), Optional.empty()),
                            Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
            var oldCommand = CommandMaterial.read(resource("submit"));
            var requestBytes = CommandIntentCodec.encodeRequest(submitted);
            var oldContent = oldCommand.requestContent();
            command = new CommandMaterial(oldCommand.commandRef(), oldCommand.kind(),
                    CommandIntentCodec.encode(submitted).digest(), trust.digest(), binding.digest(),
                    new SchemaContent(oldContent.schemaId(), oldContent.schemaRevision(), oldContent.codecId(),
                            new Blob(requestBytes.digest(), requestBytes.byteLength(), oldContent.content().mediaType())),
                    oldCommand.acceptedAt(), oldCommand.sourceVisibilityRevision());
            var oldStep = StepMaterial.read(resource("step"));
            var run = new RunRef(((EffectiveProfile.PgExecution) profile.value().execution()).transactionDomainRef(),
                    oldStep.stepRef().runRef().runId());
            step = new StepMaterial(new StepRef(run, oldStep.stepRef().stepId()), oldStep.turnRef(),
                    command.commandRef(), command.digest(), trust.digest(), binding.digest(), release.digest(),
                    oldStep.committedHistoryHead(), oldStep.contextManifest(), oldStep.effectiveConversation(),
                    oldStep.selectedModelBinding(), List.of("workspace"), oldStep.providerOptions(),
                    oldStep.runtimeAttestationRef(), oldStep.sourceVisibilityRevision());
            var old = PreparedCall.read(resource("prepared")).source();
            String rawInput = "{\"path\":\"A.java\",\"content\":\"new\"}";
            byte[] inputBytes = rawInput.getBytes(StandardCharsets.UTF_8);
            var source = new PreparedOperationSource(old.turnRef(), command.commandRef(),
                    new OccurrenceRef(run, old.occurrenceRef().effectId()), step.digest(), trust.digest(), binding.digest(),
                    release.digest(), old.sourceToolCallId(), "workspace",
                    new SchemaContent(old.sourceInput().schemaId(), old.sourceInput().schemaRevision(),
                            old.sourceInput().codecId(), new Blob("sha256:" + EvidenceDigests.sha256(inputBytes),
                                    inputBytes.length, "application/json")),
                    "workspace", policy.digest(), old.preparedAt(), old.expiresAt(), old.sourceVisibilityRevision());
            target = new WorkspaceTarget(source.turnRef().sessionRef(), "00000000-0000-0000-0000-000000000001",
                    "00000000-0000-0000-0000-000000000002", digest('1'), digest('2'));
            prepared = new PreparedWorkspaceMutation(source, target, digest('3'),
                    List.of(new PreparedWorkspaceMutation.FileChange("A.java",
                            new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT,
                                    Optional.empty(), Set.of()),
                            new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR,
                                    Optional.of(new Blob(digest('4'), 3, "application/octet-stream")), Set.of()))), List.of());
            MaterialJoins.preparedWorkspace(prepared, step, command, trust, binding, release, submitted, profile, policy, target);

            key = new MaterialEnvelope.KeyMaterial("keys", "1", new SecretKeySpec(new byte[32], "AES"));
            protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE, trust.scopeContext()),
                    key, MaterialEnvelope.KeyRing.of(key));
            for (Material material : List.of(prepared, step, command, trust, binding, release, policy))
                seed(material.schema(), material.bytes());
            seed("opaque-bytes/v1", requestBytes.bytes());
            frame = pendingFrame(prompt, context, rawInput);
            request = new EvidenceDocuments(evidence).save(frame);
            assertEquals(request, new EvidenceDocuments(evidence).save(
                    new EvidenceDocuments(evidence).read(request, DurableAgentFrame.class)));
            evidence.content.values().forEach(bytes -> seed(PostgresMaterialStorage.RUNTIME_SCHEMA, bytes));
            UUID wait = UUID.fromString("00000000-0000-0000-0000-000000000003");
            String runId = run.runId();
            var attributes = Map.<String, Object>of("runId", runId, "requestRef", request,
                    "preparedCallRef", prepared.digest(), "interactionOrdinal", "1",
                    "deadline", frame.toolApprovalRequest().get("deadline"), "approvalId",
                    frame.toolApprovalRequest().get("approvalId"));
            event = new OutboundEvent(UUID.randomUUID(), new ProcessRunId(runId), "default", "durable-agent",
                    null, "WAIT_COMMITTED", wait, Map.of("runId", runId, "waitId", wait.toString(),
                            "waitToken", new com.alibaba.compileflow.durable.runtime.worker.SecureWaitTokenIssuer().issue().value(),
                            "event", "decided", "elementId", "toolApproval",
                            "occurrenceSequence", 1L, "attributes", attributes));
            ManagedWorkspaceHost host = proxy(ManagedWorkspaceHost.class, (instance, method, args) -> switch (method.getName()) {
                case "sourceScope" -> trust.scopeContext();
                case "securityAuthority" -> trust.securityAuthority();
                case "executor" -> new ActorRef("iam", "worker", ActorRef.Kind.SERVICE);
                case "supportsCommands" -> false;
                case "originalWorkspaceTarget" -> {
                    assertEquals(prepared.source(), args[0]); assertEquals("workspace", args[1]);
                    hostTargetChecks++; yield target;
                }
                default -> { executions++; throw new AssertionError("No target execution: " + method.getName()); }
            });
            runtime = new PostgresManagedWorkspaceRuntime(host);
            settings = new SessionContractSettings(profile, release.digest(), NAMESPACE, 1, 1, 1,
                    ref -> Optional.empty(), (actor, owner, action) -> false, (actor, targetRef, action) -> true,
                    runtime, Optional.of(protection), runtime, runtime);
            creation = CommandReceiptCodec.encode(CommandReceipt.of(CommandRef.of("parent-scope", "create"),
                    CommandReceipt.Kind.CREATE_SESSION, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, digest('8')),
                    1, trust.acceptedAt(), profile, CommandReceipt.SessionCreated.of(binding.sessionRef()))).bytes();
            DataSource database = proxy(DataSource.class, (instance, method, args) -> {
                if (!method.getName().equals("getConnection")) throw new AssertionError(method);
                assertEquals(0, activeLoans, "The existing Session transaction owns the only loan");
                activeLoans++; loans++; return new Transaction().connection();
            });
            application = new PostgresDurableAgentApplication(database, DOMAIN, INBOX_KEY, d -> Optional.empty(),
                    "a".repeat(64), PostgresDurableAgentApplication.Settings.defaults(),
                    builder -> builder.worker(new DurableProcessEngineConfig.Worker(false, null,
                            Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(1), 100, 16, 1, 1, 1)));
            authority = new PostgresSessionAuthority(application, application.protocol(), settings);
            application.protocol().attachSessionAuthority(authority);
            runtime.bind(new PostgresManagedRuntime.Assembly(application.protocol(), authority, settings,
                    new PostgresDurableEvidenceStore(database, NAMESPACE, 10, Optional.of(protection)),
                    d -> Optional.empty()), database);
            assertEquals(0, activeLoans);
            assembling = false;
            loans = commits = rollbacks = registered = hostTargetChecks = 0;
            schemasRead.clear();
        }

        DurableAgentFrame pendingFrame(String prompt, String context, String rawInput) {
            Tool tool = Tool.builder("workspace").description("Prepare A.java").effect(EffectKind.WRITE)
                    .synchronous((input, invocation) -> { executions++; throw new AssertionError("No Tool dispatch"); }).build();
            ToolCall call = new ToolCall(ToolCallId.of(prepared.source().sourceToolCallId()), "workspace", rawInput);
            AgentModel model = new AgentModel() {
                public String id() { return "fixed-observation"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest input, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    assertEquals(1, ++modelCalls);
                    return CompletableFuture.completedFuture(ModelResponse.completed(
                            AgentMessage.assistant(MessageId.of("original-call"), "", List.of(call))));
                }
            };
            Agent agent = Agent.builder().id("approval-evidence").version("1").instructions("Edit the requested file")
                    .model(model).tool(tool).build();
            var toolBinding = DurableToolBinding.manual(new ResolvedTool(ContributionIdentity.of(
                    "harness.agent:" + agent.id().value(), agent.version()), tool), "b".repeat(64),
                    (input, invocation) -> { executions++; throw new AssertionError("No external dispatch"); });
            Instant now = trust.acceptedAt().plusSeconds(2);
            Clock clock = Clock.fixed(now, ZoneOffset.UTC);
            var deployment = new DurableAgentDeployment(agent, AgentHarness.builder().clock(clock).build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(toolBinding),
                    new DurableAgentHostPolicy(Optional.of(input -> CompletableFuture.completedFuture(
                            DurableToolAdmissionDecision.requireApproval("review", "Review exact call", "fixture",
                                    prepared.source().expiresAt()))), Optional.empty(), "c".repeat(64)));
            var managed = new DurableAgentManagedRuntime() {
                @Override public boolean requiresApproval(DurableToolBinding actual) { return true; }
                @Override public Optional<String> prepare(DurableAgentFrame pending, DurableToolBinding actual,
                        ToolCall source, DurableEffectContext occurrence) {
                    PreparedCallSource.verify(prepared, source);
                    assertEquals(prepared.source().occurrenceRef().runRef().runId(), pending.agentRunId());
                    return Optional.of(prepared.digest());
                }
            };
            var store = new TestEvidenceStore();
            var actions = new DurableAgentProcessActions(d -> Optional.of(deployment), store, clock, managed);
            var invocation = new AgentRequest(List.of(AgentMessage.user(MessageId.of("original-user"), prompt)),
                    Map.of("note", context), RunLimits.builder().maxDuration(Duration.ofHours(1)).build());
            var history = new DurableAgentInvocationHistory(SessionId.of(binding.sessionRef().sessionId()), 0, List.of());
            var initial = actions.initial(DurableAgentProcess.initialSessionFrame(deployment, invocation,
                    RunId.of(prepared.source().occurrenceRef().runRef().runId()), trust.acceptedAt(),
                    prepared.source().expiresAt(), history));
            var materialized = actions.materialize(initial, "materialize");
            var observed = actions.provider(materialized, "provider");
            var pending = actions.admission(observed, prepared.source().occurrenceRef().effectId());
            assertFalse(pending.interaction().isEmpty());
            var result = actions.frame(pending);
            assertEquals(1, result.interactionCreatedCount());
            assertEquals(Optional.of(prepared.digest()), result.preparedCall(prepared.source().sourceToolCallId()));
            assertFalse(result.toolBatchAdmitted());
            return result;
        }

        void seed(String schema, byte[] bytes) {
            content.put(EvidenceDigests.sha256(bytes), row("content",
                    MaterialEnvelope.seal(bytes, schema, protection.identity(), key),
                    "storage_format", PostgresMaterialStorage.ENVELOPE, "plaintext_schema", schema));
        }

        Set<String> producedKinds() {
            Set<String> kinds = new HashSet<>();
            evidence.content.values().forEach(bytes -> kinds.add(JSON.readTree(bytes).path("kind").asString()));
            return kinds;
        }

        void assertFormalChunkedString() {
            assertTrue(producedKinds().containsAll(Set.of("json-string", "bytes", "branch")));
            assertEquals(request, new EvidenceDocuments(evidence).save(frame));
            assertEquals(frame.agentRunId(), new EvidenceDocuments(evidence).read(request, DurableAgentFrame.class).agentRunId());
        }

        void deliverAndCheck() {
            application.inbox().deliver(event);
            assertEquals(1, loans);
            assertEquals(0, activeLoans);
            assertEquals(1, commits);
            assertEquals(0, rollbacks);
            assertEquals(1, registered);
            assertEquals(1, hostTargetChecks, "Original Workspace Host target was checked");
            assertTrue(schemasRead.containsAll(Set.of(PreparedWorkspaceMutation.SCHEMA, StepMaterial.SCHEMA,
                    CommandMaterial.SCHEMA, CommandTrust.SCHEMA, SessionBinding.SCHEMA, ReleaseManifest.SCHEMA,
                    ApprovalPolicyMaterial.SCHEMA, "opaque-bytes/v1", PostgresMaterialStorage.RUNTIME_SCHEMA)));
            assertEquals(evidence.content.keySet(), committedRuntimeRoots, "Every produced request block has the original Interaction root");
            assertEquals(1, modelCalls);
            assertEquals(0, executions);
        }

        private final class Transaction {
            final Map<String, Map<String, Object>> writes = new HashMap<>();
            final Set<String> roots = new HashSet<>();
            Map<String, Object> inbox;
            boolean autoCommit = true, closed;
            int registrations;

            Connection connection() {
                return proxy(Connection.class, (instance, method, args) -> switch (method.getName()) {
                    case "getAutoCommit" -> autoCommit;
                    case "isReadOnly" -> false;
                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                    case "setAutoCommit" -> { autoCommit = (boolean) args[0]; yield null; }
                    case "createStatement" -> statement(null);
                    case "prepareStatement" -> statement((String) args[0]);
                    case "commit" -> { content.putAll(writes); committedRuntimeRoots.addAll(roots);
                        registered += registrations; commits++; yield null; }
                    case "rollback" -> { writes.clear(); roots.clear(); inbox = null; registrations = 0; rollbacks++; yield null; }
                    case "close" -> { assertFalse(closed); closed = true; activeLoans--; yield null; }
                    default -> throw new AssertionError("Unexpected connection call " + method.getName());
                });
            }

            Statement statement(String preparedSql) {
                Map<Integer, Object> args = new HashMap<>();
                Class<? extends Statement> type = preparedSql == null ? Statement.class : PreparedStatement.class;
                return proxy(type, (instance, method, values) -> switch (method.getName()) {
                    case "setObject", "setString", "setBytes", "setTimestamp", "setInt", "setLong", "setBoolean" -> {
                        args.put((Integer) values[0], values[1]); yield null;
                    }
                    case "setQueryTimeout", "close" -> null;
                    case "execute" -> {
                        String sql = preparedSql == null ? (String) values[0] : preparedSql;
                        assertTrue(sql.contains("set_config(") || sql.startsWith("SET LOCAL "), sql); yield true;
                    }
                    case "executeUpdate" -> update(preparedSql, args);
                    case "executeQuery" -> rows(preparedSql == null ? (String) values[0] : preparedSql, args);
                    default -> throw new AssertionError("Unexpected statement call " + method.getName());
                });
            }

            int update(String sql, Map<Integer, Object> args) {
                if (assembling && sql.startsWith("INSERT INTO cfa_durable_application_domain")) return 1;
                if (sql.startsWith("INSERT INTO cfa_material_storage_namespace")) return 0;
                if (sql.startsWith("INSERT INTO cfa_durable_content")) {
                    String digest = (String) args.get(2);
                    if (!content.containsKey(digest)) writes.putIfAbsent(digest,
                            row("content", args.get(3), "storage_format", args.get(4), "plaintext_schema", args.get(5)));
                    return 1;
                }
                if (sql.startsWith("INSERT INTO cfa_durable_material_root")) {
                    assertEquals(NAMESPACE, args.get(4));
                    if ("INTERACTION".equals(args.get(2)) && PostgresMaterialStorage.RUNTIME_SCHEMA.equals(args.get(6)))
                        roots.add((String) args.get(5));
                    return 1;
                }
                if (sql.startsWith("INSERT INTO cfa_durable_inbox")) {
                    assertEquals(event.eventId(), args.get(2));
                    inbox = row("payload_digest", args.get(5), "encrypted_payload", args.get(6)); return 1;
                }
                if (sql.startsWith("UPDATE cfa_durable_inbox SET scope_id=")) { registrations++; return 1; }
                if (sql.startsWith("INSERT INTO cfa_session_public_material")
                        || sql.startsWith("UPDATE cfa_durable_submission SET interaction_created_count=")
                        || sql.startsWith("UPDATE cfa_durable_session_head SET revision=")
                        || sql.startsWith("INSERT INTO cfa_durable_session_revision_fact")) return 1;
                throw new AssertionError("Unexpected mutation " + sql);
            }

            ResultSet rows(String sql, Map<Integer, Object> args) {
                if (sql.equals("SELECT current_schema()")) return result(row("schema", "public"));
                if (sql.endsWith("LIMIT 0")) return result(null);
                if (sql.startsWith("WITH required(relation_name, relation_kind) AS (VALUES"))
                    return result(row("permanent_public_relations", true));
                if (sql.startsWith("SELECT scope_id,inbox_key_digest"))
                    return result(row("scope_id", DOMAIN, "inbox_key_digest", EvidenceDigests.sha256(INBOX_KEY)));
                if (sql.startsWith("SELECT 1 FROM cfa_durable_admission WHERE scope_id<>")
                        || sql.startsWith("SELECT 1 FROM public.cf_durable_run")) return result(null);
                if (sql.startsWith("SELECT * FROM cfa_durable_application_domain")) {
                    var pg = (EffectiveProfile.PgExecution) profile.value().execution();
                    return result(row("scope_id", DOMAIN, "schema_contract", "cfa.pg-session/1",
                            "transaction_domain_ref", pg.transactionDomainRef(),
                            "deployment_qualification_ref", pg.qualificationRef().substring(7), "content_tenant", NAMESPACE));
                }
                if (sql.startsWith("SELECT session_id,turn_id FROM cfa_durable_admission")) {
                    assertEquals(UUID.fromString(frame.agentRunId()), args.get(2));
                    return result(row("session_id", binding.sessionRef().sessionId(), "turn_id", step.turnRef().turnId()));
                }
                if (sql.startsWith("SELECT * FROM cfa_durable_session_head"))
                    return result(row("session_id", binding.sessionRef().sessionId(), "command_scope_ref", binding.sessionRef().scope(),
                            "create_command_id", "create", "profile_ref", profile.digest().substring(7), "lifecycle", "OPEN",
                            "release_ref", release.digest().substring(7), "visibility_revision", 0L, "revision", 3L,
                            "max_interactions_per_turn", 2L, "owner_binding_ref", "owner"));
                if (sql.startsWith("SELECT * FROM cfa_durable_submission"))
                    return result(row("state", "APPLIED", "run_id", UUID.fromString(frame.agentRunId()),
                            "submit_command_id", command.commandRef().commandId(), "interaction_created_count", 0L));
                if (sql.startsWith("SELECT * FROM cfa_durable_inbox")) return result(null);
                if (sql.startsWith("SELECT result_digest FROM cfa_durable_receipt")) return result(null);
                if (sql.startsWith("SELECT * FROM cfa_durable_command WHERE command_id=")) {
                    if ("create".equals(args.get(1))) return result(row("receipt_bytes", creation,
                            "receipt_digest", EvidenceDigests.sha256(creation), "command_id", "create",
                            "scope_ref", "parent-scope", "kind", "CREATE_SESSION"));
                    assertEquals(command.commandRef().commandId(), args.get(1));
                    byte[] intent = CommandIntentCodec.encode(submitted).bytes();
                    return result(row("intent_bytes", intent, "intent_digest", EvidenceDigests.sha256(intent),
                            "intent_schema", CommandIntentCodec.INTENT_VERSION, "accepted_at", Timestamp.from(trust.acceptedAt())));
                }
                if (sql.startsWith("SELECT schema_id FROM cfa_durable_material_root")) {
                    assertEquals(step.turnRef().sessionRef().scope(), args.get(1)); assertEquals("TURN", args.get(2));
                    assertEquals(step.turnRef().turnId(), args.get(3)); assertEquals(release.digest().substring(7), args.get(5));
                    return result(row("schema_id", ReleaseManifest.SCHEMA));
                }
                if (sql.startsWith("SELECT storage_format,authority_id,tenant_id,application_id")) {
                    var scope = trust.scopeContext();
                    return result(row("storage_format", PostgresMaterialStorage.ENVELOPE,
                            "authority_id", scope.authorityId(), "tenant_id", scope.tenantId(), "application_id", scope.applicationId()));
                }
                if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                    assertEquals(NAMESPACE, args.get(1));
                    var row = writes.getOrDefault((String) args.get(2), content.get(args.get(2)));
                    assertNotNull(row, "Only actual retained original materials may be read");
                    schemasRead.add((String) row.get("plaintext_schema")); return result(row);
                }
                if (sql.startsWith("SELECT payload_digest,encrypted_payload FROM cfa_durable_inbox")) {
                    assertNotNull(inbox); return result(inbox);
                }
                throw new AssertionError("Unexpected query " + sql);
            }
        }

        @Override public void close() { application.close(); }
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) row.put((String) values[i], values[i + 1]);
        return row;
    }

    private static ResultSet result(Map<String, Object> row) {
        boolean[] first = {row != null};
        List<String> keys = row == null ? List.of() : List.copyOf(row.keySet());
        return proxy(ResultSet.class, (instance, method, args) -> switch (method.getName()) {
            case "next" -> { boolean value = first[0]; first[0] = false; yield value; }
            case "close" -> null;
            case "getMetaData" -> proxy(ResultSetMetaData.class, (metadata, operation, indexes) -> switch (operation.getName()) {
                case "getColumnCount" -> keys.size();
                case "getColumnLabel" -> keys.get((int) indexes[0] - 1);
                default -> throw new AssertionError(operation);
            });
            case "getObject", "getString", "getBytes", "getTimestamp", "getLong", "getInt", "getBoolean" ->
                    row.get(args[0] instanceof Integer index ? keys.get(index - 1) : args[0]);
            default -> throw new AssertionError("Unexpected row call " + method.getName());
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static byte[] resource(String name) {
        try (var input = PostgresInteractionEvidenceTraversalTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input, name).readAllBytes();
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }

    private static String digest(char value) { return "sha256:" + String.valueOf(value).repeat(64); }
}
