package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import java.util.*;
import static io.github.ohyusu.longo.durable.material.MaterialValues.same;
import static io.github.ohyusu.longo.durable.material.MaterialValues.invalid;

/**
 * Structural checks between related durable materials. These checks do not authenticate a caller, manufacture native facts,
 * consult current grants, or prove target commit. The PG/runtime owners supply those independent facts.
 * @hidden
 */
public final class MaterialJoins {
    private MaterialJoins() {
    }

    /**
     * Validates the complete policy identity against the exact retained Release.
     *
     * @param policy original approval policy material
     * @param release original publication declaring the complete approval binding
     * @throws IllegalArgumentException if the policy binding differs from that publication
     */
    public static void approvalPolicy(ApprovalPolicyMaterial policy, ReleaseManifest release) {
        same(policy.binding(), release.policies().approval(), "complete approval policy");
    }

    /**
     * Validates internal Release reference closure. Fetching/pinning artifact bytes and publisher/runtime qualification remains separate.
     *
     * @param release original publication whose artifacts, implementations, codecs and resource slots are joined
     * @throws IllegalArgumentException if declared references, platform constraints or slot associations are inconsistent
     */
    public static void release(ReleaseManifest release) {
        Objects.requireNonNull(release);
        release.policies().skillMaterials().ifPresent(materials -> {
            SkillMaterials.metadata(release.policies().skills().orElseThrow().configuration(), SkillMaterials.SNAPSHOT_SCHEMA);
            SkillMaterials.metadata(materials.reviewPolicy(), SkillMaterials.REVIEW_POLICY_SCHEMA);
            SkillMaterials.metadata(materials.review(), SkillMaterials.REVIEW_SCHEMA);
        });
        if (release.executionArtifacts().platform().javaFeature() < 21) {
            throw invalid("Release Java floor");
        }
        Set<String> artifacts = new HashSet<>();
        for (ArtifactReference artifact : release.executionArtifacts().classpath()) {
            if (!artifacts.add(artifact.artifactId())) {
                throw invalid("duplicate classpath artifact");
            }
        }
        Set<String> nativeArtifacts = new HashSet<>();
        for (ArtifactReference artifact : release.executionArtifacts().platform().nativeLibraries()) {
            if (!nativeArtifacts.add(artifact.artifactId())) {
                throw invalid("duplicate native artifact");
            }
        }
        for (ImplementationDescriptor implementation : MaterialClosure.implementations(release)) {
            if (!artifacts.contains(implementation.artifactId())) {
                throw invalid("missing implementation artifact");
            }
        }
        for (String id : release.runtimeContract().requiredCodecIds()) {
            if (!release.codecs().containsKey(id)) {
                throw invalid("missing required codec");
            }
        }
        for (CodecDescriptor codec : release.codecs().values()) {
            for (String artifact : codec.dependencyArtifactIds()) {
                if (!artifacts.contains(artifact)) {
                    throw invalid("missing codec dependency artifact");
                }
            }
        }
        for (SchemaContent content : MaterialClosure.contents(release)) {
            CodecDescriptor codec = release.codecs().get(content.codecId());
            if (codec == null) {
                throw invalid("missing content codec");
            }
            same(codec.schemaId(), content.schemaId(), "content codec schema");
            same(codec.schemaRevision(), content.schemaRevision(), "content codec revision");
        }
        for (ModelBinding model : release.modelBindings().values()) {
            CredentialSlot slot = release.credentialSlots().get(model.credentialSlot());
            if (slot == null || !slot.requiredActions().contains(CredentialSlot.RequiredActions.MODEL_INFER)) {
                throw invalid("model credential slot");
            }
        }
        for (ToolBinding branch : release.toolBindings().values()) {
            if (branch instanceof WorkspaceToolBinding tool) {
                if (!(release.resourceContracts().get(tool.resourceSlot()) instanceof WorkspaceResourceContract)) {
                    throw invalid("Workspace resource kind");
                }
                continue;
            }
            String resource, credential;
            if (branch instanceof PgWriteToolBinding tool) {
                resource = tool.resourceSlot();
                credential = tool.credentialSlot();
                if (!(release.resourceContracts().get(resource) instanceof PgResourceContract)) {
                    throw invalid("refund resource kind");
                }
            } else if (branch instanceof BusinessToolBinding tool) {
                resource = tool.resourceSlot();
                credential = tool.credentialSlot();
                if (!(release.resourceContracts().get(resource) instanceof BusinessResourceContract))
                    throw invalid("business resource kind");
            } else if (branch instanceof ReadToolBinding tool) {
                resource = tool.resourceSlot();
                credential = tool.credentialSlot();
                if (!(release.resourceContracts().get(resource) instanceof ReadResourceContract)) {
                    throw invalid("read resource kind");
                }
            } else {
                throw invalid("tool kind");
            }
            CredentialSlot slot = release.credentialSlots().get(credential);
            if (slot == null || (branch instanceof ReadToolBinding
                    && !slot.requiredActions().contains(CredentialSlot.RequiredActions.READ_RESOURCE))) {
                throw invalid("tool credential slot");
            }
            ResourceContract target = release.resourceContracts().get(resource);
            String required = target instanceof PgResourceContract pg
                    ? pg.credentialSlot()
                    : target instanceof BusinessResourceContract business ? business.credentialSlot()
                    : ((ReadResourceContract) target).credentialSlot();
            same(required, credential, "resource credential slot");
        }
    }

