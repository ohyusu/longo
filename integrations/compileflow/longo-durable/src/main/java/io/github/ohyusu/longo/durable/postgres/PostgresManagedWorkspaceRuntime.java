package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.ManagedMaterialBundle.*;
import static io.github.ohyusu.longo.durable.postgres.ManagedOperationEvidence.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.api.effect.*;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;

/**
 * Original Session/native approval bridge for explicitly registered Workspace operations. No second authority,
 * scheduler, business transaction or permanent target receipt is introduced.
 * @hidden
 */
public final class PostgresManagedWorkspaceRuntime extends PostgresManagedRuntime
        implements InteractionMaterialResolver, EffectDisclosure, DurableToolExecutor, DurableToolReconciler {
    public static final String SUBMIT_REQUEST_SCHEMA = "cfa.submit-request/1";
    public static final String STEP_CONTEXT_SCHEMA = "cfa.durable-materialization-observation/1";
    public static final String CONVERSATION_SCHEMA = "cfa.durable-effective-conversation/1";
    public static final String PROVIDER_OPTIONS_SCHEMA = "cfa.durable-provider-options/1";
    public static final String TOOL_INPUT_SCHEMA = "cfa.workspace-mutation-input/1";
    public static final String COMMAND_INPUT_SCHEMA = "cfa.workspace-command-input/1";
    private static final JsonMapper JSON = JsonMapper.builder().disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private final ManagedWorkspaceHost host;
    private final DurableToolExecutor readExecutor = (invocation, context) -> {
        throw unavailable("Workspace read requires its original frame dispatch");
    };

    public PostgresManagedWorkspaceRuntime(ManagedWorkspaceHost host) {
        super(host);
        this.host = Objects.requireNonNull(host);
        if (host.executor().kind() != ActorRef.Kind.SERVICE)
            throw new IllegalArgumentException("Workspace execution requires a real service executor");
        Objects.requireNonNull(host.sourceScope());
        Objects.requireNonNull(host.securityAuthority());
    }

    @Override protected void verifyAssembly(Assembly current, DataSource actualSourceDatabase) {
        if (!ManagedProfileCapabilities.workspaceOperations(current.settings().profile())
                || current.settings().interactionMaterials() != this || current.settings().effectDisclosure() != this)
            throw new IllegalArgumentException("Workspace requires its explicit profile and original material/disclosure bridge");
    }

    @Override public void validateDeployment(DurableAgentDeployment deployment) {
        if (deployment.question().isPresent()) throw new IllegalArgumentException("Workspace USER_QUESTION unsupported");
        var registration = deployment.executionRegistration()
                .orElseThrow(() -> unavailable("Workspace execution registration missing"));
        registration.validateDeployment(deployment);
        var release = Objects.requireNonNull(host.publication(registration.releaseRef()));
        registration.validateRelease(release);
        for (var tool : deployment.tools()) {
            if (tool.tool().tool().effectKind() == EffectKind.WRITE) {
                validateBinding(tool);
                requireWorkspaceRoute(registration, release, tool);
            } else if (tool.executor() == readExecutor) {
                validateReadBinding(tool);
                requireReadRoute(registration, release, tool);
            } else if (tool.executor() == this || tool.reconciler().orElse(null) == this) {
                throw new IllegalArgumentException("READ_ONLY requires its own observation adapter");
            }
        }
    }

    /** Exact marker executor cannot be entered without the source-owned frame dispatch hook. @hidden */
    public DurableToolExecutor readExecutor() { return readExecutor; }

    public void validateReadBinding(DurableToolBinding binding) {
        if (Objects.requireNonNull(binding).tool().tool().effectKind() != EffectKind.READ_ONLY
                || binding.executor() != readExecutor || binding.reconciler().isPresent()
                || binding.recoveryPlan().mode() != EffectRecoveryPlan.Mode.MANUAL)
            throw unavailable("Workspace read requires the original frame-bound read executor");
    }

    @Override public ToolResult dispatchTool(DurableAgentFrame frame, DurableToolBinding binding,
            ToolInvocation invocation, DurableEffectContext context) {
        if (binding.executor() != readExecutor) return binding.executor().execute(invocation, context);
        validateReadBinding(binding);
        EffectInvocation actual = context.invocationAuthority()
                .orElseThrow(() -> unavailable("Workspace read native authority missing"));
        if (EffectInvocation.current().orElse(null) != actual || !"DISPATCH".equals(actual.operation())
                || !actual.runId().equals(frame.agentRunId()) || !actual.runId().equals(invocation.runId().value())
                || !actual.effectId().equals(context.effectId()) || context.preparedCallRef().isPresent()
                || Thread.currentThread().isInterrupted() || !Instant.now().isBefore(context.deadline()))
            throw unavailable("Workspace read does not identify an active original native dispatch");
        var call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        same(call.id(), invocation.callId(), "Workspace read ToolCall");
        same(call.toolName(), invocation.toolName(), "Workspace read Tool name");
        same(call.input(), invocation.input(), "Workspace read exact input");
        same(binding.toolName(), invocation.toolName(), "Workspace read selected binding");
        Assembly a = assembly();
        Origin original = a.protocol().transaction(c -> origin(c, a, frame));
        if (!ManagedProfileCapabilities.workspaceOperations(original.invocation.profile()))
            throw unavailable("Original Session lacks Workspace capability");
        verifyOriginalRegistration(a, original);
        host.verifySessionBinding(original.sessionBinding, original.registration);
        var release = Objects.requireNonNull(host.publication(original.invocation.releaseRef()));
        same(release.digest(), original.invocation.releaseRef(), "Workspace read original Release");
        original.registration.validateRelease(release);
        var route = requireReadRoute(original.registration, release, binding);
        var deployment = a.deployments().resolve(new DurableAgentBindingDigest(frame.bindingDigest()))
                .orElseThrow(() -> unavailable("Workspace read pinned deployment unavailable"));
        var materialized = a.protocol().transaction(c -> materialized(c, a, frame));
        var visible = materialized.step().evidence().findTool(invocation.toolName())
                .orElseThrow(() -> unavailable("Workspace read was not visible in the original Step"));
        same(visible.resolve(deployment), binding, "Workspace read original visible binding");
        Instant readDeadline = context.deadline().isBefore(actual.leaseUntilAtClaim())
                ? context.deadline() : actual.leaseUntilAtClaim();
        return host.executeRead(new VerifiedWorkspaceRead(original.invocation.turnRef(), release.digest(),
                original.registration, original.registration.resourceBindings().get(route.resourceBindingId()),
                invocation, actual, readDeadline));
    }

    private static ExecutionRegistration.ReadRoute requireReadRoute(ExecutionRegistration registration,
            ReleaseManifest release, DurableToolBinding binding) {
        var route = registration.toolRoutes().get(binding.toolName());
        verifyActualRoute(route, binding);
        if (!(route instanceof ExecutionRegistration.ReadRoute read)
                || !(release.toolBindings().get(binding.toolName()) instanceof ReadToolBinding declared)
                || !(release.resourceContracts().get(declared.resourceSlot()) instanceof ReadResourceContract))
            throw unavailable("Workspace read differs from its explicit registered branch");
        var resource = registration.resourceBindings().get(read.resourceBindingId());
        if (resource == null || !resource.resourceSlot().equals(declared.resourceSlot())
                || !resource.credentialSlot().equals(declared.credentialSlot()))
            throw unavailable("Workspace read resource differs from its original registration");
        return read;
    }

    public void validateBinding(DurableToolBinding binding) {
        if (Objects.requireNonNull(binding).tool().tool().effectKind() != EffectKind.WRITE
                || binding.executor() != this || binding.reconciler().orElse(null) != this
                || binding.recoveryPlan().mode() != EffectRecoveryPlan.Mode.RECONCILE)
            throw new IllegalArgumentException("Workspace operation requires this exact WRITE executor and original observer");
    }

    @Override public boolean requiresApproval(DurableToolBinding binding) {
        return Objects.requireNonNull(binding).tool().tool().effectKind() == EffectKind.WRITE;
    }

    @Override public Optional<String> captureMaterialization(DurableAgentContinuation input, String effectId,
            DurableAgentFrame observed, DurableEffectContext context) {
        return ManagedOperationEvidence.captureMaterialization(this, host, (release, step, actual, originalSession) -> {
            // Origin validation has left its transaction, and no materialization receipt is yet
            // visible. Authenticate fresh Sessions here, before READ disclosure can need them.
            preloadMaterialization(originalSession, context);
            return host.materializationRuntime(release, step, actual);
        },
                input, effectId, observed, context);
    }

    /** Waits only for the borrowed preload stage; it does not settle the Host's original work. */
    void preloadMaterialization(SessionRef originalSession, DurableEffectContext context) {
        var future = Objects.requireNonNull(host.preload(originalSession), "Workspace preload returned null")
                .toCompletableFuture();
        Duration remaining = Duration.between(Instant.now(), context.deadline());
        long nanos;
        try {
            nanos = Math.max(0L, remaining.toNanos());
        } catch (ArithmeticException overflow) {
            nanos = remaining.isNegative() ? 0L : Long.MAX_VALUE;
        }
        try {
            future.get(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            throw new IllegalStateException("Workspace preload exceeded the original deadline; its outcome is unknown", timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Workspace preload was interrupted; its outcome is unknown", interrupted);
        } catch (java.util.concurrent.ExecutionException failed) {
            throw new java.util.concurrent.CompletionException(failed.getCause());
        }
    }

    @Override public void verifyMaterialization(DurableAgentContinuation input, String effectId, String observationRef,
            DurableAgentProcessActions.Observation original) {
        ManagedOperationEvidence.verifyMaterialization(this, input, effectId, observationRef, original);
    }

    @Override public Optional<String> prepare(DurableAgentFrame pending, DurableToolBinding binding, ToolCall sourceCall,
            DurableEffectContext preparation) {
        validateBinding(binding);
        var evidence = ManagedOperationEvidence.prepare(this, host, host.sourceScope(), host.securityAuthority(),
                pending, binding, sourceCall, preparation, ManagedProfileCapabilities::workspaceOperations,
                this::requireWorkspaceRoute, route -> ((ExecutionRegistration.WorkspaceRoute) route).operation()
                        == WorkspaceToolBinding.Operation.MUTATION ? TOOL_INPUT_SCHEMA : COMMAND_INPUT_SCHEMA);
        var source = evidence.source();
        var route = requireWorkspaceRoute(evidence.origin().registration, evidence.release(), binding);
        WorkspaceTarget target = Objects.requireNonNull(host.prepareWorkspaceTarget(source, route.resourceBindingId()));
        same(target.sessionRef(), source.turnRef().sessionRef(), "original full Workspace Session");
        same(target.executionDomainRef(), route.executionDomainRef(), "original Workspace execution domain");
        var proposal = new ManagedWorkspaceHost.Preparation(source, target, sourceCall);
        PreparedOperation prepared = Objects.requireNonNull(route.operation() == WorkspaceToolBinding.Operation.MUTATION
                ? host.prepareMutation(proposal) : host.prepareCommand(proposal));
        requireOperation(prepared, route.operation());
        same(target(prepared), target, "prepared original target");
        MaterialJoins.preparedWorkspace(prepared, evidence.step(), evidence.command(), evidence.trust(),
                evidence.session(), evidence.release(), evidence.origin().submit, evidence.origin().invocation.profile(),
                evidence.policy(), target);
        retainPreparation(this, host, pending, evidence, prepared, sourceCall);
        return Optional.of(prepared.digest());
    }

    @Override public void adopted(DurableAgentContinuation pending, DurableAgentFrame frame, String approvalEffectId,
            String originalObservationRef, DurableAgentProcessActions.ApprovalObservation observation) {
        Assembly a = assembly();
        String prepared = WireScalars.digest(Objects.requireNonNull(pending.interaction().get("preparedCallRef")), "preparedCallRef");
        var applied = a.authority().observeApproval(pending.runId(), pending.interaction().get("requestRef"), prepared,
                approvalEffectId, originalObservationRef);
        if (observation.decision().outcome() == DurableToolApprovalDecision.Outcome.APPROVED) {
            var exact = applied.orElseThrow(() -> unavailable("Original native approval was not applied"));
            requireWorkspace(exact.preparedOperation());
            same(exact.preparedOperation().digest(), prepared, "native approved Workspace preparation");
        }
    }

    @Override public ToolResult execute(ToolInvocation invocation, DurableEffectContext context) {
        EffectInvocation actual = nativeAttempt(invocation, context, "DISPATCH");
        PreparedOperation prepared = originalCall(invocation, context);
        var approved = approved(prepared);
        Assembly a = assembly();
        var reservation = a.protocol().transaction(c -> reservation(c, a, prepared, invocation, approved.submitTrust()));
        var release = Objects.requireNonNull(host.publication(prepared.source().releaseRef()));
        same(release.digest(), prepared.source().releaseRef(), "dispatch Release");
        var runtime = Objects.requireNonNull(prepared instanceof PreparedWorkspaceMutation mutation
                ? host.dispatchRuntime(mutation, actual) : host.dispatchRuntime((PreparedWorkspaceCommand) prepared, actual));
        MaterialJoins.runtime(runtime.attestation(), runtime.compatibility(), runtime.descriptor(), release);
        schemaContent(release, runtime.descriptor().environment());
        if (runtime.attestation().observedAt().isAfter(actual.observedBeginInvocationAcceptedAt()))
            throw unavailable("Dispatch runtime was not qualified at invocation admission");
        var nativeEvidence = new InvocationAuthority(new OccurrenceRef(prepared.source().occurrenceRef().runRef(),
                actual.effectId()), "sha256:" + actual.leaseTokenFingerprint(), actual.dispatchAttemptNo(),
                actual.claimAuthorityTime(), actual.leaseUntilAtClaim(), actual.observedBeginInvocationAcceptedAt());
        Bundle bundle = new Bundle();
        reservation.blocks().forEach(bundle::add);
        for (Material value : List.of(release, runtime.attestation(), runtime.compatibility(), runtime.descriptor(), nativeEvidence))
            bundle.add(value);
        closeBundle(bundle, release, runtime.descriptor(), prepared.source().turnRef(), host);
        retain(prepared, bundle);
        Instant deadline = min(context.deadline(), prepared.source().expiresAt(), reservation.budget().deadlineAt());
        if (!actual.observedBeginInvocationAcceptedAt().isBefore(deadline))
            throw unavailable("Workspace dispatch deadline elapsed before native admission");
        return Objects.requireNonNull(prepared instanceof PreparedWorkspaceMutation mutation
                ? host.executeMutation(new VerifiedWorkspaceDispatch<>(mutation, approved, invocation,
                    nativeEvidence, reservation.budget(), runtime, actual, deadline))
                : host.executeCommand(new VerifiedWorkspaceDispatch<>((PreparedWorkspaceCommand) prepared, approved, invocation,
                    nativeEvidence, reservation.budget(), runtime, actual, deadline)));
    }

    @Override public EffectReconcileOutcome<ToolResult> reconcile(ToolInvocation invocation, DurableEffectContext context) {
        EffectInvocation actual = nativeAttempt(invocation, context, "RECONCILE");
        PreparedOperation prepared = originalCall(invocation, context);
        var approved = approved(prepared);
        // Historical approval/reservation may be expired; observation must never allocate or execute a new attempt.
        return Objects.requireNonNull(prepared instanceof PreparedWorkspaceMutation mutation
                ? host.observeMutation(new VerifiedWorkspaceReconciliation<>(mutation, approved, invocation, actual, context.deadline()))
                : host.observeCommand(new VerifiedWorkspaceReconciliation<>((PreparedWorkspaceCommand) prepared, approved, invocation, actual, context.deadline())));
    }

    private VerifiedAppliedApproval approved(PreparedOperation prepared) {
        Assembly a = assembly();
        var pointer = a.protocol().transaction(c -> adoptionPointer(c, a, prepared));
        var approved = a.authority().observeApproval(prepared.source().occurrenceRef().runRef().runId(),
                pointer.requestRef(), prepared.digest(), pointer.effectId(), pointer.observationRef())
                .orElseThrow(() -> unavailable("Original native approval unavailable"));
        same(approved.preparedOperation().digest(), prepared.digest(), "original approved Workspace operation");
        return approved;
    }

    private PreparedOperation originalCall(ToolInvocation invocation, DurableEffectContext context) {
        var prepared = requireWorkspace(preparedOperation(context.preparedCallRef()
                .orElseThrow(() -> unavailable("Original Workspace preparation missing"))));
        var source = prepared.source();
        same(source.occurrenceRef().runRef().runId(), invocation.runId().value(), "original Workspace Run");
        Assembly a = assembly();
        var retained = a.protocol().transaction(c -> PostgresSessionBindings.readRetained(c, a.settings(),
                a.protocol().scope(), source.turnRef().sessionRef()));
        same(retained.binding().digest(), source.sessionBindingRef(), "original Session binding");
        same(retained.registration().releaseRef(), source.releaseRef(), "original registered Release");
        verifyRegistration(a, retained.definitionDigest(), retained.registration());
        var deployment = a.deployments().resolve(new DurableAgentBindingDigest(retained.definitionDigest()))
                .orElseThrow(() -> unavailable("Original Workspace deployment unavailable"));
        var binding = deployment.tools().stream().filter(tool -> tool.toolName().equals(invocation.toolName()))
                .reduce((x, y) -> { throw unavailable("Ambiguous actual Tool binding"); })
                .orElseThrow(() -> unavailable("Original Workspace Tool unavailable"));
        validateBinding(binding);
        var release = host.publication(source.releaseRef());
        retained.registration().validateRelease(release);
        var route = requireWorkspaceRoute(retained.registration(), release, binding);
        same(source.toolBindingId(), route.toolName(), "original Tool binding");
        same(source.resourceBindingId(), route.resourceBindingId(), "original Workspace resource slot");
        requireOperation(prepared, route.operation());
        same(target(prepared), originalWorkspaceTarget(source, route.resourceBindingId()), "original Workspace target");
        PreparedCallSource.verify(prepared, ToolCall.of(invocation.callId(), invocation.toolName(), invocation.input(), Map.of()));
        return prepared;
    }

    ExecutionRegistration.WorkspaceRoute requireWorkspaceRoute(ExecutionRegistration registration,
            ReleaseManifest release, DurableToolBinding binding) {
        var route = registration.toolRoutes().get(binding.toolName());
        verifyActualRoute(route, binding);
        if (!(route instanceof ExecutionRegistration.WorkspaceRoute workspace)
                || !(release.toolBindings().get(binding.toolName()) instanceof WorkspaceToolBinding declared)
                || declared.operation() != workspace.operation()
                || !(release.resourceContracts().get(declared.resourceSlot()) instanceof WorkspaceResourceContract resource))
            throw unavailable("Workspace operation differs from its explicit registered branch");
        if (workspace.operation() == WorkspaceToolBinding.Operation.COMMAND && !host.supportsCommands())
            throw unavailable("Workspace Host has no explicit command support");
        same(workspace.resourceBindingId(), declared.resourceSlot(), "Workspace resource slot");
        same(workspace.executionDomainRef(), resource.executionDomainRef(), "Workspace execution domain");
        return workspace;
    }

    private static void verifyActualRoute(ExecutionRegistration.ToolRoute route, DurableToolBinding binding) {
        if (route == null || !route.toolName().equals(binding.toolName())
                || !route.contribution().equals(binding.tool().provider())
                || !route.runtimeImplementationRef().equals("sha256:" + binding.implementationDigest()))
            throw unavailable("Actual Tool differs from original registration");
    }

    private PreparedOperation requireWorkspace(PreparedOperation value) {
        if (value instanceof PreparedWorkspaceMutation) return value;
        if (value instanceof PreparedWorkspaceCommand && host.supportsCommands()) return value;
        throw unavailable("Original Workspace operation is unsupported by this Host");
    }

    private static void requireOperation(PreparedOperation value, WorkspaceToolBinding.Operation operation) {
        if (operation == WorkspaceToolBinding.Operation.MUTATION && value instanceof PreparedWorkspaceMutation
                || operation == WorkspaceToolBinding.Operation.COMMAND && value instanceof PreparedWorkspaceCommand) return;
        throw unavailable("Prepared operation differs from its exact Workspace route");
    }

    private static WorkspaceTarget target(PreparedOperation value) {
        if (value instanceof PreparedWorkspaceMutation mutation) return mutation.target();
        if (value instanceof PreparedWorkspaceCommand command) return command.target();
        throw unavailable("Prepared operation is not a Workspace operation");
    }

    private void retain(PreparedOperation prepared, Bundle bundle) {
        Assembly a = assembly();
        a.protocol().transaction(c -> {
            for (MaterialBlock block : bundle.blocks.values()) PostgresSessionMaterials.retain(c, a.settings(),
                    prepared.source().turnRef().sessionRef().scope(), "TURN", prepared.source().turnRef().turnId(),
                    block.schema, block.bytes);
            return null;
        });
    }

    @Override public PreparedOperation preparedOperation(String ref) {
        WireScalars.digest(ref, "preparedCallRef");
        Assembly a = assembly();
        return a.protocol().transaction(c -> preparedOperation(c, ref));
    }

    @Override PreparedOperation preparedOperation(Connection connection, String ref) throws SQLException {
        return requireWorkspace(PreparedOperations.read(PostgresSessionMaterials.read(connection,
                assembly().settings(), ref, PreparedWorkspaceMutation.SCHEMA), ref));
    }

    @Override public WorkspaceTarget originalWorkspaceTarget(PreparedOperationSource original, String resourceSlot) {
        WorkspaceTarget target = Objects.requireNonNull(host.originalWorkspaceTarget(original, resourceSlot));
        same(target.sessionRef(), original.turnRef().sessionRef(), "original full Workspace Session");
        return target;
    }

    @Override public PreparedCall preparedCall(String ref) { throw unavailable("Workspace runtime cannot resolve refunds"); }
    @Override public PreparedCallView.Implementation implementation(PreparedCall original) {
        throw unavailable("Workspace runtime cannot resolve refund implementations");
    }
    @Override public CommandTrust commandTrust(String ref) {
        WireScalars.digest(ref, "commandTrustRef");
        Assembly a = assembly();
        return a.protocol().transaction(c -> commandTrust(c, ref));
    }
    @Override public String viewRef(TrustedOwner viewer) { return host.viewRef(viewer); }
    @Override public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall original) { return false; }
    @Override public boolean permitsOperation(TrustedOwner viewer, TurnRef turn, PreparedOperation original) {
        if (!(original instanceof PreparedWorkspaceMutation || original instanceof PreparedWorkspaceCommand && host.supportsCommands())
                || !turn.equals(original.source().turnRef())) return false;
        same(target(original), originalWorkspaceTarget(original.source(), original.source().resourceBindingId()),
                "original Workspace disclosure target");
        return host.permitsOperation(viewer, turn, original);
    }
    @Override public Optional<ReadDisclosureBinding> bindRead(ReadDisclosureSource source) { return host.bindRead(source); }
    @Override public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) { return host.permitsRead(viewer, original); }

    private static Instant min(Instant first, Instant second, Instant third) {
        return List.of(first, second, third).stream().min(Comparator.naturalOrder()).orElseThrow();
    }
}
