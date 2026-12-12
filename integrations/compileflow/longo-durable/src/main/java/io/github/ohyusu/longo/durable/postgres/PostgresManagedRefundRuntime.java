package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import static io.github.ohyusu.longo.durable.postgres.ManagedRefundToolContract.refundParameters;
import static io.github.ohyusu.longo.durable.postgres.ManagedMaterialBundle.*;
import static io.github.ohyusu.longo.durable.postgres.ManagedOperationEvidence.*;
import static io.github.ohyusu.longo.durable.postgres.ManagedRefundToolContract.requireWrite;
import static io.github.ohyusu.longo.durable.postgres.ManagedRefundToolContract.verifyToolRoute;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.durable.effect.DurableToolReconciler;
import io.github.ohyusu.longo.durable.business.TrustedRefundAttempt;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.InteractionMaterialResolver;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.session.ReadDisclosureBinding;
import io.github.ohyusu.longo.durable.session.ReadDisclosureSource;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;

/**
 * First-party exact refund preparation/adoption bridge over the existing admission, receipts and CAS.
 * Preparation/adoption target I/O and Host resolution occur outside Session transactions. Disclosure
 * performs only a bounded current target check over an already verified original. No additional
 * scheduling or approval authority is created. Construction alone does not enable a strong profile.
 * @hidden
 */