    /**
     * Exact RuntimeAttestation tuple. Authority approval/current revocation must be checked by the runtime owner.
     *
     * @param attestation retained attestation linking the original publication, descriptor and compatibility evidence
     * @param compatibility original qualification result for that exact publication and descriptor
     * @param descriptor actual runtime description supplied by its owner
     * @param release original publication declaring the required platform and native libraries
     * @throws IllegalArgumentException if content identities or required platform properties differ
     */
    public static void runtime(RuntimeAttestation attestation, RuntimeCompatibility compatibility,
            RuntimeDescriptor descriptor, ReleaseManifest release) {
        same(attestation.releaseRef(), release.digest(), "runtime Release");
        same(compatibility.releaseRef(), release.digest(), "compatibility Release");
        same(attestation.runtimeDescriptorRef(), descriptor.digest(), "actual runtime");
        same(compatibility.runtimeDescriptorRef(), descriptor.digest(), "qualified runtime");
        same(attestation.compatibilityRef(), compatibility.digest(), "compatibility digest");
        PlatformRequirements platform = release.executionArtifacts().platform();
        if (descriptor.javaFeature() < 21 || descriptor.javaFeature() < platform.javaFeature()) {
            throw invalid("runtime Java feature");
        }
        same(descriptor.osFamily().name(), platform.osFamily().name(), "runtime OS");
        same(descriptor.architecture().name(), platform.architecture().name(), "runtime architecture");
        same(descriptor.nativeLibraries(), platform.nativeLibraries(), "native libraries");
    }

    /**
     * Validates exact original command/trust/request references, including actor and delegation absence.
     *
     * @param command original accepted SUBMIT or RESPOND material
     * @param trust authentication facts retained for that original command
     * @param binding original CREATE binding for the command's Session
     * @param input original intent whose canonical request bytes and actor must match
     * @throws IllegalArgumentException if identities, actor, target, request bytes or supported command kind differ
     */
    public static void command(CommandMaterial command, CommandTrust trust, SessionBinding binding,
            CommandIntentInput input) {
        Objects.requireNonNull(command);
        Objects.requireNonNull(trust);
        Objects.requireNonNull(binding);
        Objects.requireNonNull(input);
        if (input.delegation().isPresent()) {
            throw invalid("delegation unsupported");
        }
        same(command.commandRef(), trust.commandRef(), "command trust");
        same(command.trustRef(), trust.digest(), "trust digest");
        same(command.acceptedAt(), trust.acceptedAt(), "command acceptedAt");
        same(command.sessionBindingRef(), binding.digest(), "command binding");
        same(command.commandRef().scope(), binding.sessionRef().scope(), "command binding scope");
        same(trust.actor(), actor(input.actor()), "original command actor");
        same(command.requestIntentRef(), CommandIntentCodec.encode(input).digest(), "original intent");
        verifyBlob(command.requestContent().content(), CommandIntentCodec.encodeRequest(input).bytes());
        if (input instanceof CommandIntentInput.Submit submit) {
            same(command.kind(), CommandMaterial.Kind.SUBMIT, "submit kind");
            same(submit.target(), binding.sessionRef(), "submit target");
        } else if (input instanceof CommandIntentInput.Respond response) {
            same(command.kind(), CommandMaterial.Kind.RESPOND, "response kind");
            same(response.target().turnRef().sessionRef(), binding.sessionRef(), "response target");
        } else {
            throw invalid("strong command kind");
        }
    }

