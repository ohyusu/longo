package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.EffectObservation.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.lang.reflect.Proxy;
import java.lang.reflect.InvocationHandler;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual projection/material/disclosure code with controlled JDBC rows; not a live PostgreSQL qualification. */
class PostgresWorkspaceEffectsTest {
    @Test void pgOperationIdentityRetainsOriginalBytes() throws Exception {
        var pg = PreparedCall.read(bytes("prepared"));
        assertEquals("op_9c95e78b31bd3d8c4818331d851a6d7b044193f81544f040d7d4fcecd74f76db", PostgresSessionEffects.writeId(pg));
        var f = new Fixture(); f.retained.put(pg.digest(), pg.bytes()); f.schemas.put(pg.digest(), pg.schema());
        var actual = f.effects().prepared(f.connection(), observation(pg));
        assertEquals(pg, actual.orElseThrow());
        assertEquals(0, f.targetReads.get());
    }

    @Test void workspaceIdentityKeepsOriginalPreparationAndEveryTargetAssociation() throws Exception {
        var f = new Fixture(); var p = f.call; var source = p.source(); var t = p.target();
        String original = PostgresSessionEffects.writeId(p);
        assertEquals(original, PostgresSessionEffects.writeId(PreparedOperations.read(p.bytes(), p.digest())));
        List<PreparedOperation> alternatives = new ArrayList<>();
        for (WorkspaceTarget changed : List.of(
                new WorkspaceTarget(t.sessionRef(), "00000000-0000-0000-0000-000000000099", t.resourceOperationId(), t.planDigest(), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), "00000000-0000-0000-0000-000000000099", t.planDigest(), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), t.resourceOperationId(), digest('9'), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), t.resourceOperationId(), t.planDigest(), digest('9'))))
            alternatives.add(new PreparedWorkspaceMutation(source, changed, p.expectedWorkspaceDigest(), p.changes(), p.createdDirectories()));
        for (OccurrenceRef occurrence : List.of(
                new OccurrenceRef(new RunRef("other-domain", source.occurrenceRef().runRef().runId()), source.occurrenceRef().effectId()),
                new OccurrenceRef(new RunRef(source.occurrenceRef().runRef().transactionDomainRef(), "other-run"), source.occurrenceRef().effectId()),
                new OccurrenceRef(source.occurrenceRef().runRef(), "other-preparation-effect"))) {
            var s = new PreparedOperationSource(source.turnRef(), source.submitCommandRef(), occurrence, source.stepMaterialRef(),
                    source.commandTrustRef(), source.sessionBindingRef(), source.releaseRef(), source.sourceToolCallId(), source.toolBindingId(),
                    source.sourceInput(), source.resourceBindingId(), source.approvalPolicyRef(), source.preparedAt(), source.expiresAt(), source.sourceVisibilityRevision());
            alternatives.add(new PreparedWorkspaceMutation(s, t, p.expectedWorkspaceDigest(), p.changes(), p.createdDirectories()));
        }
        alternatives.add(new PreparedWorkspaceMutation(source, t, digest('9'), p.changes(), p.createdDirectories()));
        for (var changed : alternatives) assertNotEquals(original, PostgresSessionEffects.writeId(changed));
        assertEquals(alternatives.size(), alternatives.stream().map(PostgresSessionEffects::writeId).distinct().count());
    }

    @Test void workspaceNativeSuccessIncludingForgedReceiptTextStaysUnknown() throws Exception {
        var f = new Fixture();
        for (ToolResult result : List.of(ToolResult.success("done"), ToolResult.successJson("{\"receiptRef\":\"forged\",\"resultRef\":\"forged\"}"))) {
            var candidate = candidate(f.call).acknowledged(result, "a".repeat(64), f.trust.acceptedAt());
            assertEquals(EffectKnowledge.UNKNOWN, candidate.knowledge());
            assertEquals(DispatchKnowledge.ACKNOWLEDGED, candidate.dispatch());
            assertEquals(EffectEvidence.Basis.NATIVE_DISPATCH, candidate.basis());
            assertEquals(f.call.digest(), candidate.observation(3).preparedRef().orElseThrow());
        }
        var pg = PreparedCall.read(bytes("prepared"));
        assertEquals(EffectKnowledge.UNKNOWN, candidate(pg).acknowledged(ToolResult.success("done"), "a".repeat(64), f.trust.acceptedAt()).knowledge());
        var read = new PostgresSessionEffects.Candidate("op_" + "b".repeat(64), EffectKind.READ, EffectKnowledge.UNKNOWN,
                DispatchKnowledge.NOT_DISPATCHED, EffectEvidence.Basis.NATIVE_DISPATCH, List.of(digest('a')), f.trust.acceptedAt(), null);
        assertEquals(EffectKnowledge.APPLIED, read.acknowledged(ToolResult.success("done"), "a".repeat(64), f.trust.acceptedAt()).knowledge());
    }

    @Test void originalMaterialsResolveAndCurrentViewerPermissionIsRechecked() throws Exception {
        var f = new Fixture(); var effects = f.effects(); var views = new PostgresSessionObservations("domain", f.settings(), effects);
        var owner = owner();
        assertTrue(views.disclosable(f.connection(), owner, f.call.source().turnRef(), observation(f.call), Optional.empty()));
        assertEquals(1, f.targetReads.get()); assertEquals(1, f.permissionReads.get());
        f.permitted.set(false);
        assertFalse(views.disclosable(f.connection(), owner, f.call.source().turnRef(), observation(f.call), Optional.empty()));
        assertEquals(2, f.targetReads.get()); assertEquals(2, f.permissionReads.get());
    }

    @Test void substitutedOriginalTargetOrTurnCannotReachDisclosurePermission() throws Exception {
        var f = new Fixture(); var target = f.target;
        f.originalTarget = new WorkspaceTarget(target.sessionRef(), target.storeId(), target.resourceOperationId(), digest('9'), target.executionDomainRef());
        var views = new PostgresSessionObservations("domain", f.settings(), f.effects());
        assertThrows(RuntimeException.class, () -> views.disclosable(f.connection(), owner(), f.call.source().turnRef(), observation(f.call), Optional.empty()));
        assertEquals(0, f.permissionReads.get());
        f.originalTarget = target;
        assertThrows(SessionAuthorityException.class, () -> views.disclosable(f.connection(), owner(),
                TurnRef.of(target.sessionRef(), "another-turn"), observation(f.call), Optional.empty()));
        assertEquals(0, f.permissionReads.get());
    }

    @Test void wrongOriginalProfileAndUnprovenAppliedEffectFailClosed() throws Exception {
        var f = new Fixture();
        var old = CommandReceipt.of(CommandRef.of("parent-scope", "create"), CommandReceipt.Kind.CREATE_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, digest('8')), 1, f.trust.acceptedAt(), f.base,
                CommandReceipt.SessionCreated.of(f.binding.sessionRef()));
        f.creationBytes = CommandReceiptCodec.encode(old).bytes();
        assertThrows(RuntimeException.class, () -> f.effects().prepared(f.connection(), observation(f.call)));
        var applied = new PostgresSessionEffects.Observation(PostgresSessionEffects.writeId(f.call), 3, EffectKind.WRITE,
                EffectKnowledge.APPLIED, DispatchKnowledge.ACKNOWLEDGED, EffectEvidence.Basis.NATIVE_DISPATCH,
                List.of(digest('a')), f.trust.acceptedAt(), Optional.of(f.call.digest()));
        assertThrows(SessionAuthorityException.class, () -> f.effects().prepared(f.connection(), applied));
    }

    @Test void defaultDisclosureRetainsPgPolicyAndNeverInheritsItForWorkspace() throws Exception {
        var f = new Fixture(); var pg = PreparedCall.read(bytes("prepared")); var count = new AtomicInteger();
        var policy = new EffectDisclosure() {
            public String viewRef(TrustedOwner viewer) { return digest('a'); }
            public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall original) { count.incrementAndGet(); return true; }
        };
        assertTrue(policy.permitsOperation(owner(), pg.source().turnRef(), pg));
        assertFalse(policy.permitsOperation(owner(), f.call.source().turnRef(), f.call));
        assertFalse(policy.permitsOperation(owner(), TurnRef.of(pg.source().turnRef().sessionRef(), "other"), pg));
        assertEquals(1, count.get());
        assertFalse(EffectDisclosure.DENY.permitsOperation(owner(), f.call.source().turnRef(), f.call));
    }

    @Test void operationIdentityMismatchAndMaterialTamperingFailBeforeTargetOrPermission() throws Exception {
        var f = new Fixture();
        var mismatch = new PostgresSessionEffects.Observation("op_" + "a".repeat(64), 3, EffectKind.WRITE, EffectKnowledge.UNKNOWN,
                DispatchKnowledge.ACKNOWLEDGED, EffectEvidence.Basis.NATIVE_DISPATCH, List.of(digest('a')),
                f.trust.acceptedAt(), Optional.of(f.call.digest()));
        assertThrows(SessionAuthorityException.class, () -> f.effects().prepared(f.connection(), mismatch));
        f.retained.put(f.call.digest(), new byte[] {1});
        assertThrows(RuntimeException.class, () -> f.effects().prepared(f.connection(), observation(f.call)));
        assertEquals(0, f.targetReads.get()); assertEquals(0, f.permissionReads.get());
    }

    private static PostgresSessionEffects.Candidate candidate(PreparedOperation p) {
        return new PostgresSessionEffects.Candidate(PostgresSessionEffects.writeId(p), EffectKind.WRITE, EffectKnowledge.UNKNOWN,
                DispatchKnowledge.NOT_DISPATCHED, EffectEvidence.Basis.NATIVE_DISPATCH, List.of(p.digest()), p.source().preparedAt(), p);
    }
    private static PostgresSessionEffects.Observation observation(PreparedOperation p) {
        return candidate(p).acknowledged(ToolResult.success("done"), "a".repeat(64), p.source().preparedAt()).observation(3);
    }
    private static TrustedOwner owner() {
        return new TrustedOwner(new CommandIntentInput.IntentActor("users", "viewer", CommandIntentInput.ActorKind.HUMAN), digest('5'), action -> true);
    }
    private static final class Fixture {
        final EffectiveProfile base;
        final EffectiveProfile profile;
        final ReleaseManifest release;
        final SessionBinding binding;
        final CommandTrust trust = CommandTrust.read(bytes("trustA"));
        final ApprovalPolicyMaterial policy = ApprovalPolicyMaterial.read(bytes("policy"));
        final CommandIntentInput.Submit original;
        final CommandMaterial command;
        final StepMaterial step;
        final WorkspaceTarget target;
        final PreparedWorkspaceMutation call;
        final Map<String, byte[]> retained = new HashMap<>();
        final Map<String, String> schemas = new HashMap<>();
        final MaterialEnvelope.KeyMaterial key = new MaterialEnvelope.KeyMaterial("test-keys", "k1", new javax.crypto.spec.SecretKeySpec(new byte[32], "AES"));
        final MaterialProtection protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("workspace-effects", trust.scopeContext()), key, MaterialEnvelope.KeyRing.of(key));
        WorkspaceTarget originalTarget;
        byte[] creationBytes;
        final AtomicInteger targetReads = new AtomicInteger();
        final AtomicInteger permissionReads = new AtomicInteger();
        final AtomicBoolean permitted = new AtomicBoolean(true);
        final String raw = "{\"path\":\"A.java\",\"content\":\"" + "x".repeat(5000) + "\"}";

        Fixture() throws Exception {
            base = EffectiveProfile.withSessionForks(ProfileReaderV1.readEffective(bytes("readonly-profile"), 1_048_576),
                    EffectiveProfile.ForkLimits.standard());
            profile = EffectiveProfile.withWorkspaceOperations(base, 2);
            var oldRelease = ReleaseManifest.read(bytes("release"));
            var oldTool = (PgWriteToolBinding) oldRelease.toolBindings().get("refund");
            var oldResource = (PgResourceContract) oldRelease.resourceContracts().get("orders");
            var workspace = new WorkspaceToolBinding(WorkspaceToolBinding.Operation.MUTATION, oldTool.contract(),
                    oldTool.implementation(), oldTool.prepareImplementation(), oldTool.queryImplementation(), oldTool.inputSchema(),
                    oldTool.outputSchema(), "workspace");
            release = new ReleaseManifest(oldRelease.definition(), oldRelease.executionArtifacts(), oldRelease.modelBindings(),
                    Map.of("workspace", workspace), oldRelease.policies(), oldRelease.codecs(), oldRelease.runtimeContract(),
                    Map.of("workspace", new WorkspaceResourceContract(oldResource.resolver(), oldResource.contract(), digest('2'))),
                    oldRelease.credentialSlots());
            var oldBinding = SessionBinding.read(bytes("binding"));
            Map<String, ResolvedModelBinding> models = new LinkedHashMap<>();
            oldBinding.modelBindings().forEach((id, m) -> models.put(id, new ResolvedModelBinding(m.modelSlot(), m.endpointUri(),
                    m.endpointAuthorityId(), m.accountId(), m.credentialSlot(), m.credentialRef(),
                    release.credentialSlots().get(m.credentialSlot()).resolverContract().content().digest(), m.audience())));
            binding = new SessionBinding(oldBinding.sessionRef(), release.digest(), Map.of(), models,
                    profile.digest(), oldBinding.resolvedDefaults(), oldBinding.boundAt());
            original = new CommandIntentInput.Submit(binding.sessionRef(),
                    new CommandIntentInput.IntentActor("users", "A", CommandIntentInput.ActorKind.HUMAN),
                    new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(List.of(MessageContent.text("Edit A.java")), Optional.empty()),
                            Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
            var oldCommand = CommandMaterial.read(bytes("submit"));
            var request = CommandIntentCodec.encodeRequest(original);
            var content = oldCommand.requestContent();
            command = new CommandMaterial(oldCommand.commandRef(), oldCommand.kind(), CommandIntentCodec.encode(original).digest(),
                    trust.digest(), binding.digest(), new SchemaContent(content.schemaId(), content.schemaRevision(), content.codecId(),
                    new Blob(request.digest(), request.bytes().length, content.content().mediaType())), oldCommand.acceptedAt(), oldCommand.sourceVisibilityRevision());
            var oldStep = StepMaterial.read(bytes("step"));
            RunRef run = new RunRef(((EffectiveProfile.PgExecution) profile.value().execution()).transactionDomainRef(), oldStep.stepRef().runRef().runId());
            step = new StepMaterial(new StepRef(run, oldStep.stepRef().stepId()), oldStep.turnRef(), command.commandRef(), command.digest(), trust.digest(),
                    binding.digest(), release.digest(), oldStep.committedHistoryHead(), oldStep.contextManifest(), oldStep.effectiveConversation(),
                    oldStep.selectedModelBinding(), List.of("workspace"), oldStep.providerOptions(), oldStep.runtimeAttestationRef(), oldStep.sourceVisibilityRevision());
            var old = PreparedCall.read(bytes("prepared")).source();
            byte[] input = raw.getBytes(StandardCharsets.UTF_8);
            var source = new PreparedOperationSource(old.turnRef(), command.commandRef(), new OccurrenceRef(run, old.occurrenceRef().effectId()), step.digest(), trust.digest(),
                    binding.digest(), release.digest(), old.sourceToolCallId(), "workspace", new SchemaContent(old.sourceInput().schemaId(),
                    old.sourceInput().schemaRevision(), old.sourceInput().codecId(), new Blob("sha256:" + EvidenceDigests.sha256(input), input.length, "application/json")),
                    "workspace", policy.digest(), old.preparedAt(), old.expiresAt(), old.sourceVisibilityRevision());
            target = new WorkspaceTarget(source.turnRef().sessionRef(), "00000000-0000-0000-0000-000000000001",
                    "00000000-0000-0000-0000-000000000002", digest('1'), digest('2'));
            call = new PreparedWorkspaceMutation(source, target, digest('3'), List.of(new PreparedWorkspaceMutation.FileChange("A.java",
                    new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT, Optional.empty(), Set.of()),
                    new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR,
                            Optional.of(new Blob(digest('4'), 5, "application/octet-stream")), Set.of()))), List.of());
            originalTarget = target;
            retained.put(call.digest(), call.bytes()); retained.put(binding.digest(), binding.bytes());
            retained.put(step.digest(), step.bytes()); retained.put(command.digest(), command.bytes());
            retained.put(trust.digest(), trust.bytes()); retained.put(release.digest(), release.bytes());
            retained.put(policy.digest(), policy.bytes());
            retained.put(command.requestContent().content().digest(), CommandIntentCodec.encodeRequest(original).bytes());
            for (Material material : List.of(call, binding, step, command, trust, release, policy)) schemas.put(material.digest(), material.schema());
            schemas.put(command.requestContent().content().digest(), "opaque-bytes/v1");
            creationBytes = CommandReceiptCodec.encode(CommandReceipt.of(CommandRef.of("parent-scope", "create"),
                    CommandReceipt.Kind.CREATE_SESSION, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, digest('8')), 1,
                    trust.acceptedAt(), profile, CommandReceipt.SessionCreated.of(binding.sessionRef()))).bytes();
        }



        SessionContractSettings settings() {
            var resolver = new InteractionMaterialResolver() {
                public PreparedCall preparedCall(String ref) { throw new AssertionError("No PG resolver for Workspace"); }
                public CommandTrust commandTrust(String ref) { throw new AssertionError("Trust must come from retained original"); }
                public PreparedCallView.Implementation implementation(PreparedCall value) { throw new AssertionError(); }
                public WorkspaceTarget originalWorkspaceTarget(PreparedOperationSource original, String slot) {
                    assertEquals(call.source(), original); assertEquals("workspace", slot); targetReads.incrementAndGet(); return originalTarget;
                }
            };
            var disclosure = new EffectDisclosure() {
                public String viewRef(TrustedOwner viewer) { return digest('7'); }
                public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall p) { throw new AssertionError("Workspace cannot use PG policy"); }
                public boolean permitsOperation(TrustedOwner viewer, TurnRef turn, PreparedOperation p) {
                    assertEquals("viewer", viewer.actor().subjectId()); assertEquals(call, p); assertEquals(call.source().turnRef(), turn);
                    permissionReads.incrementAndGet(); return permitted.get();
                }
            };
            return new SessionContractSettings(profile, release.digest(), "workspace-effects", 1, 1, 1,
                    ref -> Optional.empty(), (actor, owner, action) -> false, InteractionAuthorization.DENY, resolver, Optional.of(protection), disclosure);
        }
        PostgresSessionEffects effects() { return new PostgresSessionEffects("domain", settings(), ignored -> Optional.empty()); }
        Connection connection() {
            return proxy(Connection.class, (p, method, args) -> {
                if (!method.getName().equals("prepareStatement")) throw new AssertionError(method);
                String sql = (String) args[0]; var parameters = new HashMap<Integer, Object>();
                return proxy(PreparedStatement.class, (statement, operation, values) -> switch (operation.getName()) {
                    case "setObject", "setString" -> { parameters.put((Integer) values[0], values[1]); yield null; }
                    case "close", "setQueryTimeout" -> null;
                    case "executeQuery" -> {
                        Map<Object, Object> row = new HashMap<>();
                        if (sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                            assertEquals("workspace-effects", parameters.get(1));
                            byte[] data = retained.get("sha256:" + parameters.get(2)); assertNotNull(data, parameters.toString());
                            String schema = schemas.get("sha256:" + parameters.get(2)); assertNotNull(schema);
                            row.put(1, MaterialEnvelope.seal(data, schema, protection.identity(), key));
                            row.put(2, PostgresMaterialStorage.ENVELOPE); row.put(3, schema);
                        } else if (sql.startsWith("SELECT schema_id FROM cfa_durable_material_root")) {
                            assertEquals(binding.sessionRef().scope(), parameters.get(1)); assertEquals("TURN", parameters.get(2));
                            assertEquals(call.source().turnRef().turnId(), parameters.get(3)); assertEquals("workspace-effects", parameters.get(4));
                            assertEquals(release.digest().substring(7), parameters.get(5)); row.put(1, release.schema());
                        } else if (sql.startsWith("SELECT h.profile_ref,h.release_ref")) {
                            assertEquals("domain", parameters.get(1)); assertEquals(binding.sessionRef().sessionId(), parameters.get(2));
                            assertEquals(binding.sessionRef().scope(), parameters.get(3)); assertEquals(call.source().turnRef().turnId(), parameters.get(4));
                            row.put("run_id", call.source().occurrenceRef().runRef().runId()); row.put("submit_command_id", command.commandRef().commandId());
                            row.put("release_ref", release.digest().substring(7)); row.put("profile_ref", profile.digest().substring(7));
                            row.put("session_binding_ref", binding.digest().substring(7));
                            row.put("accepted_at", Timestamp.from(command.acceptedAt())); row.put("receipt_bytes", creationBytes);
                            row.put("receipt_digest", EvidenceDigests.sha256(creationBytes)); row.put("create_command_id", "create");
                            row.put("create_scope_ref", "parent-scope"); row.put("create_kind", "CREATE_SESSION");
                            byte[] intent = CommandIntentCodec.encode(original).bytes(); row.put("intent_bytes", intent);
                            row.put("intent_digest", EvidenceDigests.sha256(intent)); row.put("intent_schema", CommandIntentCodec.INTENT_VERSION);
                        } else throw new AssertionError(sql);
                        AtomicInteger cursor = new AtomicInteger();
                        yield proxy(ResultSet.class, (result, column, indexes) -> switch (column.getName()) {
                            case "next" -> cursor.getAndIncrement() == 0;
                            case "close" -> null;
                            case "getBytes", "getString", "getTimestamp" -> row.get(indexes[0]);
                            default -> throw new AssertionError(column);
                        });
                    }
                    default -> throw new AssertionError(operation);
                });
            });
        }
    }


    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
    private static byte[] bytes(String name) throws Exception {
        try (var input = PostgresWorkspaceEffectsTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input).readAllBytes();
        }
    }
}
