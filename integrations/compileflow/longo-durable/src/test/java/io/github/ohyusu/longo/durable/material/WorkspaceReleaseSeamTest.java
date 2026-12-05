package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Structural seams only; no artifact, current grant, native observation or target execution is authenticated here. */
class WorkspaceReleaseSeamTest {
    @Test void currentReleaseSchemaRetainsWorkspaceAndReviewedCapabilities() throws Exception {
        byte[] original = bytes("release");
        assertArrayEquals(original, ReleaseManifest.read(original).bytes());
        var release = release();
        assertEquals(ReleaseManifest.SCHEMA, release.schema());
        assertEquals(release, ReleaseManifest.read(release.bytes(), release.digest()));
        MaterialJoins.release(release);
        var reviewed = SkillMaterialClosureTest.reviewed(release);
        assertEquals(ReleaseManifest.SCHEMA, reviewed.schema());
        assertEquals(reviewed, ReleaseManifest.read(reviewed.bytes(), reviewed.digest()));
        MaterialJoins.release(reviewed);
        var fields = new LinkedHashMap<>(release.fields());
        for (String schema : List.of("compileflow-agent.release/v2", "compileflow-agent.release/v3", "compileflow-agent.release/v999")) {
            fields.put("schema", schema);
            assertThrows(IllegalArgumentException.class, () -> ReleaseManifest.read(MaterialValues.encode(fields).bytes()));
        }
    }

    @Test void workspaceBindingCannotUseRefundRecoveryOrUnregisteredResource() throws Exception {
        var release = release();
        var tool = (WorkspaceToolBinding) release.toolBindings().get("workspace");
        var fields = new LinkedHashMap<>(tool.fields());
        fields.put("recoveryKind", "QUERY_ORIGINAL_PERMANENT_RECEIPT");
        assertThrows(IllegalArgumentException.class, () -> WorkspaceToolBinding.read(MaterialValues.encode(fields).bytes(), null));
        var unknownFields = new LinkedHashMap<>(tool.fields()); unknownFields.put("kind", "WORKSPACE_PLUGIN");
        byte[] unknown = MaterialValues.encode(unknownFields).bytes();
        assertThrows(IllegalArgumentException.class, () -> WorkspaceToolBinding.read(unknown, null));
        var old = ReleaseManifest.read(bytes("release"));
        var wrong = new ReleaseManifest(release.definition(), release.executionArtifacts(), release.modelBindings(),
                release.toolBindings(), release.policies(), release.codecs(), release.runtimeContract(),
                Map.of("workspace", old.resourceContracts().get("orders")), release.credentialSlots());
        assertThrows(IllegalArgumentException.class, () -> MaterialJoins.release(wrong));
    }