public final class PostgresManagedRefundRuntime extends PostgresManagedRuntime
        implements InteractionMaterialResolver, EffectDisclosure, DurableToolExecutor, DurableToolReconciler {
    public static final String SUBMIT_REQUEST_SCHEMA = "cfa.submit-request/1";
    public static final String STEP_CONTEXT_SCHEMA = "cfa.durable-materialization-observation/1";
    public static final String CONVERSATION_SCHEMA = "cfa.durable-effective-conversation/1";
    public static final String PROVIDER_OPTIONS_SCHEMA = "cfa.durable-provider-options/1";
    public static final String TOOL_INPUT_SCHEMA = "cfa.refund-parameters/1";
    private static final String RAW = "opaque-bytes/v1";
    private static final JsonMapper JSON = JsonMapper
        .builder()
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();
    private final ManagedRefundHost host;
    private final PostgresRefundAuthority target;

    /**
     * Binds trusted execution inputs to the permanent-receipt refund target.
     * @param host retained publication and qualified-runtime composition with a service executor
     * @param target business authority that owns the original refund operation and receipt
     */
    public PostgresManagedRefundRuntime(ManagedRefundHost host, PostgresRefundAuthority target) {
        super(host);
        this.host = Objects.requireNonNull(host);
        this.target = Objects.requireNonNull(target);
        if (host.executor().kind() != ActorRef.Kind.SERVICE) {
            throw new IllegalArgumentException("A real service executor is required");
        }
        Objects.requireNonNull(host.sourceScope());
        Objects.requireNonNull(host.securityAuthority());
    }

    @Override
    protected void verifyAssembly(Assembly current, DataSource actualSourceDatabase) {
        if (!current.settings().profile().value().execution().actions().contains(EffectiveProfile.Action.RESPOND)
                || current.settings().interactionMaterials() != this || current.settings().effectDisclosure() != this) {
            throw new IllegalArgumentException(
                    "Exact refund requires its approval profile, Interaction resolver and disclosure authority");
        }
        target.verifyManagedDeployment(actualSourceDatabase);
    }

    @Override
    public void validateDeployment(DurableAgentDeployment deployment) {
        if (deployment.question().isPresent()) {
            throw new IllegalArgumentException("Exact refund does not support USER_QUESTION");
        }
        for (var tool : deployment.tools()) {
            if (tool.tool().tool().effectKind() == EffectKind.WRITE) {
                validateBinding(tool);
            } else if (tool.executor() == this || tool.reconciler().orElse(null) == this) {
                throw new IllegalArgumentException("READ_ONLY must use its own observation adapter");
            }
        }
    }

    @Override
    public Optional<String> captureMaterialization(DurableAgentContinuation input, String effectId,
            DurableAgentFrame observed, DurableEffectContext context) {
        return ManagedOperationEvidence.captureMaterialization(this, host,
                (release, step, actual, originalSession) -> host.materializationRuntime(release, step, actual),
                input, effectId, observed, context);
    }

    @Override
    public void verifyMaterialization(DurableAgentContinuation input, String effectId, String observationRef,
            DurableAgentProcessActions.Observation original) {
        ManagedOperationEvidence.verifyMaterialization(this, input, effectId, observationRef, original);
    }

    @Override
    public boolean requiresApproval(DurableToolBinding binding) {
        return Objects.requireNonNull(binding).tool().tool().effectKind() == EffectKind.WRITE;
    }

    @Override
    public Optional<String> prepare(DurableAgentFrame pending, DurableToolBinding binding, ToolCall sourceCall,
            DurableEffectContext preparation) {
        validateBinding(binding);
        Assembly a = assembly();
        EffectInvocation actual = nativePreparation(pending, sourceCall, preparation);
        validateReservation(pending, sourceCall);
        Origin origin = a.protocol().transaction(c -> origin(c, a, pending));
        verifyOriginalRegistration(a, origin);
        ManagedRefundHost.ToolLink link =
                exactTool(origin.invocation.releaseRef(), origin.registration, binding, sourceCall);
        ManagedRefundHost.RefundTarget refund = link.refundTarget().orElseThrow();
        ReleaseManifest release = Objects.requireNonNull(host.publication(origin.invocation.releaseRef()));
        same(release.digest(), origin.invocation.releaseRef(), "pinned Release");
        MaterialJoins.release(release);
        SessionBinding session = origin.sessionBinding;
        same(session.sessionRef(), origin.invocation.sessionRef(), "original Session binding");
        same(session.releaseRef(), release.digest(), "Session Release");
        same(session.effectiveProfileDigest(), origin.invocation.profile().digest(), "accepted profile");
        if (session.boundAt().isBefore(origin.invocation.sessionCreatedAt())
                || session.boundAt().isAfter(origin.invocation.boundAt())) {
            throw unavailable("Session binding was not frozen at or before its original Run bind");
        }
        PgWriteToolBinding selected = requireWrite(release, link.releaseToolBindingId());
        same(selected.sqlTemplate().digest(), PostgresRefundAuthority.sqlTemplateRef(), "actual fixed SQL template");
        Materialized materialized = a.protocol().transaction(c -> materialized(c, a, pending));
        var full = materialized.step().evidence();
        var deployment = a
            .deployments()
            .resolve(new DurableAgentBindingDigest(pending.bindingDigest()))
            .orElseThrow(() -> unavailable("Pinned deployment unavailable"));
        var exactModel = full.selectedModel(deployment);
        ManagedRefundHost.ModelLink model = host
            .models(release.digest())
            .stream()
            .filter(value -> value.provider().equals(full.modelProvider()) && value.modelId().equals(full.modelId())
                    && value.runtimeImplementationDigest().equals(exactModel.implementationDigest()))
            .reduce((x, y) -> {
                throw unavailable("Ambiguous selected model binding");
            })
            .orElseThrow(() -> unavailable("Actual Step model is not bound"));
        ExecutionRegistration.ModelRoute modelRoute =
                origin.registration.modelRoutes().get(model.releaseModelBindingId());
        if (modelRoute == null || !modelRoute.contribution().equals(model.provider())
                || !modelRoute.modelId().equals(model.modelId())
                || !modelRoute.runtimeImplementationRef().equals("sha256:" + model.runtimeImplementationDigest())) {
            throw unavailable("Original model execution registration differs");
        }
        if (!release.modelBindings().containsKey(model.releaseModelBindingId())) {
            throw unavailable("Selected model absent from Release");
        }
        List<String> visible = full
            .tools()
            .stream()
            .map(tool -> {
                DurableToolBinding resolved = tool.resolve(deployment);
                ManagedRefundHost.ToolLink visibleLink =
                        exactTool(release.digest(), origin.registration, resolved, null);
                ToolBinding declared = release.toolBindings().get(visibleLink.releaseToolBindingId());
                if (resolved.tool().tool().effectKind() == EffectKind.READ_ONLY
                        ? !(declared instanceof ReadToolBinding)
                        : !(declared instanceof PgWriteToolBinding)) {
                    throw unavailable("Visible Tool effect does not match its pinned Release branch");
                }
                return visibleLink.releaseToolBindingId();
            })
            .sorted()
            .toList();
        if (!visible.contains(link.releaseToolBindingId())) {
            throw unavailable("Tool was not visible in the exact Step");
        }
        var runtime = materialized.runtime();
        MaterialJoins.runtime(runtime.attestation(), runtime.compatibility(), runtime.descriptor(), release);
        schemaContent(release, session.resolvedDefaults());
        schemaContent(release, runtime.descriptor().environment());
        var trust = new CommandTrust(origin.invocation.sessionRef().scope(), host.sourceScope(),
                origin.invocation.submitCommandRef(), actor(origin.submit.actor()), actor(origin.submit.actor()),
                host.securityAuthority(), origin.invocation.acceptedAt());
        Bundle bundle = new Bundle();
        materialized.blocks().forEach(bundle::add);
        byte[] requestBytes = CommandIntentCodec.encodeRequest(origin.submit).bytes();
        SchemaContent request = content(bundle, release, SUBMIT_REQUEST_SCHEMA, requestBytes);
        var command = new CommandMaterial(origin.invocation.submitCommandRef(), CommandMaterial.Kind.SUBMIT,
                CommandIntentCodec.encode(origin.submit).digest(), trust.digest(), session.digest(), request,
                origin.invocation.acceptedAt(), origin.invocation.sourceVisibilityRevision());
        String businessKey = MaterialJoins.findRefundRequestId(command, origin.submit)
                .orElseThrow(() -> new PreparationRejected(PreparationRejected.Reason.INVALID_REQUEST));
        RefundParameters parameters = refundParameters(sourceCall);
        ResourceBinding resourceBinding = Objects.requireNonNull(session
                    .resourceBindings()
                    .get(refund.resourceBindingId()), "Frozen resource binding missing");
        TargetResource resource = TargetResource.order(resourceBinding.targetAuthorityId(), resourceBinding.tenantId(),
                resourceBinding.applicationId(), resourceBinding.accountId(), resourceBinding.namespace(),
                parameters.orderId());
        BusinessKey identity = new BusinessKey(resource.targetAuthorityId(), resource.tenantId(),
                resource.applicationId(), refund.operationNamespace(), businessKey);
        var business = new RefundIntent(identity, resource, parameters, selected
            .businessSemantics()
            .content()
            .digest());
        var permitted = target.checkRefundRequest(trust.actor(), identity, resource, parameters);
        switch (permitted.status()) {
            case DENIED -> throw new PreparationRejected(PreparationRejected.Reason.DENIED);
            case CONFLICT -> throw new PreparationRejected(PreparationRejected.Reason.CONFLICT);
            default -> {
            }
        }
        if (permitted.status() != PostgresRefundAuthority.Status.CONFIRMED
                || !permitted.value().orElseThrow().equals(parameters)) {
            throw unavailable("Original refund request preparation is not confirmed: " + permitted.status());
        }
        RunRef run = new RunRef(((EffectiveProfile.PgExecution) origin.invocation.profile().value().execution())
                    .transactionDomainRef(), pending.agentRunId());
        var step = new StepMaterial(new StepRef(run, materialized.step().materializationEffectId()),
                origin.invocation.turnRef(), origin.invocation.submitCommandRef(), command.digest(), trust.digest(),
                session.digest(), release.digest(), origin.invocation.committedHistoryHead(),
                content(bundle, release, STEP_CONTEXT_SCHEMA, materialized.bytes()),
                content(bundle, release, CONVERSATION_SCHEMA,
                        JSON.writeValueAsBytes(Map.of("messages", full.conversation()))), model.releaseModelBindingId(),
                visible, content(bundle, release, PROVIDER_OPTIONS_SCHEMA, JSON.writeValueAsBytes(full.modelOptions())),
                runtime.attestation().digest(), origin.invocation.sourceVisibilityRevision());
        var policy = new ApprovalPolicyMaterial(release.policies().approval());
        Instant preparedAt = actual.observedBeginInvocationAcceptedAt();
        Instant expiresAt = Instant.parse(pending.toolApprovalRequest().get("deadline").toString());
        if (!preparedAt.isBefore(expiresAt) || expiresAt.isAfter(preparation.deadline())) {
            throw unavailable("Original preparation deadline elapsed");
        }
        byte[] sourceBytes = sourceCall.input().raw().getBytes(StandardCharsets.UTF_8);
        var source = new PreparedOperationSource(origin.invocation.turnRef(), origin.invocation.submitCommandRef(),
                new OccurrenceRef(run, actual.effectId()), step.digest(), trust.digest(), session.digest(),
                release.digest(), sourceCall.id().value(), link.releaseToolBindingId(),
                content(bundle, release, TOOL_INPUT_SCHEMA, sourceBytes), refund.resourceBindingId(), policy.digest(),
                preparedAt, expiresAt, origin.invocation.sourceVisibilityRevision());
        var p = new PreparedCall(source, parameters, resource, new BusinessOperationIdentity(identity, business.digest()),
                selected.sqlTemplate().digest());
        MaterialJoins.prepared(p, step, command, trust, session, release, business, origin.submit,
                origin.invocation.profile(), policy);
        PreparedCallSource.verify(p, sourceCall);
        bundle.add(new MaterialBlock(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(origin.submit).bytes()));
        bundle.add(
                new MaterialBlock(origin.invocation.profile().value().schemaVersion(),
                        ProfileCodec.encode(origin.invocation.profile().value()).bytes()));
        for (Material value :
                List.of(release, session, runtime.descriptor(), runtime.compatibility(), runtime.attestation(), trust,
                        command, step, policy, business, p)) {
            bundle.add(value);
        }
        bundle.add(new MaterialBlock(RAW, PostgresRefundAuthority.sqlTemplateBytes()));
        closeBundle(bundle, release, runtime.descriptor(), origin.invocation.turnRef());
        a.protocol().transaction(c -> {
            Origin current = origin(c, a, pending);
            same(current.invocation, origin.invocation, "original admission and visibility");
            for (MaterialBlock block : bundle.blocks.values()) {
                String retained = PostgresSessionMaterials.retain(c, a.settings(), p.source().turnRef().sessionRef().scope(),
                        "TURN", p.source().turnRef().turnId(), block.schema, block.bytes);
                same(retained, block.digest(), "retained material digest");
            }
            return null;
        });
        return Optional.of(p.digest());
    }

    @Override
    public void adopted(DurableAgentContinuation pending, DurableAgentFrame frame, String approvalEffectId,
            String originalObservationRef, DurableAgentProcessActions.ApprovalObservation observation) {
        Assembly a = assembly();
        String preparedRef =
                WireScalars.digest(Objects.requireNonNull(pending.interaction().get("preparedCallRef")),
                        "preparedCallRef");
        Optional<VerifiedAppliedApproval> applied = a
            .authority()
            .observeApproval(pending.runId(), pending.interaction().get("requestRef"), preparedRef, approvalEffectId,
                    originalObservationRef);
        if (observation.decision().outcome() != DurableToolApprovalDecision.Outcome.APPROVED) {
            return;
        }
        VerifiedAppliedApproval verified =
                applied.orElseThrow(() -> unavailable("Native approval has not produced an exact applied fact"));
        var registration = target.registerAppliedApproval(host.executor(), verified);
        if (registration.status() != PostgresRefundAuthority.Status.CONFIRMED
                || !registration.value().orElseThrow().equals(verified.approvalFact().digest())) {
            throw unavailable("Original target approval registration is not confirmed: " + registration.status());
        }
    }

    @Override
    public PreparedCall preparedCall(String ref) {
        Assembly a = assembly();
        return a.protocol().transaction(c -> preparedOperation(c, ref));
    }

    @Override PreparedCall preparedOperation(Connection connection, String ref) throws SQLException {
        return PreparedCall.read(PostgresSessionMaterials.read(connection, assembly().settings(), ref,
                PreparedCall.SCHEMA), ref);
    }

    @Override
    public String viewRef(TrustedOwner viewer) {
        Objects.requireNonNull(viewer, "viewer");
        assembly();
        viewer.require(TrustedOwner.Action.READ);
        var actor = viewer.actor();
        ActorRef reader = new ActorRef(actor.issuerId(), actor.subjectId(), ActorRef.Kind.valueOf(actor.kind().name()));
        var observed = target.disclosureViewRef(reader);
        if (observed.status() != PostgresRefundAuthority.Status.CONFIRMED) {
            throw new SessionAuthorityException(SessionAuthorityException.Reason.STORE_UNAVAILABLE);
        }
        // The policy identity invalidates snapshots made before original READ provenance was required.
        // Target data changes still do not change this view; current permission changes do.
        return InternalMaterialCodec
            .encode(Map.of("schema", "cfa.managed-disclosure-view/2", "targetViewRef",
                            WireScalars.digest(observed.value().orElseThrow(), "disclosureViewRef")), 4096)
            .digest();
    }

    /**
     * Uses only the authenticated reader and the verified original target identity. No result is
     * cached: target permission loss or query uncertainty denies subsequent disclosure. The caller
     * supplies the validated P to avoid re-entering the source Session transaction from a view read.
     */
    @Override
    public boolean permits(TrustedOwner viewer, TurnRef exactTurn, PreparedCall verifiedOriginal) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(exactTurn, "exactTurn");
        Objects.requireNonNull(verifiedOriginal, "verifiedOriginal");
        Assembly a = assembly();
        if (!viewer.currentAuthority().test(TrustedOwner.Action.READ) || !exactTurn.equals(verifiedOriginal.source().turnRef())
                || !((EffectiveProfile.PgExecution) a.settings().profile().value().execution())
            .transactionDomainRef()
            .equals(verifiedOriginal.source().occurrenceRef().runRef().transactionDomainRef())
                || !host.sourceScope().tenantId().equals(verifiedOriginal.operation().identity().tenantId())
                || !host
            .sourceScope()
            .applicationId()
            .equals(verifiedOriginal.operation().identity().applicationId())) {
            return false;
        }
        var actor = viewer.actor();
        ActorRef reader = new ActorRef(actor.issuerId(), actor.subjectId(), ActorRef.Kind.valueOf(actor.kind().name()));
        try {
            var result = target.authorizeDisclosure(verifiedOriginal.operation(), verifiedOriginal.resource(), reader);
            return result.status() == PostgresRefundAuthority.Status.CONFIRMED
                    && result.value().filter(Boolean.TRUE::equals).isPresent();
        } catch (IllegalArgumentException outsideTarget) {
            return false;
        }
    }

    /**
     * Resolves immutable source facts only; no nested source transaction or current binding reconstruction.
     */
    @Override
    public Optional<ReadDisclosureBinding> bindRead(ReadDisclosureSource source) {
        Objects.requireNonNull(source);
        assembly();
        if (source.actualBinding().tool().tool().effectKind() != EffectKind.READ_ONLY) {
            throw unavailable("Read disclosure source is not a read binding");
        }
        ExecutionRegistration registration = source
            .executionRegistration()
            .orElseThrow(() -> unavailable("Original read execution registration unavailable"));
        same(registration.releaseRef(), source.releaseRef(), "original read registration Release");
        verifyRegistration(assembly(), source.deploymentDigest(), registration);
        ManagedRefundHost.ToolLink link =
                exactTool(source.releaseRef(), registration, source.actualBinding(), source.sourceCall());
        ReleaseManifest release = Objects.requireNonNull(host.publication(source.releaseRef()));
        same(release.digest(), source.releaseRef(), "original read Release");
        MaterialJoins.release(release);
        if (!(release.toolBindings().get(link.releaseToolBindingId()) instanceof ReadToolBinding read)
                || !(release.resourceContracts().get(read.resourceSlot()) instanceof ReadResourceContract resource)) {
            throw unavailable("Original Release read resource declaration unavailable");
        }
        SessionBinding session =
                source
            .sessionBinding()
            .orElseThrow(() -> unavailable("Original CREATE binding unavailable"));
        registration.validateSessionBinding(session);
        same(session.sessionRef(), source.turnRef().sessionRef(), "original read Session");
        same(session.releaseRef(), release.digest(), "read Session Release");
        same(session.effectiveProfileDigest(), source.profile().digest(), "read accepted profile");
        if (session.boundAt().isBefore(source.sessionCreatedAt()) || session.boundAt().isAfter(source.boundAt())) {
            throw unavailable("Read Session binding was not frozen before its original Run");
        }
        var matching = session
            .resourceBindings()
            .entrySet()
            .stream()
            .filter(entry -> entry.getValue().resourceSlot().equals(read.resourceSlot()))
            .toList();
        if (matching.size() != 1) {
            throw unavailable("Original read resource binding is missing or ambiguous");
        }
        var selected = matching.get(0);
        ResourceBinding frozen = selected.getValue();
        same(frozen.credentialSlot(), read.credentialSlot(), "read credential slot");
        same(resource.credentialSlot(), read.credentialSlot(), "read resource credential slot");
        var credential = release.credentialSlots().get(read.credentialSlot());
        if (credential == null) {
            throw unavailable("Read credential declaration unavailable");
        }
        same(frozen.resolverContractRef(), credential.resolverContract().content().digest(), "read resolver contract");
        same(frozen.audience(), credential.audience(), "read credential audience");
        Optional<TargetResource> targetResource = Objects.requireNonNull(host.readTarget(source, frozen));
        return targetResource.map(exact -> new ReadDisclosureBinding(ReadDisclosureBinding.Kind.TARGET_RESOURCE,
                source.turnRef(), release, link.releaseToolBindingId(), read.resourceSlot(),
                resource.contract().content().digest(), read.credentialSlot(), Optional.of(session),
                Optional.of(selected.getKey()), Optional.of(exact)));
    }

    @Override
    public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
        Objects.requireNonNull(viewer);
        Objects.requireNonNull(original);
        assembly();
        if (original.kind() != ReadDisclosureBinding.Kind.TARGET_RESOURCE
                || !viewer.currentAuthority().test(TrustedOwner.Action.READ)) {
            return false;
        }
        TargetResource resource = original.target().orElseThrow();
        if (!host.sourceScope().tenantId().equals(resource.tenantId())
                || !host.sourceScope().applicationId().equals(resource.applicationId())) {
            return false;
        }
        var actor = viewer.actor();
        ActorRef reader = new ActorRef(actor.issuerId(), actor.subjectId(), ActorRef.Kind.valueOf(actor.kind().name()));
        try {
            var result = target.authorizeReadDisclosure(resource, reader);
            return result.status() == PostgresRefundAuthority.Status.CONFIRMED
                    && result.value().filter(Boolean.TRUE::equals).isPresent();
        } catch (IllegalArgumentException outsideTarget) {
            return false;
        }
    }

    @Override
    public CommandTrust commandTrust(String ref) {
        Assembly a = assembly();
        return a.protocol().transaction(c -> commandTrust(c, ref));
    }

    @Override
    public PreparedCallView.Implementation implementation(PreparedCall p) {
        ReleaseManifest release = host.publication(p.source().releaseRef());
        same(release.digest(), p.source().releaseRef(), "view Release");
        PgWriteToolBinding tool = requireWrite(release, p.source().toolBindingId());
        ArtifactReference artifact = release
            .executionArtifacts()
            .classpath()
            .stream()
            .filter(value -> value.artifactId().equals(tool.implementation().artifactId()))
            .findFirst()
            .orElseThrow(() -> unavailable("Implementation artifact is not retained by Release"));
        same(p.sqlTemplateRef(), tool.sqlTemplate().digest(), "view SQL");
        return PreparedCallView.Implementation.of(p.source().releaseRef(), p.source().toolBindingId(), artifact.content().digest(),
                tool.implementation().entrypoint(), tool.implementation().abi(), p.sqlTemplateRef());
    }

    /**
     * Exact first-party executable binding; opaque implementation hashes alone cannot enable writes.
     * @param binding WRITE binding that must use this runtime for dispatch and reconciliation
     * @hidden
     */
    public void validateBinding(DurableToolBinding binding) {
        if (Objects.requireNonNull(binding).tool().tool().effectKind() != EffectKind.WRITE) {
            throw new IllegalArgumentException("The refund runtime only executes WRITE bindings");
        }
        if (binding.executor() != this || binding.reconciler().orElse(null) != this
                || binding.recoveryPlan().mode() != EffectRecoveryPlan.Mode.RECONCILE) {
            throw new IllegalArgumentException(
                    "Managed refund requires this same runtime for dispatch and reconciliation");
        }
    }

    @Override
    public ToolResult execute(ToolInvocation invocation, DurableEffectContext context) {
        Assembly a = assembly();
        EffectInvocation actual = nativeAttempt(invocation, context, "DISPATCH");
        PreparedCall p = originalCall(invocation, context);
        var pointer = a.protocol().transaction(c -> adoptionPointer(c, a, p));
        VerifiedAppliedApproval approved = a
            .authority()
            .observeApproval(actual.runId(), pointer.requestRef(), p.digest(), pointer.effectId(), pointer.observationRef())
            .orElseThrow(() -> unavailable("Original native approval is unavailable"));
        same(approved.preparedCall().digest(), p.digest(), "native approved call");
        Reservation reservation =
                a
            .protocol()
            .transaction(c -> reservation(c, a, p, invocation, approved.submitTrust()));
        ReleaseManifest release = Objects.requireNonNull(host.publication(p.source().releaseRef()));
        same(release.digest(), p.source().releaseRef(), "dispatch Release");
        MaterialJoins.release(release);
        ManagedRefundHost.DispatchInputs supplied =
                Objects.requireNonNull(host.dispatch(p, actual), "Actual dispatch inputs missing");
        MaterialJoins.runtime(supplied.attestation(), supplied.compatibility(), supplied.descriptor(), release);
        schemaContent(release, supplied.descriptor().environment());
        if (supplied.attestation().observedAt().isAfter(actual.observedBeginInvocationAcceptedAt())) {
            throw unavailable("Dispatch runtime qualification was not observed by invocation admission");
        }
        SessionBinding binding = a
            .protocol()
            .transaction(c -> SessionBinding.read(PostgresSessionMaterials.read(c, a.settings(), p.source().sessionBindingRef(),
                            SessionBinding.SCHEMA), p.source().sessionBindingRef()));
        ResourceBinding resource = Objects.requireNonNull(binding.resourceBindings().get(p.source().resourceBindingId()));
        CredentialResolutionEvidence credential = supplied.credential();
        same(credential.credentialSlot(), resource.credentialSlot(), "actual credential slot");
        same(credential.credentialAuthorityId(), resource.credentialRef().authorityId(), "actual credential authority");
        same(credential.logicalCredentialId(), resource.credentialRef().logicalId(), "actual logical credential");
        same(credential.resolvedAccountId(), resource.accountId(), "actual credential account");
        same(credential.targetAuthorityId(), resource.targetAuthorityId(), "actual credential target");
        same(credential.audience(), resource.audience(), "actual credential audience");
        if (credential.resolvedAt().isBefore(actual.observedBeginInvocationAcceptedAt())) {
            throw unavailable("Credential resolution was not observed during this actual dispatch");
        }
        InvocationAuthority nativeEvidence = new InvocationAuthority(new OccurrenceRef(p.source().occurrenceRef().runRef(),
                        actual.effectId()), "sha256:" + actual.leaseTokenFingerprint(), actual.dispatchAttemptNo(),
                actual.claimAuthorityTime(), actual.leaseUntilAtClaim(), actual.observedBeginInvocationAcceptedAt());
        Bundle bundle = new Bundle();
        reservation.blocks().forEach(bundle::add);
        for (Material value :
                List.of(release, supplied.attestation(), supplied.compatibility(), supplied.descriptor(), nativeEvidence)) {
            bundle.add(value);
        }
        closeBundle(bundle, release, supplied.descriptor(), p.source().turnRef());
        retain(a, p, bundle);
        // Floor only this transient execution bound; the original P/Wait and reservation deadline are unchanged.
        Instant attemptDeadline = context.deadline().truncatedTo(ChronoUnit.MICROS);
        var attempt = new TrustedRefundAttempt(host.executor(), nativeEvidence, credential, reservation.budget(),
                supplied.attestation().digest(), p.digest(), p.source().sourceToolCallId(), p.source().toolBindingId(), attemptDeadline);
        var result = target.executeRefund(approved, attempt);
        if (result.status() == PostgresRefundAuthority.Status.CONFIRMED) {
            PostgresRefundAuthority.Receipt receipt = result.value().orElseThrow();
            MaterialJoins.originalReceipt(p.operation(), p.resource(), receipt.receipt());
            if (receipt.dispatch().executionAuthority().invocationAuthorityRef().equals(nativeEvidence.digest())) {
                MaterialJoins.dispatch(receipt.dispatch(), p, approved.approvalFact(), approved.submitTrust(),
                        approved.approverTrust(), binding, nativeEvidence, supplied.attestation(),
                        new ToolDispatchBinding(nativeEvidence.occurrenceRef(), p.digest(), p.source().stepMaterialRef(),
                                p.source().turnRef(), p.source().toolBindingId(), p.source().sourceToolCallId()));
                MaterialJoins.receipt(receipt.receipt(), receipt.result(), receipt.dispatch(), p,
                        approved.approvalFact());
            }
            retainReceipt(a, p, receipt);
            return toolResult(receipt);
        }
        return switch (result.status()) {
            case DENIED, CONFLICT, ATTEMPT_ROLLED_BACK -> ToolResult.failure("REFUND_ATTEMPT_" + result
                                .status()
                                .name(), result.reason());
            case UNKNOWN, UNCONFIRMED -> ToolResult.unknown("REFUND_OUTCOME_UNKNOWN", result.reason());
            default -> throw unavailable("Unexpected target dispatch result");
        };
    }

    @Override
    public EffectReconcileOutcome<ToolResult> reconcile(ToolInvocation invocation, DurableEffectContext context) {
        Assembly a = assembly();
        nativeAttempt(invocation, context, "RECONCILE");
        PreparedCall p = originalCall(invocation, context);
        // Query uses current target service recovery permission. It neither refreshes AF nor reserves business units.
        var result = target.queryRefund(p.operation(), p.resource(), host.executor());
        if (result.status() != PostgresRefundAuthority.Status.CONFIRMED) {
            return new EffectReconcileOutcome.StillUnknown<>();
        }
        var original = result.value().orElseThrow();
        MaterialJoins.originalReceipt(p.operation(), p.resource(), original.receipt());
        retainReceipt(a, p, original);
        return new EffectReconcileOutcome.ConfirmedResult<>(toolResult(original));
    }

    private PreparedCall originalCall(ToolInvocation invocation, DurableEffectContext context) {
        PreparedCall p =
                preparedCall(context
            .preparedCallRef()
            .orElseThrow(() -> unavailable("Original PreparedCall missing")));
        same(p.source().occurrenceRef().runRef().runId(), invocation.runId().value(), "original call Run");
        Assembly a = assembly();
        var retained = a
            .protocol()
            .transaction(c -> PostgresSessionBindings.readRetained(c, a.settings(), a.protocol().scope(),
                    p.source().turnRef().sessionRef()));
        ExecutionRegistration registration = retained.registration();
        same(registration.releaseRef(), p.source().releaseRef(), "original call registration Release");
        verifyRegistration(a, retained.definitionDigest(), registration);
        ManagedRefundHost.ToolLink link = host
            .tools(p.source().releaseRef())
            .stream()
            .filter(v -> v.releaseToolBindingId().equals(p.source().toolBindingId()))
            .findFirst()
            .orElseThrow(() -> unavailable("Original Tool binding unavailable"));
        verifyToolRoute(registration, link);
        ManagedRefundHost.RefundTarget refund =
                link
            .refundTarget()
            .orElseThrow(() -> unavailable("Read mappings cannot execute refunds"));
        same(p.source().resourceBindingId(), refund.resourceBindingId(), "original refund resource binding");
        same(p.operation().identity().namespace(), refund.operationNamespace(), "original refund operation namespace");
        same(invocation.toolName(), link.toolName(), "actual Tool name");
        PreparedCallSource.verify(p,
                ToolCall.of(invocation.callId(), invocation.toolName(), invocation.input(), Map.of()));
        return p;
    }

    static void validateReservation(DurableAgentFrame frame, ToolCall source) {
        ManagedOperationEvidence.validateReservation(frame, source);
    }

    private static void retain(Assembly a, PreparedCall p, Bundle bundle) {
        a.protocol().transaction(c -> {
            for (MaterialBlock block : bundle.blocks.values()) {
                same(PostgresSessionMaterials.retain(c, a.settings(), p.source().turnRef().sessionRef().scope(), "TURN",
                                p.source().turnRef().turnId(), block.schema, block.bytes), block.digest(),
                        "retained dispatch evidence");
            }
            return null;
        });
    }

    private static void retainReceipt(Assembly a, PreparedCall p, PostgresRefundAuthority.Receipt receipt) {
        Bundle observed = new Bundle();
        observed.add(receipt.receipt());
        observed.add(receipt.result());
        observed.add(receipt.dispatch());
        retain(a, p, observed);
    }

    private static ToolResult toolResult(PostgresRefundAuthority.Receipt receipt) {
        // The original target materials keep their original P/AF/Release; replay never relabels provenance.
        return ToolResult.successJson(
                new String(InternalMaterialCodec
                            .encode(Map.of("receiptRef", receipt.receipt().digest(), "resultRef",
                                            receipt.result().digest(), "refundId", receipt.result().refundId(),
                                            "currency", "CNY", "amountMinor",
                                            Long.toString(receipt.result().amountMinor()), "orderVersionAfter",
                                            Long.toString(receipt.result().orderVersionAfter())), 4096)
                            .bytes(), StandardCharsets.UTF_8));
    }

    private ManagedRefundHost.ToolLink exactTool(String releaseRef, ExecutionRegistration registration,
            DurableToolBinding binding, ToolCall call) {
        same(registration.releaseRef(), releaseRef, "Tool registration Release");
        if (call != null) {
            same(call.toolName(), binding.toolName(), "original Tool name");
        }
        ManagedRefundHost.ToolLink link = host
            .tools(releaseRef)
            .stream()
            .filter(value -> value.toolName().equals(binding.toolName())
                    && value.provider().equals(binding.tool().provider())
                    && value.runtimeImplementationDigest().equals(binding.implementationDigest()))
            .reduce((x, y) -> {
                throw unavailable("Ambiguous actual Tool binding");
            })
            .orElseThrow(() -> unavailable("Actual Tool implementation is not bound by its original Release"));
        if (link.refundTarget().isPresent() != (binding.tool().tool().effectKind() == EffectKind.WRITE)) {
            throw unavailable("Tool effect and Host mapping branch differ");
        }
        verifyToolRoute(registration, link);
        return link;
    }

    private static ActorRef actor(CommandIntentInput.IntentActor actor) {
        return new ActorRef(actor.issuerId(), actor.subjectId(), ActorRef.Kind.valueOf(actor.kind().name()));
    }

    private void closeBundle(Bundle bundle, ReleaseManifest release, RuntimeDescriptor runtime, TurnRef owner) {
        if (release.toolBindings().values().stream().anyMatch(WorkspaceToolBinding.class::isInstance)
                || release.resourceContracts().values().stream().anyMatch(WorkspaceResourceContract.class::isInstance))
            throw unavailable("Refund runtime requires its original Release branch");
        ManagedMaterialBundle.closeBundle(bundle, release, runtime, owner, host);
    }
}
