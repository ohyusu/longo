package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.ManagedMaterialBundle.*;
import static io.github.ohyusu.longo.durable.postgres.ManagedOperationEvidence.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.business.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;

/**
 * Approved generic business writes over the existing Session and CF authorities.
 * Original identity is prepared once, retained and approved. Recovery only queries that original
 * adapter's permanent receipt; neither missing proof nor changed permissions authorizes redispatch.
 * @hidden
 */
public final class PostgresManagedBusinessRuntime extends PostgresManagedRuntime
        implements InteractionMaterialResolver, EffectDisclosure {
    public static final String INPUT_SCHEMA = "cfa.business-final-input/1";
    private final ManagedBusinessHost host;
    private volatile Map<String, Frozen> originals;
    private record Frozen(DurableAgentDeployment deployment, ExecutionRegistration registration,
            ReleaseManifest release, Map<String, ManagedBusinessBinding> writes) {}

    public PostgresManagedBusinessRuntime(ManagedBusinessHost host) {
        super(host); this.host = Objects.requireNonNull(host);
        if (host.executor().kind() != ActorRef.Kind.SERVICE)
            throw new IllegalArgumentException("Business execution requires a real service executor");
        Objects.requireNonNull(host.sourceScope()); Objects.requireNonNull(host.securityAuthority());
    }

    /** Called once by trusted domain assembly, before publishing the application or starting any worker. */
    public synchronized void register(List<DurableAgentDeployment> deployments) {
        if (originals != null) throw new IllegalStateException("Original business deployments are already registered");
        var frozen = new LinkedHashMap<String, Frozen>();
        for (var deployment : List.copyOf(deployments)) {
            var registration = deployment.executionRegistration().orElseThrow(() -> unavailable("Business registration missing"));
            var release = Objects.requireNonNull(host.publication(registration.releaseRef()));
            registration.validateRelease(release); registration.validateDeployment(deployment);
            if (deployment.question().isPresent()) throw unavailable("Business USER_QUESTION unsupported");
            Map<String, ManagedBusinessBinding> writes = new LinkedHashMap<>();
            for (var tool : deployment.tools()) if (tool.tool().tool().effectKind() == EffectKind.WRITE) {
                var bridge = ManagedBusinessBinding.require(tool);
                requireBusinessRoute(registration, release, tool);
                writes.put(tool.toolName(), bridge);
            }
            if (frozen.putIfAbsent(release.digest(), new Frozen(deployment, registration, release, Map.copyOf(writes))) != null)
                throw unavailable("Duplicate business Release");
        }
        if (frozen.isEmpty() || frozen.values().stream().allMatch(value -> value.writes().isEmpty()))
            throw unavailable("Business assembly needs at least one declared WRITE");
        for (var value : frozen.values()) value.writes().values().forEach(bridge -> bridge.attach(this));
        originals = Map.copyOf(frozen);
    }

    @Override protected void verifyAssembly(Assembly current, DataSource actualSourceDatabase) {
        if (!ManagedProfileCapabilities.businessOperations(current.settings().profile()) || originals == null
                || current.settings().interactionMaterials() != this || current.settings().effectDisclosure() != this)
            throw new IllegalArgumentException("Business operations require the original registered material/disclosure runtime");
    }

    @Override public void validateDeployment(DurableAgentDeployment deployment) {
        var registration = deployment.executionRegistration().orElseThrow(() -> unavailable("Business registration missing"));
        var frozen = original(registration.releaseRef());
        requireOriginalExecution(frozen.deployment(), deployment);
        registration.validateDeployment(deployment);
        for (var binding : deployment.tools()) if (binding.tool().tool().effectKind() == EffectKind.WRITE) validateBinding(binding);
    }
    /** The native progress decorator may change observation delivery, never executable instances or semantic inputs. */
    static void requireOriginalExecution(DurableAgentDeployment expected, DurableAgentDeployment actual) {
        if (expected.agent() != actual.agent() || expected.harness() != actual.harness()
                || expected.runtime() != actual.runtime() || expected.hostPolicy() != actual.hostPolicy()
                || expected.jsonSchemas() != actual.jsonSchemas()
                || !expected.nativeArtifactDigest().equals(actual.nativeArtifactDigest())
                || !expected.executionRegistration().equals(actual.executionRegistration())
                || !expected.session().equals(actual.session()) || !expected.question().equals(actual.question())
                || expected.tools().size() != actual.tools().size() || expected.models().size() != actual.models().size())
            throw unavailable("Original business execution closure differs");
        for (int i = 0; i < expected.tools().size(); i++)
            if (expected.tools().get(i) != actual.tools().get(i))
                throw unavailable("Original business Tool instance differs");
        for (int i = 0; i < expected.models().size(); i++) {
            var left = expected.models().get(i); var right = actual.models().get(i);
            if (left.model() != right.model() || left.executor() != right.executor()
                    || !left.implementationDigest().equals(right.implementationDigest())
                    || !left.recoveryPlan().equals(right.recoveryPlan())
                    || !left.reconciler().equals(right.reconciler())
                    || !left.responseWindow().equals(right.responseWindow()))
                throw unavailable("Original business Model execution differs");
        }
    }

    /**
     * Mixed Releases keep their READs on the existing access adapter and route only an original
     * attached business WRITE to its bridge. The base online-READ guard remains closed.
     */
    @Override public ToolResult dispatchTool(DurableAgentFrame frame, DurableToolBinding binding,
            ToolInvocation invocation, DurableEffectContext attempt) {
        if (Objects.requireNonNull(binding).tool().tool().effectKind() == EffectKind.READ_ONLY)
            return super.dispatchTool(frame, binding, invocation, attempt);
        validateBinding(binding);
        // Reuse the existing native occurrence, original Session/registration and qualification checks.
        super.beforeExternalInvocation(frame, attempt);
        nativeAttempt(invocation, attempt, "DISPATCH");
        var call = io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        same(call.id(), invocation.callId(), "business dispatch original ToolCall");
        same(call.toolName(), invocation.toolName(), "business dispatch original Tool name");
        same(call.input(), invocation.input(), "business dispatch exact final input");
        same(binding.toolName(), invocation.toolName(), "business dispatch original binding");
        same(frame.preparedCall(call.id().value()), attempt.preparedCallRef(), "business dispatch original preparation");
        // The original bridge still enforces prepared intent, applied approval, budget and current target permission.
        return ManagedBusinessBinding.require(binding).execute(invocation, attempt);
    }

    public void validateBinding(DurableToolBinding binding) {
        if (!ManagedBusinessBinding.require(binding).belongsTo(this))
            throw unavailable("Business binding belongs to another or unattached runtime");
    }
    @Override public boolean requiresApproval(DurableToolBinding binding) {
        return Objects.requireNonNull(binding).tool().tool().effectKind() == EffectKind.WRITE;
    }
    @Override public Optional<String> captureMaterialization(DurableAgentContinuation input, String effectId,
            DurableAgentFrame observed, DurableEffectContext context) {
        return ManagedOperationEvidence.captureMaterialization(this, host,
                (release, step, actual, session) -> host.materializationRuntime(release, step, actual),
                input, effectId, observed, context);
    }
    @Override public void verifyMaterialization(DurableAgentContinuation input, String effectId, String observationRef,
            DurableAgentProcessActions.Observation original) {
        ManagedOperationEvidence.verifyMaterialization(this, input, effectId, observationRef, original);
    }

    @Override public Optional<String> prepare(DurableAgentFrame pending, DurableToolBinding binding, ToolCall sourceCall,
            DurableEffectContext preparation) {
        validateBinding(binding);
        var evidence = ManagedOperationEvidence.prepare(this, host, host.sourceScope(), host.securityAuthority(), pending,
                binding, sourceCall, preparation, ManagedProfileCapabilities::businessOperations,
                PostgresManagedBusinessRuntime::requireBusinessRoute, route -> INPUT_SCHEMA);
        var source = evidence.source();
        var tool = (BusinessToolBinding) evidence.release().toolBindings().get(source.toolBindingId());
        var contract = (BusinessResourceContract) evidence.release().resourceContracts().get(tool.resourceSlot());
        var resolved = evidence.session().resourceBindings().get(source.resourceBindingId());
        var target = new TargetResource(resolved.targetAuthorityId(), resolved.tenantId(), resolved.applicationId(),
                resolved.accountId(), resolved.namespace(), contract.resourceKind(), contract.resourceId());
        var operation = Objects.requireNonNull(ManagedBusinessBinding.require(binding).adapter().identify(sourceCall, evidence.origin().submit));
        var prepared = new PreparedBusinessOperation(source, target, operation, sourceCall.input().raw());
        MaterialJoins.preparedBusiness(prepared, evidence.step(), evidence.command(), evidence.trust(), evidence.session(),
                evidence.release(), evidence.origin().submit, evidence.origin().invocation.profile(), evidence.policy());
        retainPreparation(this, host, pending, evidence, prepared, sourceCall);
        return Optional.of(prepared.digest());
    }

    @Override public void adopted(DurableAgentContinuation pending, DurableAgentFrame frame, String approvalEffectId,
            String originalObservationRef, DurableAgentProcessActions.ApprovalObservation observation) {
        var a = assembly();
        String ref = WireScalars.digest(Objects.requireNonNull(pending.interaction().get("preparedCallRef")), "preparedCallRef");
        var applied = a.authority().observeApproval(pending.runId(), pending.interaction().get("requestRef"), ref,
                approvalEffectId, originalObservationRef);
        if (observation.decision().outcome() == DurableToolApprovalDecision.Outcome.APPROVED) {
            var exact = applied.orElseThrow(() -> unavailable("Original native approval was not applied"));
            same(business(exact.preparedOperation()).digest(), ref, "native approved business preparation");
        }
    }

    ToolResult execute(ManagedBusinessBinding bridge, ToolInvocation invocation, DurableEffectContext context) {
        EffectInvocation actual = nativeAttempt(invocation, context, "DISPATCH");
        PreparedBusinessOperation prepared = originalCall(bridge, invocation, context);
        var approved = approved(prepared);
        var a = assembly();
        var reservation = a.protocol().transaction(c -> reservation(c, a, prepared, invocation, approved.submitTrust()));
        var release = original(prepared.source().releaseRef()).release();
        var runtime = Objects.requireNonNull(host.dispatchRuntime(prepared, actual));
        MaterialJoins.runtime(runtime.attestation(), runtime.compatibility(), runtime.descriptor(), release);
        schemaContent(release, runtime.descriptor().environment());
        if (runtime.attestation().observedAt().isAfter(actual.observedBeginInvocationAcceptedAt()))
            throw unavailable("Business dispatch runtime was not qualified at native admission");
        var nativeEvidence = new InvocationAuthority(new OccurrenceRef(prepared.source().occurrenceRef().runRef(), actual.effectId()),
                "sha256:" + actual.leaseTokenFingerprint(), actual.dispatchAttemptNo(), actual.claimAuthorityTime(),
                actual.leaseUntilAtClaim(), actual.observedBeginInvocationAcceptedAt());
        Bundle bundle = new Bundle();
        reservation.blocks().forEach(bundle::add);
        for (Material value : List.of(release, runtime.attestation(), runtime.compatibility(), runtime.descriptor(), nativeEvidence)) bundle.add(value);
        closeBundle(bundle, release, runtime.descriptor(), prepared.source().turnRef(), host);
        a.protocol().transaction(c -> {
            for (MaterialBlock block : bundle.blocks.values()) PostgresSessionMaterials.retain(c, a.settings(),
                    prepared.source().turnRef().sessionRef().scope(), "TURN", prepared.source().turnRef().turnId(), block.schema, block.bytes);
            return null;
        });
        Instant deadline = List.of(context.deadline(), prepared.source().expiresAt(), reservation.budget().deadlineAt())
                .stream().min(Comparator.naturalOrder()).orElseThrow();
        if (!actual.observedBeginInvocationAcceptedAt().isBefore(deadline) || !Instant.now().isBefore(deadline))
            throw unavailable("Business dispatch deadline elapsed");
        var verified = new VerifiedBusinessDispatch(prepared, approved, invocation, nativeEvidence, reservation.budget(),
                runtime, actual, host.executor(), deadline);
        if (!bridge.adapter().permitsDispatch(verified))
            return ToolResult.terminalFailure("business.authorization_revoked", "Current permission for the original business write is unavailable");
        BusinessProof proof = Objects.requireNonNull(bridge.adapter().execute(verified, context));
        same(proof.operation(), prepared.operation(), "original business dispatch proof");
        return proof.kind() == BusinessProof.Kind.OPERATION_RESULT ? retainResult(prepared, proof)
                : ToolResult.unknown("business.receipt_unresolved", "The original business result remains unresolved");
    }

    EffectReconcileOutcome<ToolResult> reconcile(ManagedBusinessBinding bridge, ToolInvocation invocation, DurableEffectContext context) {
        EffectInvocation actual = nativeAttempt(invocation, context, "RECONCILE");
        var prepared = originalCall(bridge, invocation, context);
        var verified = new VerifiedBusinessReconciliation(prepared, approved(prepared), invocation, host.executor(), context.deadline());
        BusinessProof proof = queryOriginal(bridge, verified);
        // Even an operation-wide NOT_EXECUTED proof is not a new dispatch grant on this closed Managed path.
        return proof.kind() == BusinessProof.Kind.OPERATION_RESULT
                ? EffectReconcileOutcome.confirmed(retainResult(prepared, proof)) : EffectReconcileOutcome.unknown();
    }

    /**
     * Original-operation proof handle for the existing Operations facade, without target mutation or
     * native execution authority. A verified permanent receipt may be retained as immutable Longo material
     * before the query returns its referenced Tool result. Retention is separate from result confirmation,
     * Agent adoption and permission to dispatch another business operation.
     */
    public record OriginalReceipt(BusinessOperation operation, java.util.function.Supplier<BusinessProof> query) {
        public OriginalReceipt { Objects.requireNonNull(operation); Objects.requireNonNull(query); }
        @Override public String toString() { return "OriginalReceipt[redacted]"; }
    }

    /**
     * Resolves the original deployment, preparation and approval for a target receipt query.
     *
     * <p>The requested query deadline starts when the returned query is invoked. Original metadata lookup,
     * Longo receipt retention and response delivery are not covered by that interval. The deadline is passed
     * to the trusted adapter; its Host must bound connection acquisition, network and statement I/O.
     * This synchronous bridge does not interrupt adapter execution or impose an end-to-end wall-clock limit.</p>
     *
     * <p>Current receipt permission is checked around the target lookup. The Operations caller separately
     * checks current management and resource authority before confirmation. A later authorization denial
     * or lost response does not roll back original evidence already retained by this query.</p>
     *
     * @param inspection retained original Tool invocation and binding
     * @param timeout positive requested target-query interval, at most one minute
     * @return original-operation query whose known typed receipt may be retained before it returns
     */
    public OriginalReceipt inspectReceipt(io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection inspection,
            java.time.Duration timeout) {
        Objects.requireNonNull(inspection); Objects.requireNonNull(timeout);
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(java.time.Duration.ofMinutes(1)) > 0)
            throw new IllegalArgumentException("Original receipt query must be bounded to one minute");
        var a = assembly();
        var deployment = a.deployments().resolve(new DurableAgentBindingDigest(inspection.bindingDigest()))
                .orElseThrow(() -> unavailable("Original inspected deployment unavailable"));
        validateDeployment(deployment);
        var invocation = inspection.invocation();
        var binding = deployment.tools().stream().filter(tool -> tool.toolName().equals(invocation.toolName()))
                .reduce((x, y) -> { throw unavailable("Ambiguous inspected business Tool"); })
                .orElseThrow(() -> unavailable("Original inspected business Tool unavailable"));
        var bridge = ManagedBusinessBinding.require(binding);
        List<String> refs = a.protocol().transaction(c -> {
            var found = new ArrayList<String>();
            try (var q = c.prepareStatement("SELECT prepared_call_ref FROM cfa_durable_inbox "
                    + "WHERE scope_id=? AND binding_run_id=?::uuid AND prepared_call_ref IS NOT NULL LIMIT 9")) {
                q.setQueryTimeout(10); q.setString(1, a.protocol().scope()); q.setString(2, invocation.runId().value());
                try (var rows = q.executeQuery()) { while (rows.next()) found.add("sha256:" + rows.getString(1)); }
            }
            if (found.size() > 8) throw unavailable("Original Run interaction bound exceeded");
            return List.copyOf(found);
        });
        PreparedBusinessOperation selected = null;
        for (String ref : refs) {
            var candidate = business(preparedOperation(ref));
            if (!candidate.source().sourceToolCallId().equals(invocation.callId().value())
                    || !candidate.source().toolBindingId().equals(invocation.toolName())) continue;
            String providerTurn = a.protocol().transaction(c -> originalProviderTurn(c, a, candidate));
            if (!providerTurn.equals(invocation.turnId().value())) continue;
            if (selected != null) throw unavailable("Ambiguous original business preparation");
            selected = candidate;
        }
        if (selected == null) throw unavailable("Original business preparation unavailable");
        var prepared = originalCall(bridge, invocation, selected.digest());
        var retained = a.protocol().transaction(c -> PostgresSessionBindings.readRetained(c, a.settings(),
                a.protocol().scope(), prepared.source().turnRef().sessionRef()));
        same(retained.definitionDigest(), inspection.bindingDigest(), "original inspected binding digest");
        var approved = approved(prepared);
        return new OriginalReceipt(prepared.operation(), () -> {
            BusinessProof proof = queryOriginal(bridge, new VerifiedBusinessReconciliation(
                    prepared, approved, invocation, host.executor(), Instant.now().plus(timeout)));
            // Operations consumes the original CF result. The retained target receipt is referenced from that result,
            // exactly as for automatic reconciliation; it is not a second manually asserted effect authority.
            return proof.kind() == BusinessProof.Kind.OPERATION_RESULT
                    ? BusinessProof.result(prepared.operation(), retainResult(prepared, proof)) : proof;
        });
    }

    private BusinessProof queryOriginal(ManagedBusinessBinding bridge, VerifiedBusinessReconciliation original) {
        if (!Instant.now().isBefore(original.deadline()) || !bridge.adapter().permitsReceipt(original))
            return BusinessProof.unresolved(original.prepared().operation(), BusinessProof.Kind.UNVERIFIABLE);
        BusinessProof proof = Objects.requireNonNull(bridge.adapter().queryReceipt(original));
        same(proof.operation(), original.prepared().operation(), "exact original business receipt");
        if (!bridge.adapter().permitsReceipt(original))
            return BusinessProof.unresolved(original.prepared().operation(), BusinessProof.Kind.UNVERIFIABLE);
        return proof;
    }

    /** Retention precedes returning the original CF result; a retention failure remains receipt-query recoverable. */
    private ToolResult retainResult(PreparedBusinessOperation prepared, BusinessProof proof) {
        same(proof.operation(), prepared.operation(), "original completed business operation");
        ToolResult result = proof.result().orElseThrow();
        BusinessReceiptResults.requireUnreferenced(result);
        BusinessReceipt receipt = proof.receipt().orElseThrow(
                () -> unavailable("Original permanent business receipt is required for a Managed result"));
        MaterialJoins.businessReceipt(prepared, receipt);
        receipt.requireResult(result);
        var a = assembly();
        if (!a.settings().profile().value().formats().materialReaders().contains(BusinessReceipt.SCHEMA)
                || !a.settings().profile().value().formats().materialWriters().contains(BusinessReceipt.SCHEMA))
            throw unavailable("Original profile does not support business receipt material");
        a.protocol().transaction(c -> {
            PreparedBusinessOperation retained = PreparedBusinessOperation.read(PostgresSessionMaterials.read(
                    c, a.settings(), prepared.digest(), PreparedBusinessOperation.SCHEMA), prepared.digest());
            same(retained, prepared, "retained original business preparation");
            String ref = PostgresSessionMaterials.retain(c, a.settings(), prepared.source().turnRef().sessionRef().scope(),
                    "TURN", prepared.source().turnRef().turnId(), receipt.schema(), receipt.bytes());
            same(ref, receipt.digest(), "retained original business receipt");
            return null;
        });
        return BusinessReceiptResults.referenced(receipt);
    }

    private VerifiedAppliedApproval approved(PreparedBusinessOperation prepared) {
        var a = assembly();
        var pointer = a.protocol().transaction(c -> adoptionPointer(c, a, prepared));
        var applied = a.authority().observeApproval(prepared.source().occurrenceRef().runRef().runId(), pointer.requestRef(),
                prepared.digest(), pointer.effectId(), pointer.observationRef())
                .orElseThrow(() -> unavailable("Original native business approval unavailable"));
        same(applied.preparedOperation().digest(), prepared.digest(), "original business approval");
        return applied;
    }

    private PreparedBusinessOperation originalCall(ManagedBusinessBinding bridge, ToolInvocation invocation, DurableEffectContext context) {
        return originalCall(bridge, invocation, context.preparedCallRef()
                .orElseThrow(() -> unavailable("Original business preparation missing")));
    }

    private PreparedBusinessOperation originalCall(ManagedBusinessBinding bridge, ToolInvocation invocation, String preparedRef) {
        var prepared = business(preparedOperation(preparedRef));
        var source = prepared.source();
        same(source.occurrenceRef().runRef().runId(), invocation.runId().value(), "original business Run");
        same(source.toolBindingId(), invocation.toolName(), "original final Tool name");
        var a = assembly();
        var retained = a.protocol().transaction(c -> PostgresSessionBindings.readRetained(c, a.settings(), a.protocol().scope(), source.turnRef().sessionRef()));
        same(retained.binding().digest(), source.sessionBindingRef(), "original Session binding");
        same(retained.registration().releaseRef(), source.releaseRef(), "original registered Release");
        verifyRegistration(a, retained.definitionDigest(), retained.registration());
        var deployment = a.deployments().resolve(new DurableAgentBindingDigest(retained.definitionDigest()))
                .orElseThrow(() -> unavailable("Original business deployment unavailable"));
        var binding = deployment.tools().stream().filter(tool -> tool.toolName().equals(invocation.toolName()))
                .reduce((x, y) -> { throw unavailable("Ambiguous original business Tool"); })
                .orElseThrow(() -> unavailable("Original business Tool unavailable"));
        validateBinding(binding);
        same(ManagedBusinessBinding.require(binding), bridge, "original adapter instance");
        var frozen = original(source.releaseRef());
        same(frozen.writes().get(source.toolBindingId()), bridge, "original publication adapter");
        retained.registration().validateRelease(frozen.release());
        var route = requireBusinessRoute(retained.registration(), frozen.release(), binding);
        same(source.resourceBindingId(), route.resourceBindingId(), "original business resource binding");
        MaterialJoins.businessTarget(prepared, retained.binding(), frozen.release());
        PreparedCallSource.verify(prepared, ToolCall.of(invocation.callId(), invocation.toolName(), invocation.input(), Map.of()));
        same(a.protocol().transaction(c -> originalProviderTurn(c, a, prepared)), invocation.turnId().value(), "original provider Turn");
        return prepared;
    }

    static ExecutionRegistration.BusinessRoute requireBusinessRoute(ExecutionRegistration registration,
            ReleaseManifest release, DurableToolBinding binding) {
        ManagedBusinessBinding.require(binding);
        var route = registration.toolRoutes().get(binding.toolName());
        actualRoute(route, binding);
        if (!(route instanceof ExecutionRegistration.BusinessRoute business)
                || !(release.toolBindings().get(binding.toolName()) instanceof BusinessToolBinding tool)
                || !(release.resourceContracts().get(tool.resourceSlot()) instanceof BusinessResourceContract))
            throw unavailable("Business operation differs from its original registered branch");
        var resource = registration.resourceBindings().get(route.resourceBindingId());
        if (resource == null || !resource.resourceSlot().equals(tool.resourceSlot())
                || !resource.credentialSlot().equals(tool.credentialSlot())) throw unavailable("Business original target binding mismatch");
        return business;
    }

    @Override public PreparedOperation preparedOperation(String ref) {
        WireScalars.digest(ref, "preparedCallRef"); var a = assembly();
        return a.protocol().transaction(c -> preparedOperation(c, ref));
    }
    @Override PreparedOperation preparedOperation(Connection connection, String ref) throws SQLException {
        return PreparedBusinessOperation.read(PostgresSessionMaterials.read(connection,
                assembly().settings(), ref, PreparedBusinessOperation.SCHEMA), ref);
    }
    @Override public PreparedCall preparedCall(String ref) { throw unavailable("Business runtime cannot resolve refunds"); }
    @Override public PreparedCallView.Implementation implementation(PreparedCall original) { throw unavailable("Business runtime cannot resolve refunds"); }
    @Override public CommandTrust commandTrust(String ref) {
        WireScalars.digest(ref, "commandTrustRef"); var a = assembly();
        return a.protocol().transaction(c -> commandTrust(c, ref));
    }
    @Override public String viewRef(TrustedOwner viewer) {
        Objects.requireNonNull(viewer);
        Map<String, Object> views = new TreeMap<>();
        var registrations = Objects.requireNonNull(originals, "original deployments");
        registrations.forEach((release, frozen) -> frozen.writes().forEach((name, bridge) ->
                views.put(release + "/" + name, WireScalars.digest(bridge.adapter().viewRef(viewer.actor()), "business permission view"))));
        views.put("reads", host.readDisclosure().viewRef(viewer));
        return InternalMaterialCodec.encode(Map.of("schema", "cfa.business-permission-view/1", "views", views), 262144).digest();
    }
    @Override public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall original) { return false; }
    @Override public boolean permitsOperation(TrustedOwner viewer, TurnRef turn, PreparedOperation original) {
        if (!(original instanceof PreparedBusinessOperation business) || !turn.equals(business.source().turnRef())) return false;
        var frozen = original(business.source().releaseRef());
        var bridge = frozen.writes().get(business.source().toolBindingId());
        return bridge != null && bridge.adapter().permitsDisclosure(viewer.actor(), business);
    }
    @Override public String operationViewRef(TrustedInteractionActor viewer, PreparedOperation original) {
        var business = business(original);
        var bridge = original(business.source().releaseRef()).writes().get(business.source().toolBindingId());
        if (bridge == null) throw unavailable("Original business disclosure adapter unavailable");
        return WireScalars.digest(bridge.adapter().viewRef(viewer.actor()), "business approval permission view");
    }
    @Override public boolean permitsOperationView(TrustedInteractionActor viewer, PreparedOperation original) {
        var business = business(original);
        var bridge = original(business.source().releaseRef()).writes().get(business.source().toolBindingId());
        return bridge != null && bridge.adapter().permitsDisclosure(viewer.actor(), business);
    }
    @Override public Optional<ReadDisclosureBinding> bindRead(ReadDisclosureSource source) {
        return host.readDisclosure().bindRead(source);
    }
    @Override public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
        return host.readDisclosure().permitsRead(viewer, original);
    }
    private Frozen original(String release) {
        var exact = originals;
        if (exact == null || !exact.containsKey(release)) throw unavailable("Original business Release unavailable");
        return exact.get(release);
    }
    private static PreparedBusinessOperation business(PreparedOperation operation) {
        if (operation instanceof PreparedBusinessOperation original) return original;
        throw unavailable("Prepared operation is not a business receipt operation");
    }
}