    @Test void closurePinsAllImplementationsAndPrivateCommandBytesWithoutReadingOrExecutingThem() throws Exception {
        var release = release();
        var tool = (WorkspaceToolBinding) release.toolBindings().get("workspace");
        assertTrue(MaterialClosure.implementations(release).containsAll(List.of(tool.implementation(),
                tool.prepareImplementation(), tool.observeImplementation())));
        var mutation = mutation(release);
        var stdin = blob('4', 5);
        var environment = new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA, 1,
                "workspace-private-json-v1", blob('5', 7));
        var runner = new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.RUNNER_SCHEMA, 1,
                "workspace-private-json-v1", blob('6', 9));
        var command = new PreparedWorkspaceCommand(mutation.source(), mutation.target(), mutation.expectedWorkspaceDigest(),
                new PreparedWorkspaceCommand.CommandSpecification("argv", List.of("javac", "A.java"), ".", stdin,
                        environment, runner, Duration.ofSeconds(2), Duration.ofSeconds(1), "policy"));
        assertTrue(MaterialClosure.blobs(command).containsAll(List.of(command.source().sourceInput().content(),
                stdin, environment.content(), runner.content())));
        assertTrue(MaterialClosure.blobs(mutation).contains(mutation.changes().get(0).after().content().orElseThrow()));
        var refs = MaterialClosure.directReferences(command, release);
        assertTrue(refs.contains(new MaterialReference(release.digest(), MaterialReference.Kind.TYPED_MATERIAL,
                "release", Optional.of(ReleaseManifest.SCHEMA))));
        assertTrue(refs.stream().anyMatch(r -> r.role().equals("workspace-plan") && r.digest().equals(command.target().planDigest())));
        assertFalse(refs.stream().anyMatch(r -> r.role().equals("sql-template") || r.role().equals("intent")));
        assertThrows(IllegalArgumentException.class, () -> MaterialClosure.directReferences(command, ReleaseManifest.read(bytes("release"))));
    }

    @Test void sharedApprovalKeepsOriginalResponseAndWaitJoinsForWorkspace() throws Exception {
        var f = new ApprovalFixture();
        f.join(f.prepared, f.selection);
        var originalBinding = SessionBinding.read(bytes("binding"));
        assertThrows(IllegalArgumentException.class, () -> MaterialJoins.approval(f.approval, f.prepared, f.trust,
                f.response, originalBinding, f.original, f.nativeEvidence, f.selection));
        var wrongBinding = PreparedOperations.read(new String(f.prepared.bytes(), StandardCharsets.UTF_8)
                .replace(f.binding.digest(), originalBinding.digest()).getBytes(StandardCharsets.UTF_8), null);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> f.join(wrongBinding, f.selection))
                .getMessage().contains("approved Session binding"));
        var wrongRelease = PreparedOperations.read(new String(f.prepared.bytes(), StandardCharsets.UTF_8)
                .replace(f.release.digest(), originalBinding.releaseRef()).getBytes(StandardCharsets.UTF_8), null);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> f.join(wrongRelease, f.selection))
                .getMessage().contains("approved Session Release"));
        var altered = new PreparedWorkspaceMutation(f.prepared.source(), f.prepared.target(), digest('9'),
                f.prepared.changes(), f.prepared.createdDirectories());
        assertThrows(IllegalArgumentException.class, () -> f.join(altered, f.selection));
        var s = f.selection;
        var wrong = new ApprovalBinding(s.interactionRef(), s.requestRevision(), s.runRef(), s.sourceRef(), s.requestRef(),
                s.preparedCallRef(), s.responseCommandRef(), s.decisionRef(), s.waitId(), s.waitOccurrenceSequence() + 1, s.nativeResultDigest());
        assertThrows(IllegalArgumentException.class, () -> f.join(f.prepared, wrong));
    }

    @Test void adoptionClosureUsesExactPreparedSchemaAndRejectsSubstitution() throws Exception {
        var f = new ApprovalFixture();
        for (Material material : List.of(f.approval, f.nativeEvidence)) {
            var refs = MaterialClosure.directReferences(material, f.release, f.prepared);
            assertTrue(refs.contains(new MaterialReference(f.prepared.digest(), MaterialReference.Kind.TYPED_MATERIAL,
                    "prepared", Optional.of(f.prepared.schema()))));
            assertThrows(IllegalArgumentException.class, () -> MaterialClosure.directReferences(material, f.release,
                    PreparedCall.read(bytes("prepared"))));
        }
    }

    private static ReleaseManifest release() throws Exception {
        var old = ReleaseManifest.read(bytes("release"));
        var tool = (PgWriteToolBinding) old.toolBindings().get("refund");
        var resource = (PgResourceContract) old.resourceContracts().get("orders");
        var workspace = new WorkspaceToolBinding(WorkspaceToolBinding.Operation.MUTATION, tool.contract(),
                tool.implementation(), tool.prepareImplementation(), tool.queryImplementation(), tool.inputSchema(),
                tool.outputSchema(), "workspace");
        return new ReleaseManifest(old.definition(), old.executionArtifacts(), old.modelBindings(), Map.of("workspace", workspace),
                old.policies(), old.codecs(), old.runtimeContract(), Map.of("workspace",
                new WorkspaceResourceContract(resource.resolver(), resource.contract(), digest('2'))), old.credentialSlots());
    }

    private static PreparedWorkspaceMutation mutation(ReleaseManifest release) throws Exception {
        var old = PreparedCall.read(bytes("prepared"));
        var source = PreparedCall.read(new String(old.bytes(), StandardCharsets.UTF_8)
                .replace(old.source().releaseRef(), release.digest())
                .replace(old.source().sessionBindingRef(), workspaceBinding(release).digest()).getBytes(StandardCharsets.UTF_8)).source();
        var target = new WorkspaceTarget(source.turnRef().sessionRef(), "00000000-0000-0000-0000-000000000001",
                "00000000-0000-0000-0000-000000000002", digest('1'), digest('2'));
        return new PreparedWorkspaceMutation(source, target, digest('3'), List.of(new PreparedWorkspaceMutation.FileChange(
                "A.java", new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT, Optional.empty(), Set.of()),
                new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR, Optional.of(blob('a', 11)), Set.of()))), List.of());
    }

    private static SessionBinding workspaceBinding(ReleaseManifest release) throws Exception {
        var old = SessionBinding.read(bytes("binding"));
        return new SessionBinding(old.sessionRef(), release.digest(), old.resourceBindings(), old.modelBindings(),
                old.effectiveProfileDigest(), old.resolvedDefaults(), old.boundAt());
    }

    private static final class ApprovalFixture {
        final ReleaseManifest release = release();
        final PreparedWorkspaceMutation prepared = mutation(release);
        final SessionBinding binding = workspaceBinding(release);
        final CommandTrust trust = CommandTrust.read(bytes("trustB"));
        final CommandIntentInput.Respond original;
        final CommandMaterial response;
        final NativeAdoptionEvidence nativeEvidence;
        final ApprovalFact approval;
        final ApprovalBinding selection;

        ApprovalFixture() throws Exception {
            var oldPrepared = PreparedCall.read(bytes("prepared"));
            var oldApproval = ApprovalFact.read(bytes("approval"));
            var oldResponse = CommandMaterial.read(bytes("response"));
            original = new CommandIntentInput.Respond(oldApproval.interactionRef(),
                    new CommandIntentInput.IntentActor("users", "B", CommandIntentInput.ActorKind.HUMAN),
                    new CommandIntentInput.RespondRequest(4, new CommandIntentInput.Approve(prepared.digest())), Optional.empty());
            var request = CommandIntentCodec.encodeRequest(original);
            var content = oldResponse.requestContent();
            response = new CommandMaterial(oldResponse.commandRef(), oldResponse.kind(), CommandIntentCodec.encode(original).digest(),
                    oldResponse.trustRef(), binding.digest(), new SchemaContent(content.schemaId(), content.schemaRevision(),
                    content.codecId(), new Blob(request.digest(), request.bytes().length, content.content().mediaType())),
                    oldResponse.acceptedAt(), oldResponse.sourceVisibilityRevision());
            var oldNative = NativeAdoptionEvidence.read(bytes("native"));
            nativeEvidence = NativeAdoptionEvidence.read(new String(oldNative.bytes(), StandardCharsets.UTF_8)
                    .replace(oldPrepared.digest(), prepared.digest()).getBytes(StandardCharsets.UTF_8));
            approval = ApprovalFact.read(new String(oldApproval.bytes(), StandardCharsets.UTF_8)
                    .replace(oldPrepared.digest(), prepared.digest()).replace(oldResponse.digest(), response.digest())
                    .replace(oldNative.digest(), nativeEvidence.digest()).getBytes(StandardCharsets.UTF_8));
            var n = nativeEvidence;
            selection = new ApprovalBinding(n.interactionRef(), 4, n.runRef(), n.sourceRef(), n.requestRef(), n.preparedCallRef(),
                    n.commandRef(), n.decisionRef(), n.waitId(), n.waitOccurrenceSequence(), n.observedResultDigest());
        }

        void join(PreparedOperation operation, ApprovalBinding selected) {
            MaterialJoins.approval(approval, operation, trust, response, binding, original, nativeEvidence, selected);
        }
    }

    private static Blob blob(char c, long size) { return new Blob(digest(c), size, "application/octet-stream"); }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
    private static byte[] bytes(String name) throws Exception {
        try (var input = WorkspaceReleaseSeamTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input).readAllBytes();
        }
    }
}
