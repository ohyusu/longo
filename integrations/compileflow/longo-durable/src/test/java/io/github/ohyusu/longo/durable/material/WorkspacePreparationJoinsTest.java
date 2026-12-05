package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedWorkspaceView;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.session.InteractionMaterialResolver;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Causal/material joins only; native adoption and live target authorization require their original owners. */
class WorkspacePreparationJoinsTest {
    @Test void workspacePreparationUsesOriginalSessionAndPublishedDomainWithoutRefundMetadata() throws Exception {
        var f = new Fixture();
        assertTrue(f.original.request().input().metadata().isEmpty());
        assertTrue(f.binding.resourceBindings().isEmpty());
        SessionBindingResolver.Prepared.validateBindings(f.release, Map.of(), f.binding.modelBindings(), f.binding.resolvedDefaults());
        f.verify(f.call, f.target, f.profile);
        assertThrows(IllegalArgumentException.class, () -> f.verify(f.call, f.target, f.base));
        assertThrows(IllegalArgumentException.class, () -> SessionBindingResolver.Prepared.validateBindings(f.release,
                SessionBinding.read(bytes("binding")).resourceBindings(), f.binding.modelBindings(), f.binding.resolvedDefaults()));
    }

    @Test void substitutedStorePlanOrExecutionDomainCannotPassAnOriginalTargetJoin() throws Exception {
        var f = new Fixture();
        var t = f.target;
        for (WorkspaceTarget substitute : List.of(
                new WorkspaceTarget(t.sessionRef(), "00000000-0000-0000-0000-000000000099", t.resourceOperationId(), t.planDigest(), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), t.resourceOperationId(), digest('9'), t.executionDomainRef()),
                new WorkspaceTarget(t.sessionRef(), t.storeId(), t.resourceOperationId(), t.planDigest(), digest('9')))) {
            assertThrows(IllegalArgumentException.class, () -> f.verify(f.call, substitute, f.profile));
            var changed = new PreparedWorkspaceMutation(f.call.source(), substitute, f.call.expectedWorkspaceDigest(),
                    f.call.changes(), f.call.createdDirectories());
            assertThrows(IllegalArgumentException.class, () -> f.verify(changed, f.target, f.profile));
        }
    }

    @Test void originalSourceInputIsExactAndWorkspaceMayExceedTheRefundInputBound() throws Exception {
        var f = new Fixture();
        assertTrue(f.raw.length() > 4096);
        var original = new ToolCall(ToolCallId.of(f.call.source().sourceToolCallId()), "workspace", f.raw);
        PreparedCallSource.verify(f.call, original);
        assertThrows(IllegalArgumentException.class, () -> PreparedCallSource.verify(f.call,
                new ToolCall(original.id(), "workspace", " " + f.raw)));
        assertThrows(IllegalArgumentException.class, () -> PreparedCallSource.verify(f.call,
                new ToolCall(ToolCallId.of("other-call"), "workspace", f.raw)));
        assertThrows(RuntimeException.class, () -> InteractionMaterialResolver.UNAVAILABLE.preparedOperation(f.call.digest()));
        assertThrows(RuntimeException.class, () -> InteractionMaterialResolver.UNAVAILABLE.originalWorkspaceTarget(f.call.source(), "workspace"));
    }

    @Test void publicProjectionRetainsOriginalApprovalAndExactFileStateWithoutReadingContent() throws Exception {
        var f = new Fixture();
        var interaction = InteractionRef.of(f.call.source().turnRef(), "interaction");
        var view = PreparedOperationViews.workspace(f.call, f.release, interaction, 3, f.call.source().expiresAt());
        assertEquals(f.call.digest(), view.preparedCallRef());
        assertEquals(f.release.digest(), view.implementation().releaseRef());
        assertEquals(f.target.planDigest(), view.target().planDigest());
        var mutation = assertInstanceOf(PreparedWorkspaceView.Mutation.class, view.operation());
        assertEquals(Set.of(), mutation.changes().get(0).after().permissions());
        assertEquals(f.call.changes().get(0).after().content().orElseThrow().digest(),
                mutation.changes().get(0).after().content().orElseThrow().digest());
        assertFalse(view.toString().contains("A.java"));
        var wrong = InteractionRef.of(TurnRef.of(interaction.turnRef().sessionRef(), "another-turn"), "interaction");
        assertThrows(IllegalArgumentException.class, () -> PreparedOperationViews.workspace(f.call, f.release, wrong, 3, f.call.source().expiresAt()));
        assertThrows(IllegalArgumentException.class, () -> PreparedOperationViews.workspace(f.call,
                ReleaseManifest.read(bytes("release")), interaction, 3, f.call.source().expiresAt()));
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
            step = new StepMaterial(oldStep.stepRef(), oldStep.turnRef(), command.commandRef(), command.digest(), trust.digest(),
                    binding.digest(), release.digest(), oldStep.committedHistoryHead(), oldStep.contextManifest(), oldStep.effectiveConversation(),
                    oldStep.selectedModelBinding(), List.of("workspace"), oldStep.providerOptions(), oldStep.runtimeAttestationRef(), oldStep.sourceVisibilityRevision());
            var old = PreparedCall.read(bytes("prepared")).source();
            byte[] input = raw.getBytes(StandardCharsets.UTF_8);
            var source = new PreparedOperationSource(old.turnRef(), command.commandRef(), old.occurrenceRef(), step.digest(), trust.digest(),
                    binding.digest(), release.digest(), old.sourceToolCallId(), "workspace", new SchemaContent(old.sourceInput().schemaId(),
                    old.sourceInput().schemaRevision(), old.sourceInput().codecId(), new Blob(MaterialValues.sha(input), input.length, "application/json")),
                    "workspace", policy.digest(), old.preparedAt(), old.expiresAt(), old.sourceVisibilityRevision());
            target = new WorkspaceTarget(source.turnRef().sessionRef(), "00000000-0000-0000-0000-000000000001",
                    "00000000-0000-0000-0000-000000000002", digest('1'), digest('2'));
            call = new PreparedWorkspaceMutation(source, target, digest('3'), List.of(new PreparedWorkspaceMutation.FileChange("A.java",
                    new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT, Optional.empty(), Set.of()),
                    new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR,
                            Optional.of(new Blob(digest('4'), 5, "application/octet-stream")), Set.of()))), List.of());
        }

        void verify(PreparedOperation operation, WorkspaceTarget originalTarget, EffectiveProfile effective) {
            MaterialJoins.preparedWorkspace(operation, step, command, trust, binding, release, original, effective, policy, originalTarget);
        }
    }

    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
    private static byte[] bytes(String name) throws Exception {
        try (var input = WorkspacePreparationJoinsTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            return Objects.requireNonNull(input).readAllBytes();
        }
    }
}
