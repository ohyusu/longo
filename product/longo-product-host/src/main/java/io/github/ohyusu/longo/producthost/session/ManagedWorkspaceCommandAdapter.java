package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/** First-party retained command execution over the original Product W. No recovery path starts a process. */
final class ManagedWorkspaceCommandAdapter {
    static final String ENVIRONMENT_CODEC = "workspace-command-environment";
    static final String RUNNER_CODEC = "workspace-command-runner";
    private final WorkspaceExecutionResources resources;
    private final String resourceSlot;
    private final String toolName;
    private final ManagedWorkspaceFileAdapter.Materials materials;
    private final Function<WorkspaceTarget, ManagedWorkspaceCommandConfiguration> configurations;
    private final Clock clock;
    private final Duration retention;
    private final FaultInjector faults;

    /** Configurations resolve only already configured deployment mechanisms, without launching a probe or process. */
    ManagedWorkspaceCommandAdapter(WorkspaceExecutionResources resources, String resourceSlot, String toolName,
            ManagedWorkspaceFileAdapter.Materials materials,
            Function<WorkspaceTarget, ManagedWorkspaceCommandConfiguration> configurations,
            Clock clock, Duration retention, FaultInjector faults) {
        this.resources = Objects.requireNonNull(resources);
        this.resourceSlot = io.github.ohyusu.longo.api.wire.WireScalars.opaqueRef(resourceSlot, "resourceSlot");
        this.toolName = Objects.requireNonNull(toolName); this.materials = Objects.requireNonNull(materials);
        this.configurations = Objects.requireNonNull(configurations); this.clock = Objects.requireNonNull(clock);
        this.retention = Objects.requireNonNull(retention); this.faults = Objects.requireNonNull(faults);
        if (retention.isZero() || retention.isNegative()) throw new IllegalArgumentException("Positive command retention required");
    }

    WorkspaceTarget originalTarget(PreparedOperationSource original, String selectedSlot) {
        requireSlot(selectedSlot); return target(resources.historical(original.turnRef().sessionRef()));
    }
    WorkspaceTarget prepareTarget(PreparedOperationSource original, String selectedSlot) {
        requireSlot(selectedSlot);
        return target(resources.resolveRetained(original.turnRef().sessionRef()).toCompletableFuture().join());
    }

