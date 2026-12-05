package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedWorkspaceView;
import io.github.ohyusu.longo.api.session.PreparedBusinessView;
import java.time.Instant;
import java.util.Objects;

/** Fixed disclosure projection. Original association and current viewer permission are checked by the authority. @hidden */
public final class PreparedOperationViews {
    private PreparedOperationViews() {}

    public static PreparedWorkspaceView workspace(PreparedOperation original, ReleaseManifest release,
            InteractionRef interaction, long revision, Instant deadline) {
        Objects.requireNonNull(original);
        PreparedOperationSource source = original.source();
        MaterialValues.same(source.releaseRef(), release.digest(), "Workspace view Release");
        if (!(release.toolBindings().get(source.toolBindingId()) instanceof WorkspaceToolBinding tool)
                || !tool.kind().equals(original.kind())
                || !tool.resourceSlot().equals(source.resourceBindingId())
                || !(release.resourceContracts().get(tool.resourceSlot()) instanceof WorkspaceResourceContract resource)) {
            throw MaterialValues.invalid("Workspace view Tool association");
        }
        ArtifactReference artifact = release.executionArtifacts().classpath().stream()
                .filter(value -> value.artifactId().equals(tool.implementation().artifactId())).findFirst()
                .orElseThrow(() -> MaterialValues.invalid("Workspace implementation artifact"));
        var implementation = new PreparedWorkspaceView.Implementation(source.releaseRef(), source.toolBindingId(),
                artifact.content().digest(), tool.implementation().entrypoint(), tool.implementation().abi());
        WorkspaceTarget target;
        String expectedWorkspaceDigest;
        PreparedWorkspaceView.Operation operation;
        if (original instanceof PreparedWorkspaceMutation mutation) {
            target = mutation.target();
            expectedWorkspaceDigest = mutation.expectedWorkspaceDigest();
            operation = new PreparedWorkspaceView.Mutation(mutation.changes().stream()
                    .map(change -> new PreparedWorkspaceView.FileChange(change.path(), state(change.before()), state(change.after())))
                    .toList(), mutation.createdDirectories());
        } else if (original instanceof PreparedWorkspaceCommand command) {
            target = command.target();
            expectedWorkspaceDigest = command.expectedWorkspaceDigest();
            var c = command.command();
            operation = new PreparedWorkspaceView.Command(c.mode(), c.argv(), c.cwd(), reference(c.stdin()),
                    reference(c.environment().content()), reference(c.runner().content()), c.requestedTimeout(),
                    c.effectiveTimeout(), c.timeoutSource());
        } else {
            throw MaterialValues.invalid("Workspace prepared kind");
        }
        MaterialValues.same(target.executionDomainRef(), resource.executionDomainRef(), "Workspace view execution domain");
        MaterialValues.same(interaction.turnRef(), source.turnRef(), "Workspace view original Turn");
        return new PreparedWorkspaceView(interaction, revision, original.digest(), implementation,
                new PreparedWorkspaceView.Target(target.sessionRef(), target.storeId(), target.resourceOperationId(),
                        target.planDigest(), target.executionDomainRef()), expectedWorkspaceDigest, operation,
                source.expiresAt(), deadline);
    }

    public static PreparedBusinessView business(PreparedBusinessOperation original, ReleaseManifest release,
            InteractionRef interaction, long revision, Instant deadline) {
        var source = original.source();
        MaterialValues.same(source.releaseRef(), release.digest(), "business view Release");
        MaterialValues.same(source.turnRef(), interaction.turnRef(), "business view Turn");
        if (!(release.toolBindings().get(source.toolBindingId()) instanceof BusinessToolBinding tool))
            throw MaterialValues.invalid("business view Tool");
        ArtifactReference artifact = release.executionArtifacts().classpath().stream()
                .filter(value -> value.artifactId().equals(tool.implementation().artifactId())).findFirst()
                .orElseThrow(() -> MaterialValues.invalid("business implementation artifact"));
        var implementation = new PreparedBusinessView.Implementation(source.releaseRef(), source.toolBindingId(),
                artifact.content().digest(), tool.implementation().entrypoint(), tool.implementation().abi());
        var r = original.resource();
        return new PreparedBusinessView(interaction, revision, original.digest(), implementation,
                new PreparedBusinessView.Target(r.targetAuthorityId(), r.tenantId(), r.applicationId(), r.accountId(),
                        r.namespace(), r.kind(), r.resourceId()), original.operation().scope(),
                original.operation().businessKey(), "sha256:" + original.operation().intentDigest(),
                original.finalInput(), source.expiresAt(), deadline);
    }

    private static PreparedWorkspaceView.FileState state(PreparedWorkspaceMutation.FileState value) {
        return new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.valueOf(value.kind().name()),
                value.content().map(PreparedOperationViews::reference), value.permissions());
    }

    private static PreparedWorkspaceView.ContentReference reference(Blob value) {
        return new PreparedWorkspaceView.ContentReference(value.digest(), value.byteLength());
    }
}