    /**
     * Reads the key only from the exact original SUBMIT after checking its canonical request material.
     *
     * @param command original accepted SUBMIT material
     * @param original original SUBMIT intent containing the business metadata
     * @return exact opaque refundRequestId from that verified request
     * @throws IllegalArgumentException if request identity or bytes differ, or the required metadata is invalid
     */
    public static String refundRequestId(CommandMaterial command, CommandIntentInput.Submit original) {
        return findRefundRequestId(command, original).orElseThrow(() -> invalid("refundRequestId missing or invalid"));
    }

    /**
     * Distinguishes a verified request without a valid business key from unverifiable original evidence.
     *
     * @param command original accepted SUBMIT material
     * @param original original SUBMIT intent
     * @return the valid key, or empty when the request cannot identify a refund
     * @throws IllegalArgumentException if the original kind, intent or content differs
     */
    public static Optional<String> findRefundRequestId(CommandMaterial command, CommandIntentInput.Submit original) {
        same(command.kind(), CommandMaterial.Kind.SUBMIT, "submit kind");
        same(command.requestIntentRef(), CommandIntentCodec.encode(original).digest(), "original submit intent");
        verifyBlob(command.requestContent().content(), CommandIntentCodec.encodeRequest(original).bytes());
        String key = original.request().input().metadata().map(values -> values.get("refundRequestId")).orElse(null);
        if (key == null) return Optional.empty();
        try {
            return Optional.of(WireScalars.opaqueRef(key, "refundRequestId"));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /**
     * Validates P against the exact original command, Step, Release, resolved binding and business intent.
     *
     * @param call frozen PreparedCall whose complete original associations are checked
     * @param step materialized step that selected the visible Tool and Model bindings
     * @param command original accepted SUBMIT material
     * @param trust authentication facts retained with that original SUBMIT
     * @param binding original CREATE binding containing resolved resources, models and profile identity
     * @param release exact publication used by that Session and step
     * @param intent frozen refund business identity, target and parameters
     * @param original original SUBMIT intent supplying the refund request key
     * @param profile retained effective profile for the strong refund path
     * @param approvalPolicy complete original approval policy from the publication
     * @throws IllegalArgumentException if the profile, source, policy, resource or business-intent joins differ
     */
    public static void prepared(PreparedCall call, StepMaterial step, CommandMaterial command, CommandTrust trust,
            SessionBinding binding, ReleaseManifest release, RefundIntent intent, CommandIntentInput.Submit original,
            EffectiveProfile profile, ApprovalPolicyMaterial approvalPolicy) {
        // Optional capabilities do not change the validated execution contract. The original
        // profile digest and every source/binding association are checked by preparedSource.
        if (!profile.value().id().equals("pg-trusted-write")) {
            throw invalid("strong refund profile");
        }
        preparedSource(call.source(), step, command, trust, binding, release, original, profile, approvalPolicy);
        ToolBinding selected = release.toolBindings().get(call.source().toolBindingId());
        if (!(selected instanceof PgWriteToolBinding tool)) {
            throw invalid("Tool is not exact refund binding");
        }
        same(call.sqlTemplateRef(), tool.sqlTemplate().digest(), "frozen SQL template");
        same(call.operation().intentRef(), intent.digest(), "refund intent digest");
        same(call.operation().identity(), intent.operation(), "refund business identity");
        same(call.resource(), intent.resource(), "refund resource");
        same(call.finalParameters(), intent.parameters(), "refund parameters");
        same(intent.businessSemanticsRef(), tool.businessSemantics().content().digest(), "business semantics");
        same(call.operation().identity().businessKey(), refundRequestId(command, original), "original refund request");
        ResourceBinding resource =
                Objects.requireNonNull(binding.resourceBindings().get(call.source().resourceBindingId()), "resource binding");
        same(resource.resourceSlot(), tool.resourceSlot(), "Tool resource slot");
        same(resource.credentialSlot(), tool.credentialSlot(), "Tool credential slot");
        resource(call.resource(), resource);
        same(trust.scopeContext().tenantId(), resource.tenantId(), "trusted target tenant");
        same(trust.scopeContext().applicationId(), resource.applicationId(), "trusted target application");
        if (!release.resourceContracts().containsKey(tool.resourceSlot())
                || !(release.resourceContracts().get(tool.resourceSlot()) instanceof PgResourceContract)) {
            throw invalid("refund resource contract");
        }
        if (!release.credentialSlots().containsKey(tool.credentialSlot())) {
            throw invalid("refund credential slot");
        }
    }

    /** Checks an original Workspace proposal against retained causal materials and independently resolved target. */
    public static void preparedWorkspace(PreparedOperation call, StepMaterial step, CommandMaterial command,
            CommandTrust trust, SessionBinding binding, ReleaseManifest release, CommandIntentInput.Submit original,
            EffectiveProfile profile, ApprovalPolicyMaterial approvalPolicy, WorkspaceTarget originalTarget) {
        if (!(call instanceof PreparedWorkspaceMutation || call instanceof PreparedWorkspaceCommand)
                || !io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.workspaceOperations(profile)) {
            throw invalid("Workspace prepared capability");
        }
        PreparedOperationSource source = call.source();
        preparedSource(source, step, command, trust, binding, release, original, profile, approvalPolicy);
        if (!profile.value().formats().materialReaders().contains(call.schema())
                || !profile.value().formats().materialWriters().contains(call.schema())) {
            throw invalid("Workspace prepared format capability");
        }
        if (!(release.toolBindings().get(source.toolBindingId()) instanceof WorkspaceToolBinding tool)
                || !tool.kind().equals(call.kind())) {
            throw invalid("Workspace Tool branch");
        }
        same(source.resourceBindingId(), tool.resourceSlot(), "Workspace resource slot");
        if (binding.resourceBindings().containsKey(source.resourceBindingId())
                || !(release.resourceContracts().get(tool.resourceSlot()) instanceof WorkspaceResourceContract resource)) {
            throw invalid("Workspace resource domain binding");
        }
        WorkspaceTarget target = call instanceof PreparedWorkspaceMutation mutation
                ? mutation.target() : ((PreparedWorkspaceCommand) call).target();
        same(target, Objects.requireNonNull(originalTarget), "original Workspace relationship");
        same(target.sessionRef(), binding.sessionRef(), "Workspace Session");
        same(target.executionDomainRef(), resource.executionDomainRef(), "Workspace execution domain");
    }

    /** Joins business preparation to the original Session and fixed Release target, without resolving a new identity. */
    public static void preparedBusiness(PreparedBusinessOperation call, StepMaterial step, CommandMaterial command,
            CommandTrust trust, SessionBinding binding, ReleaseManifest release, CommandIntentInput.Submit original,
            EffectiveProfile profile, ApprovalPolicyMaterial approvalPolicy) {
        if (!io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities.businessOperations(profile)
                || !profile.value().formats().materialReaders().contains(call.schema())
                || !profile.value().formats().materialWriters().contains(call.schema()))
            throw invalid("business prepared capability");
        preparedSource(call.source(), step, command, trust, binding, release, original, profile, approvalPolicy);
        businessTarget(call, binding, release);
        same(trust.scopeContext().tenantId(), call.resource().tenantId(), "trusted business tenant");
        same(trust.scopeContext().applicationId(), call.resource().applicationId(), "trusted business application");
    }

    /** Rechecks the frozen target/receipt namespace using original retained declarations only. */
    public static void businessTarget(PreparedBusinessOperation call, SessionBinding binding, ReleaseManifest release) {
        if (!(release.toolBindings().get(call.source().toolBindingId()) instanceof BusinessToolBinding tool)
                || !(release.resourceContracts().get(tool.resourceSlot()) instanceof BusinessResourceContract contract))
            throw invalid("business Tool/resource branch");
        ResourceBinding resolved = binding.resourceBindings().get(call.source().resourceBindingId());
        if (resolved == null) throw invalid("business original resource binding");
        same(resolved.resourceSlot(), tool.resourceSlot(), "business resource slot");
        same(resolved.credentialSlot(), tool.credentialSlot(), "business credential slot");
        same(contract.credentialSlot(), tool.credentialSlot(), "business resource credential");
        resource(call.resource(), resolved);
        same(call.resource().kind(), contract.resourceKind(), "business resource kind");
        same(call.resource().resourceId(), contract.resourceId(), "fixed business resource");
        same(call.operation().scope(), contract.businessScope(), "original receipt namespace");
    }

    /** Exact original business identity and full target domain; result status does not establish application. */
    public static void businessReceipt(PreparedBusinessOperation original, BusinessReceipt receipt) {
        Objects.requireNonNull(original); Objects.requireNonNull(receipt);
        same(original.resource(), receipt.resource(), "original business receipt target");
        same(original.operation(), receipt.operation(), "original business receipt operation and intent");
    }

    private static void preparedSource(PreparedOperationSource source, StepMaterial step, CommandMaterial command,
            CommandTrust trust, SessionBinding binding, ReleaseManifest release, CommandIntentInput.Submit original,
            EffectiveProfile profile, ApprovalPolicyMaterial approvalPolicy) {
        if (!profile.value().formats().materialReaders().contains(release.schema())
                || !profile.value().formats().materialWriters().contains(release.schema())) {
            throw invalid("accepted Release material capability");
        }
        command(command, trust, binding, original);
        release(release);
        approvalPolicy(approvalPolicy, release);
        same(source.approvalPolicyRef(), approvalPolicy.digest(), "prepared approval policy");
        same(binding.effectiveProfileDigest(), profile.digest(), "accepted effective profile");
        same(source.stepMaterialRef(), step.digest(), "prepared Step");
        same(step.commandMaterialRef(), command.digest(), "Step command");
        same(source.submitCommandRef(), command.commandRef(), "prepared submit");
        same(step.submitCommandRef(), command.commandRef(), "Step submit");
        same(source.turnRef(), step.turnRef(), "prepared Turn");
        same(source.turnRef().sessionRef(), binding.sessionRef(), "prepared Session");
        same(source.occurrenceRef().runRef(), step.stepRef().runRef(), "preparation Run");
        same(source.commandTrustRef(), trust.digest(), "prepared trust");
        same(step.trustRef(), trust.digest(), "Step trust");
        same(source.sessionBindingRef(), binding.digest(), "prepared binding");
        same(step.sessionBindingRef(), binding.digest(), "Step binding");
        same(source.releaseRef(), release.digest(), "prepared Release");
        same(step.releaseRef(), release.digest(), "Step Release");
        same(binding.releaseRef(), release.digest(), "Session Release");
        same(source.sourceVisibilityRevision(), step.sourceVisibilityRevision(), "Step visibility");
        if (!step.visibleToolBindingIds().contains(source.toolBindingId())) {
            throw invalid("Tool absent from exact Step");
        }
        if (!binding.modelBindings().containsKey(step.selectedModelBinding())
                || !release.modelBindings().containsKey(step.selectedModelBinding())) {
            throw invalid("Step model binding");
        }
    }

    /**
     * Links a historical AF to the original response and exact native adopted observation; no current write permission is implied.
     *
     * @param fact retained historical approval fact
     * @param call original frozen prepared operation selected by the approval
     * @param approver authentication facts of the original response actor
     * @param response original accepted RESPOND material
     * @param binding original Session CREATE binding
     * @param original original RESPOND intent, revision and decision
     * @param nativeEvidence original native adoption evidence supplied by its authoritative owner
     * @param selected exact approval binding selected by the Session authority
     * @throws IllegalArgumentException if the original identities, decision, revisions or adoption chronology differ
     */
    public static void approval(ApprovalFact fact, PreparedOperation call, CommandTrust approver, CommandMaterial response,
            SessionBinding binding, CommandIntentInput.Respond original, NativeAdoptionEvidence nativeEvidence,
            ApprovalBinding selected) {
        PreparedOperationSource source = call.source();
        command(response, approver, binding, original);
        same(source.sessionBindingRef(), binding.digest(), "approved Session binding");
        same(source.releaseRef(), binding.releaseRef(), "approved Session Release");
        same(fact.preparedCallRef(), call.digest(), "approved PreparedCall");
        same(fact.responseCommandRef(), response.commandRef(), "response command");
        same(fact.responseCommandMaterialRef(), response.digest(), "response material");
        same(fact.approverTrustRef(), approver.digest(), "approver trust");
        same(fact.interactionRef(), original.target(), "response Interaction");
        same(fact.interactionRevision(), original.request().expectedRevision(), "response revision");
        same(fact.interactionRef().turnRef(), source.turnRef(), "approval Turn");
        same(fact.decision(), decision(original.request().decision()), "selected decision");
        same(fact.approvalPolicyRef(), source.approvalPolicyRef(), "approval policy");
        same(fact.sourceVisibilityRevision(), source.sourceVisibilityRevision(), "approval visibility");
        if (fact.expiresAt().isAfter(source.expiresAt())) {
            throw invalid("approval extends PreparedCall expiry");
        }
        same(fact.adoptionEvidenceRef(), nativeEvidence.digest(), "native evidence digest");
        same(fact.waitObservedAt(), nativeEvidence.observedAt(), "application adoption time");
        if (fact.adoptedSessionRevision() < nativeEvidence.observedCut().revision()) {
            throw invalid("AF projection precedes native evidence cut");
        }
        same(nativeEvidence.commandRef(), response.commandRef(), "adopted command");
        same(nativeEvidence.interactionRef(), fact.interactionRef(), "adopted Interaction");
        same(nativeEvidence.runRef(), source.occurrenceRef().runRef(), "adopted Run");
        same(nativeEvidence.preparedCallRef(), call.digest(), "adopted PreparedCall");
        same(selected.interactionRef(), fact.interactionRef(), "selected Interaction");
        same(selected.requestRevision(), fact.interactionRevision(), "selected revision");
        same(selected.runRef(), nativeEvidence.runRef(), "selected Run");
        same(selected.sourceRef(), nativeEvidence.sourceRef(), "original Wait source");
        same(selected.requestRef(), nativeEvidence.requestRef(), "original request");
        same(selected.preparedCallRef(), call.digest(), "selected PreparedCall");
        same(selected.responseCommandRef(), nativeEvidence.commandRef(), "selected command");
        same(selected.decisionRef(), nativeEvidence.decisionRef(), "selected decision bytes");
        same(selected.waitId(), nativeEvidence.waitId(), "original Wait");
        same(selected.waitOccurrenceSequence(), nativeEvidence.waitOccurrenceSequence(),
                "original Wait occurrence");
        same(selected.nativeResultDigest(), nativeEvidence.observedResultDigest(), "original native result");
        // A late native APPROVE is still a historical fact. Target time/grants must independently reject new expired writes.
    }

    /**
     * Checks captured real Tool dispatch against the frozen preparation and actual CF invocation evidence.
     *
     * @param dispatch retained dispatch evidence, including captured authorization, credential and budget facts
     * @param call original frozen PreparedCall
     * @param approval original adopted approving decision for that exact call
     * @param initiator original initiating command's authentication facts
     * @param approver original approver's authentication facts
     * @param binding original Session binding containing the resolved target and credential identity
     * @param invocation actual invocation evidence supplied by the execution authority
     * @param runtime original runtime attestation used for dispatch
     * @param actualTool actual captured Tool occurrence and source-call binding
     * @throws IllegalArgumentException if associations differ or captured authorization misses a frozen expiry
     */
    public static void dispatch(DispatchEvidence dispatch, PreparedCall call, ApprovalFact approval,
            CommandTrust initiator, CommandTrust approver, SessionBinding binding, InvocationAuthority invocation,
            RuntimeAttestation runtime, ToolDispatchBinding actualTool) {
        if (!(approval.decision() instanceof ApprovalDecision.Approve)) {
            throw invalid("rejected approval cannot dispatch");
        }
        same(dispatch.preparedCallRef(), call.digest(), "dispatch PreparedCall");
        same(dispatch.approvalFactRef(), approval.digest(), "dispatch AF");
        same(approval.preparedCallRef(), call.digest(), "AF PreparedCall");
        same(dispatch.commandTrustRef(), initiator.digest(), "dispatch initiator trust");
        same(dispatch.commandTrustRef(), call.source().commandTrustRef(), "prepared initiator trust");
        same(approval.approverTrustRef(), approver.digest(), "dispatch approver trust");
        same(dispatch.sessionBindingRef(), binding.digest(), "dispatch binding");
        same(dispatch.sessionBindingRef(), call.source().sessionBindingRef(), "prepared binding");
        same(dispatch.releaseRef(), call.source().releaseRef(), "dispatch Release");
        same(dispatch.operation(), call.operation(), "dispatch original operation");
        same(dispatch.sourceVisibilityRevision(), call.source().sourceVisibilityRevision(), "dispatch source visibility");
        same(dispatch.occurrenceRef(), invocation.occurrenceRef(), "real dispatch occurrence");
        same(dispatch.occurrenceRef().runRef(), call.source().occurrenceRef().runRef(), "preparation/dispatch Run");
        // Different preparation and dispatch Effect IDs are intentional. They are never interchanged.
        same(dispatch.executionAuthority().invocationAuthorityRef(), invocation.digest(), "invocation evidence digest");
        same(actualTool.occurrenceRef(), dispatch.occurrenceRef(), "captured Tool occurrence");
        same(actualTool.preparedCallRef(), call.digest(), "captured PreparedCall");
        same(actualTool.stepMaterialRef(), call.source().stepMaterialRef(), "captured Step");
        same(actualTool.turnRef(), call.source().turnRef(), "captured Turn");
        same(actualTool.toolBindingId(), call.source().toolBindingId(), "captured Tool binding");
        same(actualTool.sourceToolCallId(), call.source().sourceToolCallId(), "captured source Tool call");
        same(dispatch.runtimeAttestationRef(), runtime.digest(), "dispatch runtime attestation");
        same(runtime.releaseRef(), call.source().releaseRef(), "runtime Release");
        TargetAuthEvidence auth = dispatch.authorization();
        same(auth.initiator(), initiator.actor(), "current initiator");
        same(auth.approver(), approver.actor(), "current approver");
        if (auth.executor().kind() != ActorRef.Kind.SERVICE) {
            throw invalid("executor service subject");
        }
        ResourceBinding target =
                Objects.requireNonNull(binding.resourceBindings().get(call.source().resourceBindingId()), "resource binding");
        resource(call.resource(), target);
        CredentialResolutionEvidence credential = dispatch.credentialResolution();
        same(credential.credentialSlot(), target.credentialSlot(), "resolved credential slot");
        same(credential.credentialAuthorityId(), target.credentialRef().authorityId(), "credential authority");
        same(credential.logicalCredentialId(), target.credentialRef().logicalId(), "logical credential");
        same(credential.resolvedAccountId(), target.accountId(), "credential account");
        same(credential.targetAuthorityId(), target.targetAuthorityId(), "credential target");
        same(credential.audience(), target.audience(), "credential audience");
        if (!auth.checkedAt().isBefore(call.source().expiresAt()) || !auth.checkedAt().isBefore(approval.expiresAt())
                || !auth.checkedAt().isBefore(dispatch.budget().deadlineAt())) {
            throw invalid("target authorization deadline");
        }
    }

    /**
     * Verifies original target receipt bytes and original provenance, without rebinding it to a later P/Release.
     *
     * @param receipt original retained target receipt supplied by the target authority
     * @param result original refund result identified by that receipt
     * @param dispatch original dispatch evidence identified by that receipt
     * @param original original PreparedCall whose amount and expected order version governed the operation
     * @param approval original approval fact identified by the receipt and dispatch
     * @throws IllegalArgumentException if provenance, operation, resource, amount or order-version transition differs
     */
    public static void receipt(TargetReceipt receipt, RefundResult result, DispatchEvidence dispatch,
            PreparedCall original, ApprovalFact approval) {
        same(receipt.preparedCallRef(), original.digest(), "receipt original PreparedCall");
        same(receipt.approvalFactRef(), approval.digest(), "receipt original AF");
        same(receipt.dispatchEvidenceRef(), dispatch.digest(), "receipt dispatch");
        same(receipt.resultRef(), result.digest(), "receipt result");
        same(receipt.operation(), original.operation(), "receipt operation");
        same(receipt.operation(), dispatch.operation(), "dispatch operation");
        same(receipt.operation(), result.operation(), "result operation");
        same(receipt.resource(), original.resource(), "receipt resource");
        same(receipt.resource(), result.resource(), "result resource");
        same(dispatch.preparedCallRef(), original.digest(), "dispatch original PreparedCall");
        same(dispatch.approvalFactRef(), approval.digest(), "dispatch original AF");
        same(approval.preparedCallRef(), original.digest(), "approval original PreparedCall");
        same(result.amountMinor(), original.finalParameters().amountMinor(), "refunded amount");
        if (original.finalParameters().expectedOrderVersion() == Long.MAX_VALUE) {
            throw invalid("order version overflow");
        }
        same(result.orderVersionAfter(), original.finalParameters().expectedOrderVersion() + 1,
                "order version transition");
    }

    /**
     * Same identity/intent/resource may legitimately resolve to a receipt from an older P or Release.
     *
     * @param requested exact operation identity and intent being resolved
     * @param resource original requested target resource
     * @param original retained target receipt found for that operation
     * @throws IllegalArgumentException if the receipt names a different operation or resource
     */
    public static void originalReceipt(BusinessOperationIdentity requested, TargetResource resource, TargetReceipt original) {
        same(requested, original.operation(), "original business operation");
        same(resource, original.resource(), "original business resource");
    }

    /**
     * Verifies raw Blob bytes without parsing, normalizing or rewriting their content.
     *
     * @param blob original declaration of exact byte length and content digest
     * @param bytes original bytes to compare against that declaration
     * @throws IllegalArgumentException if the byte length or exact digest differs
     */
    public static void verifyBlob(Blob blob, byte[] bytes) {
        Objects.requireNonNull(blob);
        Objects.requireNonNull(bytes);
        same(blob.byteLength(), (long) bytes.length, "Blob length");
        same(blob.digest(), MaterialValues.sha(bytes), "Blob digest");
    }

    /**
     * Projects the original actor fields without authenticating the subject or resolving current grants.
     *
     * @param actor original intent actor with issuer, subject and closed kind
     * @return material actor with those same identity fields
     */
    public static ActorRef actor(CommandIntentInput.IntentActor actor) {
        return new ActorRef(actor.issuerId(), actor.subjectId(), ActorRef.Kind.valueOf(actor.kind().name()));
    }

    /**
     * Projects only an approval or rejection decision, preserving its exact target or reason.
     *
     * @param decision original response decision
     * @return corresponding closed approval decision with no adoption or current-authorization claim
     * @throws IllegalArgumentException if the decision is outside the approval branches
     */
    public static ApprovalDecision decision(CommandIntentInput.Decision decision) {
        if (decision instanceof CommandIntentInput.Approve approve) {
            return new ApprovalDecision.Approve(approve.preparedCallRef());
        }
        if (decision instanceof CommandIntentInput.Reject reject) {
            return new ApprovalDecision.Reject(reject.reasonCode());
        }
        throw invalid("approval decision");
    }

    private static void resource(TargetResource resource, ResourceBinding binding) {
        same(resource.targetAuthorityId(), binding.targetAuthorityId(), "resource target");
        same(resource.tenantId(), binding.tenantId(), "resource tenant");
        same(resource.applicationId(), binding.applicationId(), "resource application");
        same(resource.accountId(), binding.accountId(), "resource account");
        same(resource.namespace(), binding.namespace(), "resource namespace");
    }
}