    PreparedWorkspaceCommand prepare(ManagedWorkspaceHost.Preparation original) {
        requireSlot(original.source().resourceBindingId());
        if (!original.sourceCall().toolName().equals(toolName) || !(original.sourceCall().input() instanceof ToolInput.Json input))
            throw new IllegalArgumentException("workspace.registered-command-tool-required");
        var binding = resources.resolveOriginal(original.source().turnRef().sessionRef(), WorkspaceExecutionResources.Access.PREPARE_COMMAND)
                .toCompletableFuture().join();
        if (!target(binding).equals(original.target())) throw new IllegalStateException("workspace.original-target-mismatch");
        var configuration = Objects.requireNonNull(configurations.apply(original.target()));
        var proposal = resources.withPreparedObservation(binding, WorkspaceExecutionResources.Access.PREPARE_COMMAND, paths -> {
            var spec = CommandTool.prepare(paths, input, configuration.preparationPolicy());
            var tree = WorkspaceEvidence.captureTree(paths, resources.artifactRoot(binding), FaultInjector.NONE);
            if (!tree.complete()) throw new IllegalStateException("workspace.original-tree-unavailable");
            return new Proposal(spec, "sha256:" + tree.digest());
        }).toCompletableFuture().join();
        var spec = proposal.spec();
        var environment = new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA, 1,
                ENVIRONMENT_CODEC, retain(WorkspaceResourceDocuments.encode(Map.of("environment", spec.environment()), 1024 * 1024), "application/json"));
        var runner = new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.RUNNER_SCHEMA, 1,
                RUNNER_CODEC, retain(WorkspaceResourceDocuments.encode(Map.of("originalCommandDigest", spec.originalCommandDigest(),
                        "originalWorkspace", spec.originalWorkspace(), "fingerprint", spec.runnerFingerprint(),
                        "configuration", spec.runnerConfiguration()), 65536), "application/json"));
        var command = new PreparedWorkspaceCommand.CommandSpecification(spec.mode(), spec.argv(), spec.cwd(),
                retain(spec.stdin(), "application/octet-stream"), environment, runner, spec.requestedTimeout(),
                spec.effectiveTimeout(), spec.timeoutSource());
        var prepared = new PreparedWorkspaceCommand(original.source(), original.target(), proposal.workspaceDigest(), command);
        PreparedCallSource.verify(prepared, original.sourceCall());
        return prepared;
    }

    ToolResult execute(VerifiedWorkspaceDispatch<PreparedWorkspaceCommand> dispatch) {
        Objects.requireNonNull(dispatch); var prepared = dispatch.prepared(); requireSlot(prepared.source().resourceBindingId());
        if (EffectInvocation.current().orElse(null) != dispatch.nativeInvocation())
            throw new IllegalStateException("workspace.native-dispatch-required");
        try {
            var binding = resources.resolveOriginal(prepared.source().turnRef().sessionRef(), WorkspaceExecutionResources.Access.APPLY_COMMAND)
                    .toCompletableFuture().join();
            if (!target(binding).equals(prepared.target())) throw new IllegalStateException("workspace.original-target-mismatch");
            var actual = dispatch.invocationAuthority().occurrenceRef();
            var operation = resources.operation(binding, actual.runRef().transactionDomainRef(), actual.runRef().runId(),
                    actual.effectId(), prepared.digest());
            Instant deadline = List.of(dispatch.deadline(), prepared.source().expiresAt(), dispatch.budget().deadlineAt(),
                    dispatch.invocationAuthority().leaseUntilAtClaim()).stream().min(Comparator.naturalOrder()).orElseThrow();
            var spec=retained(prepared);
            Runnable guard = () -> {
                if (Thread.currentThread().isInterrupted() || !clock.instant().isBefore(deadline)
                        || EffectInvocation.current().orElse(null) != dispatch.nativeInvocation())
                    throw new IllegalStateException("workspace.original-dispatch-no-longer-active");
                ManagedWorkspaceCommandEvidence.retain(operation,prepared,spec);
            };
            return result(resources.executePrepared(binding, operation, dispatch.invocation(), spec,
                    prepared.expectedWorkspaceDigest(), Objects.requireNonNull(configurations.apply(prepared.target())),
                    new ToolExecutionContext(deadline, () -> Thread.currentThread().isInterrupted()), guard,
                    clock, retention, faults).toCompletableFuture().join());
        } catch (RuntimeException unconfirmed) { return unknown(); }
    }

    EffectReconcileOutcome<ToolResult> observe(VerifiedWorkspaceReconciliation<PreparedWorkspaceCommand> reconciliation) {
        Objects.requireNonNull(reconciliation); var prepared = reconciliation.prepared(); requireSlot(prepared.source().resourceBindingId());
        if (EffectInvocation.current().orElse(null) != reconciliation.invocationAuthority())
            throw new IllegalStateException("workspace.native-reconciliation-required");
        try {
            var binding = resources.resolveRetained(prepared.source().turnRef().sessionRef()).toCompletableFuture().join();
            if (!target(binding).equals(prepared.target())) throw new IllegalStateException("workspace.original-target-mismatch");
            var actual = reconciliation.invocationAuthority();
            var operation = resources.operation(binding, prepared.source().occurrenceRef().runRef().transactionDomainRef(),
                    actual.runId(), actual.effectId(), prepared.digest());
            var spec=retained(prepared);
            var observed = resources.observePrepared(binding, operation, spec.originalCommandDigest(),
                    ()->ManagedWorkspaceCommandEvidence.retain(operation,prepared,spec)).toCompletableFuture().join();
            if (observed.writerSettled() && observed.result().isPresent()
                    && observed.result().orElseThrow().outcome() != ToolResult.Outcome.UNKNOWN)
                return new EffectReconcileOutcome.ConfirmedResult<>(observed.result().orElseThrow());
            return new EffectReconcileOutcome.StillUnknown<>();
        } catch (RuntimeException unconfirmed) { return new EffectReconcileOutcome.StillUnknown<>(); }
    }

    /** Reconstructs only from approved, exact retained bytes; current environment and input are never consulted. */
    TrustedVerifierSpec retained(PreparedWorkspaceCommand prepared) {
        var command = prepared.command();
        if (!command.environment().codecId().equals(ENVIRONMENT_CODEC) || !command.runner().codecId().equals(RUNNER_CODEC))
            throw new IllegalStateException("workspace.original-command-codec-mismatch");
        var environment = WorkspaceResourceDocuments.read(read(command.environment().content(), 1024 * 1024), 1024 * 1024);
        var runner = WorkspaceResourceDocuments.read(read(command.runner().content(), 65536), 65536);
        requireFields(environment, Set.of("environment"));
        requireFields(runner, Set.of("originalCommandDigest", "originalWorkspace", "fingerprint", "configuration"));
        var env = new TreeMap<String, String>();
        WorkspaceResourceDocuments.object(environment, "environment").properties().forEach(entry -> {
            if (!entry.getValue().isString()) throw new IllegalStateException("workspace.invalid-command-environment");
            env.put(entry.getKey(), entry.getValue().stringValue());
        });
        @SuppressWarnings("unchecked") Map<String, Object> config = new tools.jackson.databind.json.JsonMapper()
                .convertValue(WorkspaceResourceDocuments.object(runner, "configuration"), Map.class);
        return new TrustedVerifierSpec(WorkspaceResourceDocuments.string(runner, "originalCommandDigest"),
                WorkspaceResourceDocuments.string(runner, "originalWorkspace"), command.mode(), command.argv(), command.cwd(),
                command.requestedTimeout(), command.effectiveTimeout(), command.timeoutSource(),
                Base64.getEncoder().encodeToString(read(command.stdin(), 262144)), env,
                WorkspaceResourceDocuments.string(runner, "fingerprint"), config);
    }

    private Blob retain(byte[] bytes, String mediaType) {
        String digest = "sha256:" + WorkspaceResourceDocuments.digest(bytes); materials.retain(digest, bytes.clone());
        return new Blob(digest, bytes.length, mediaType);
    }
    private byte[] read(Blob blob, int maximum) {
        if (blob.byteLength() > maximum) throw new IllegalStateException("workspace.original-command-material-too-large");
        byte[] bytes = Objects.requireNonNull(materials.read(blob.digest())).clone();
        if (bytes.length != blob.byteLength() || !("sha256:" + WorkspaceResourceDocuments.digest(bytes)).equals(blob.digest()))
            throw new IllegalStateException("workspace.original-command-material-mismatch");
        return bytes;
    }
    private static void requireFields(JsonNode object, Set<String> fields) {
        var actual = new HashSet<String>(); object.properties().forEach(entry -> actual.add(entry.getKey()));
        if (!actual.equals(fields)) throw new IllegalStateException("workspace.invalid-command-material-fields");
    }
    private static ToolResult result(CommandSettlement.PreparedObservation observed) {
        return observed.writerSettled() ? observed.result().orElseGet(ManagedWorkspaceCommandAdapter::unknown) : unknown();
    }
    private static ToolResult unknown() {
        return ToolResult.unknown("WORKSPACE_OUTCOME_UNKNOWN", "Original command is not confirmed; observation never reruns it");
    }
    private void requireSlot(String selected) { if (!resourceSlot.equals(selected)) throw new IllegalStateException("workspace.registered-slot-mismatch"); }
    private static WorkspaceTarget target(WorkspaceExecutionResources.Binding binding) {
        return new WorkspaceTarget(binding.sessionRef(), binding.storeId().toString(), binding.resourceOperationId().toString(),
                binding.planDigest(), binding.executionDomainRef());
    }
    private record Proposal(TrustedVerifierSpec spec, String workspaceDigest) { }
}
