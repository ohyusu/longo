package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.workspace.PatchJournal;
import io.github.ohyusu.longo.code.workspace.PreparedFilePatch;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.ManagedWorkspaceHost;
import io.github.ohyusu.longo.durable.postgres.VerifiedWorkspaceDispatch;
import io.github.ohyusu.longo.durable.postgres.VerifiedWorkspaceReconciliation;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Fixed first-party exact UTF-8 file replacement over the original Product W and file journal. */
final class ManagedWorkspaceFileAdapter {
    static final String INPUT_SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["path","expectedSha256","content"],
             "properties":{"path":{"type":"string","minLength":1,"maxLength":4096},
             "expectedSha256":{"type":"string","pattern":"^(absent|[a-f0-9]{64})$"},
             "content":{"type":"string","maxLength":1048576}}}
            """;

    /** Private immutable material store shared with the registered Host's content resolver. */
    interface Materials {
        void retain(String digest, byte[] bytes);
        byte[] read(String digest);
    }

    private final WorkspaceExecutionResources resources;
    private final String resourceSlot;
    private final String toolName;
    private final Materials materials;
    private final Clock clock;
    private final Duration retention;
    private final FaultInjector faults;

    ManagedWorkspaceFileAdapter(WorkspaceExecutionResources resources, String resourceSlot, String toolName,
            Materials materials, Clock clock, Duration retention, FaultInjector faults) {
        this.resources = Objects.requireNonNull(resources);
        this.resourceSlot = io.github.ohyusu.longo.api.wire.WireScalars.opaqueRef(resourceSlot, "resourceSlot");
        this.toolName = Objects.requireNonNull(toolName);
        this.materials = Objects.requireNonNull(materials); this.clock = Objects.requireNonNull(clock);
        this.retention = Objects.requireNonNull(retention); this.faults = Objects.requireNonNull(faults);
        if (retention.isNegative() || retention.isZero()) throw new IllegalArgumentException("Positive retained artifact duration required");
    }

    WorkspaceTarget originalTarget(PreparedOperationSource original, String selectedSlot) {
        requireSlot(selectedSlot);
        return target(resources.historical(original.turnRef().sessionRef()));
    }

    /** Only called outside the original PG transaction; restart bootstrap also uses this explicit preload. */
    WorkspaceTarget prepareTarget(PreparedOperationSource original, String selectedSlot) {
        requireSlot(selectedSlot);
        return target(resources.resolveRetained(original.turnRef().sessionRef()).toCompletableFuture().join());
    }

    PreparedWorkspaceMutation prepare(ManagedWorkspaceHost.Preparation original) {
        requireSlot(original.source().resourceBindingId());
        if (!original.sourceCall().toolName().equals(toolName) || !(original.sourceCall().input() instanceof ToolInput.Json))
            throw new IllegalArgumentException("workspace.fixed-file-tool-required");
        String raw = original.sourceCall().input().raw();
        io.github.ohyusu.longo.api.wire.WireScalars.unicode(raw, "toolInput", 1024 * 1024);
        var object = StrictJsonReader.read(raw.getBytes(StandardCharsets.UTF_8), 1024 * 1024).root();
        if (!object.members().keySet().equals(Set.of("path", "expectedSha256", "content")))
            throw new IllegalArgumentException("workspace.closed-file-input-required");
        String path = text(object, "path"), expected = text(object, "expectedSha256"), content = text(object, "content");
        if (!expected.matches("absent|[a-f0-9]{64}")) throw new IllegalArgumentException("workspace.exact-before-required");
        var binding = resources.resolveOriginal(original.source().turnRef().sessionRef(), WorkspaceExecutionResources.Access.PREPARE_MUTATION)
                .toCompletableFuture().join();
        if (!target(binding).equals(original.target())) throw new IllegalStateException("workspace.original-target-mismatch");
        var proposal = resources.withPreparedObservation(binding, WorkspaceExecutionResources.Access.PREPARE_MUTATION, paths -> {
            var before = PreparedFilePatch.readImage(paths, path);
            if (!before.sha256().equals(expected)) throw new IllegalStateException("workspace.file-before-changed");
            var permissions = before.exists() ? before.permissions() : Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            var after = PreparedFilePatch.Image.regular(content.getBytes(StandardCharsets.UTF_8), permissions);
            var patch = PreparedFilePatch.prepare(paths, List.of(new PreparedFilePatch.Change(path, before, after)));
            var tree = WorkspaceEvidence.captureTree(paths, resources.artifactRoot(binding), FaultInjector.NONE);
            if (!tree.complete()) throw new IllegalStateException("workspace.original-tree-unavailable");
            return new Proposal(patch, "sha256:" + tree.digest());
        }).toCompletableFuture().join();
        // Content retention is outside the pure filesystem observation. It does not execute the proposed mutation.
        var changes = proposal.patch.changes().stream().map(change -> new PreparedWorkspaceMutation.FileChange(change.path(),
                retain(change.before()), retain(change.after()))).toList();
        var prepared = new PreparedWorkspaceMutation(original.source(), original.target(), proposal.workspaceDigest, changes,
                proposal.patch.createdDirectories());
        PreparedCallSource.verify(prepared, original.sourceCall());
        return prepared;
    }

    ToolResult execute(VerifiedWorkspaceDispatch<PreparedWorkspaceMutation> dispatch) {
        Objects.requireNonNull(dispatch);
        var p = dispatch.prepared();
        requireSlot(p.source().resourceBindingId());
        if (EffectInvocation.current().orElse(null) != dispatch.nativeInvocation())
            throw new IllegalStateException("workspace.native-dispatch-required");
        var binding = resources.resolveOriginal(p.source().turnRef().sessionRef(), WorkspaceExecutionResources.Access.APPLY_MUTATION)
                .toCompletableFuture().join();
        if (!target(binding).equals(p.target())) throw new IllegalStateException("workspace.original-target-mismatch");
        var actual = dispatch.invocationAuthority().occurrenceRef();
        var operation = resources.operation(binding, actual.runRef().transactionDomainRef(), actual.runRef().runId(), actual.effectId(), p.digest());
        Instant deadline = List.of(dispatch.deadline(), p.source().expiresAt(), dispatch.budget().deadlineAt(),
                dispatch.invocationAuthority().leaseUntilAtClaim()).stream().min(Comparator.naturalOrder()).orElseThrow();
        Runnable guard = () -> {
            if (Thread.currentThread().isInterrupted() || !clock.instant().isBefore(deadline)
                    || EffectInvocation.current().orElse(null) != dispatch.nativeInvocation())
                throw new IllegalStateException("workspace.original-dispatch-no-longer-active");
        };
        try {
            return result(resources.applyPrepared(binding, operation, dispatch.invocation(), retained(p), p.expectedWorkspaceDigest(),
                    guard, clock, retention, faults).toCompletableFuture().join());
        } catch (RuntimeException unconfirmed) {
            return ToolResult.unknown("WORKSPACE_OUTCOME_UNKNOWN", "Original file operation is not confirmed; observation is required");
        }
    }

    EffectReconcileOutcome<ToolResult> observe(VerifiedWorkspaceReconciliation<PreparedWorkspaceMutation> reconciliation) {
        Objects.requireNonNull(reconciliation);
        var p = reconciliation.prepared(); requireSlot(p.source().resourceBindingId());
        if (EffectInvocation.current().orElse(null) != reconciliation.invocationAuthority())
            throw new IllegalStateException("workspace.native-reconciliation-required");
        try {
            var binding = resources.resolveRetained(p.source().turnRef().sessionRef()).toCompletableFuture().join();
            if (!target(binding).equals(p.target())) throw new IllegalStateException("workspace.original-target-mismatch");
            var actual = reconciliation.invocationAuthority();
            var operation = resources.operation(binding, p.source().occurrenceRef().runRef().transactionDomainRef(),
                    actual.runId(), actual.effectId(), p.digest());
            var observed = resources.observePrepared(binding, operation, reconciliation.invocation(), retained(p)).toCompletableFuture().join();
            return observed.outcome() == PatchJournal.PreparedOutcome.COMPLETED
                    ? new EffectReconcileOutcome.ConfirmedResult<>(result(observed)) : new EffectReconcileOutcome.StillUnknown<>();
        } catch (RuntimeException unconfirmed) { return new EffectReconcileOutcome.StillUnknown<>(); }
    }

    private PreparedWorkspaceMutation.FileState retain(PreparedFilePatch.Image image) {
        if (!image.exists()) return new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT, Optional.empty(), Set.of());
        byte[] bytes = image.bytes(); String digest = "sha256:" + image.sha256(); materials.retain(digest, bytes.clone());
        return new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR,
                Optional.of(new Blob(digest, bytes.length, "application/octet-stream")), image.permissions());
    }
    private PreparedFilePatch retained(PreparedWorkspaceMutation p) {
        return PreparedFilePatch.retained(p.changes().stream().map(change ->
                new PreparedFilePatch.Change(change.path(), read(change.before()), read(change.after()))).toList(), p.createdDirectories());
    }
    private PreparedFilePatch.Image read(PreparedWorkspaceMutation.FileState state) {
        if (state.kind() == PreparedWorkspaceMutation.FileKind.ABSENT) return PreparedFilePatch.Image.absent();
        var blob = state.content().orElseThrow();
        if (blob.byteLength() > PreparedFilePatch.MAX_FILE_BYTES) throw new IllegalStateException("workspace.file-material-too-large");
        byte[] bytes = Objects.requireNonNull(materials.read(blob.digest())).clone();
        if (bytes.length != blob.byteLength() || !("sha256:" + WorkspaceResourceDocuments.digest(bytes)).equals(blob.digest()))
            throw new IllegalStateException("workspace.original-file-material-mismatch");
        return PreparedFilePatch.Image.regular(bytes, state.permissions());
    }
    private static ToolResult result(PatchJournal.PreparedObservation observed) {
        if (observed.outcome() != PatchJournal.PreparedOutcome.COMPLETED)
            return ToolResult.unknown("WORKSPACE_OUTCOME_UNKNOWN", "Original file operation is not confirmed; it will not be rerun");
        return ToolResult.successJson(new String(WorkspaceResourceDocuments.encode(Map.of("preparedCallRef", observed.preparedCallRef(),
                "occurrenceDigest", observed.occurrenceDigest(), "journalState", observed.journalState(),
                "payloadDigest", observed.payloadDigest()), 4096), StandardCharsets.UTF_8));
    }
    private void requireSlot(String selected) { if (!resourceSlot.equals(selected)) throw new IllegalStateException("workspace.registered-slot-mismatch"); }
    private static WorkspaceTarget target(WorkspaceExecutionResources.Binding binding) {
        return new WorkspaceTarget(binding.sessionRef(), binding.storeId().toString(), binding.resourceOperationId().toString(), binding.planDigest(), binding.executionDomainRef());
    }
    private static String text(RawJsonValue.ObjectValue object, String key) {
        if (!(object.members().get(key) instanceof RawJsonValue.StringValue value)) throw new IllegalArgumentException("workspace.text-input-required");
        return value.value();
    }
    private record Proposal(PreparedFilePatch patch, String workspaceDigest) { }
}
