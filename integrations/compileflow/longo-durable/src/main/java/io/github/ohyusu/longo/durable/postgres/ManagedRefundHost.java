package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.ReadDisclosureSource;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.io.InputStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Trusted composition inputs which cannot be inferred from a ToolCall or fabricated by the runtime.
 * Implementations retain their real binding, publication and qualification records across restart.
 * There is intentionally no permissive/default implementation. This is not a public extension SPI.
 * @hidden
 */
public interface ManagedRefundHost extends ManagedExecutionHost, ManagedMaterialHost {
    /**
     * Returns the exact source execution scope retained by the host.
     * @return the original source scope
     */
    ScopeContext sourceScope();

    /**
     * Returns the authority identity used by the trusted deployment.
     * @return the retained security-authority material
     */
    SecurityAuthority securityAuthority();

    /**
     * Returns the deployment's execution actor.
     * @return the trusted executor identity
     */
    ActorRef executor();

    /**
     * Resolves exact visible-tool mappings for an original publication.
     * @param releaseRef digest of the publication whose mappings are requested
     * @return tool/provider mappings with write targets only where the publication declares them
     */
    List<ToolLink> tools(String releaseRef);

    /**
     * Resolves exact model mappings for an original publication.
     * @param releaseRef digest of the publication whose mappings are requested
     * @return model/provider mappings retained for that publication
     */
    List<ModelLink> models(String releaseRef);

    /**
     * Current deployment qualification for a new admission policy, never a historical lookup.
     * @hidden
     */
    default void requireCurrentPublication(String releaseRef) {
        throw new IllegalStateException("Current publication qualification is unavailable");
    }

    /**
     * Observes this worker's already qualified runtime during a real first native materialization.
     * Must verify the exact Release, actual Harness generation, native invocation and current qualification.
     * Never associates a current runtime with a historical receipt supplied by a caller.
     *
     * @param release original publication selected for this materialization
     * @param actualStep committed step evidence from the actual Harness generation
     * @param actual native invocation performing the first materialization
     * @return the runtime attestation, compatibility proof, and measured descriptor
     */
    RuntimeEvidence materializationRuntime(ReleaseManifest release, DurableStepEvidence actualStep,
            EffectInvocation actual);

    /**
     * Resolves the published read selector over the verified original call. Empty rejects disclosure
     * for an unsupported/invalid selector without changing its original execution result. Account,
     * tenant and namespace must come from the already frozen resource, never call input or output.
     * Missing or inconsistent historical identity is an integrity failure, not a selector miss.
     *
     * @param source verified original read occurrence and its retained invocation identity
     * @param frozenResource resource binding retained for that original occurrence
     * @return the matching disclosure target, or empty when its selector is unsupported or invalid
     */
    default Optional<TargetResource> readTarget(ReadDisclosureSource source, ResourceBinding frozenResource) {
        return Optional.empty();
    }

    /**
     * Actual current credential resolution and qualified runtime; does not allocate or invent a business budget.
     *
     * @param original exact prepared call whose original execution identity is being used
     * @param actual native invocation currently attempting dispatch
     * @return current credential resolution and the actual qualified runtime evidence
     */
    DispatchInputs dispatch(PreparedCall original, EffectInvocation actual);

    /**
     * Current dispatch inputs tied to an original call and an actual invocation.
     * @param credential evidence of current credential resolution for the original call
     * @param attestation attestation of the actual dispatch runtime
     * @param compatibility qualification of that runtime for the original publication
     * @param descriptor measured identity of the actual runtime
     */
    record DispatchInputs(CredentialResolutionEvidence credential, RuntimeAttestation attestation,
            RuntimeCompatibility compatibility, RuntimeDescriptor descriptor) {
        /**
         * Requires every credential and runtime evidence component.
         * @param credential evidence of current credential resolution for the original call
         * @param attestation attestation of the actual dispatch runtime
         * @param compatibility qualification of that runtime for the original publication
         * @param descriptor measured identity of the actual runtime
         */
        public DispatchInputs {
            Objects.requireNonNull(credential);
            Objects.requireNonNull(attestation);
            Objects.requireNonNull(compatibility);
            Objects.requireNonNull(descriptor);
        }
    }

    /**
     * Exact private/public dependency bytes, loaded before entering the Session transaction.
     *
     * @param digest content digest of the required original material
     * @param expectedSchema schema that the resolved content must satisfy
     * @return the verified original bytes
     */
    byte[] content(String digest, String expectedSchema);

    /**
     * Opens and verifies the exact immutable artifact/distribution from its trusted source.
     *
     * @param digest content digest of the original artifact
     * @return the artifact stream, which the caller closes after consuming it
     */
    InputStream openArtifact(String digest);

    /**
     * Pins the verified immutable artifact for this original Turn. Must finish before local roots commit;
     * a failed local transaction may leave an extra pin, but must never leave a dangling reference.
     *
     * @param digest digest of the already verified artifact
     * @param verifiedLength exact byte length established while verifying the artifact
     * @param owner original Turn whose retained roots require the artifact
     */
    void retainArtifact(String digest, long verifiedLength, TurnRef owner);

    /**
     * All visible tools have an exact mapping; only refund writes carry a business target.
     *
     * @param toolName exact tool name visible to the agent
     * @param provider identity of the provider contribution that supplies the tool
     * @param runtimeImplementationDigest digest of the actual tool implementation binding
     * @param releaseToolBindingId tool-binding key in the original publication
     * @param refundTarget original business target for a refund write, or empty for a read tool
     */
    record ToolLink(String toolName, ContributionIdentity provider, String runtimeImplementationDigest,
            String releaseToolBindingId, Optional<RefundTarget> refundTarget) {
        /**
         * Exact read mapping, without an invented write resource or operation namespace.
         *
         * @param toolName exact tool name visible to the agent
         * @param provider identity of the provider contribution that supplies the tool
         * @param runtimeImplementationDigest digest of the actual tool implementation binding
         * @param releaseToolBindingId tool-binding key in the original publication
         */
        public ToolLink(String toolName, ContributionIdentity provider, String runtimeImplementationDigest,
                String releaseToolBindingId) {
            this(toolName, provider, runtimeImplementationDigest, releaseToolBindingId, Optional.empty());
        }

        /**
         * Exact refund mapping carrying its actual write target.
         *
         * @param toolName exact tool name visible to the agent
         * @param provider identity of the provider contribution that supplies the tool
         * @param runtimeImplementationDigest digest of the actual tool implementation binding
         * @param releaseToolBindingId tool-binding key in the original publication
         * @param resourceBindingId frozen resource-binding key for the business target
         * @param operationNamespace business-operation namespace owned by that target
         */
        public ToolLink(String toolName, ContributionIdentity provider, String runtimeImplementationDigest,
                String releaseToolBindingId, String resourceBindingId, String operationNamespace) {
            this(toolName, provider, runtimeImplementationDigest, releaseToolBindingId,
                    Optional.of(new RefundTarget(resourceBindingId, operationNamespace)));
        }

        /**
         * Validates the exact provider, implementation, and publication binding identities.
         * @param toolName exact tool name visible to the agent
         * @param provider identity of the provider contribution that supplies the tool
         * @param runtimeImplementationDigest digest of the actual tool implementation binding
         * @param releaseToolBindingId tool-binding key in the original publication
         * @param refundTarget original business target for a refund write, or empty for a read tool
         */
        public ToolLink {
            toolName = WireScalars.unicode(toolName, "toolName", 256);
            Objects.requireNonNull(provider);
            runtimeImplementationDigest = DurableBindingIdentities.requireDigest(runtimeImplementationDigest,
                    "runtimeImplementationDigest");
            releaseToolBindingId = WireScalars.opaqueRef(releaseToolBindingId, "releaseToolBindingId");
            Objects.requireNonNull(refundTarget, "refundTarget");
        }
    }

    /**
     * The original write resource and business-operation namespace.
     * @param resourceBindingId frozen resource-binding key selecting the business target
     * @param operationNamespace target-owned namespace of business operations
     */
    record RefundTarget(String resourceBindingId, String operationNamespace) {
        /**
         * Validates both opaque target identities.
         * @param resourceBindingId frozen resource-binding key selecting the business target
         * @param operationNamespace target-owned namespace of business operations
         */
        public RefundTarget {
            resourceBindingId = WireScalars.opaqueRef(resourceBindingId, "resourceBindingId");
            operationNamespace = WireScalars.opaqueRef(operationNamespace, "operationNamespace");
        }
    }

    /**
     * Mapping from an actual model contribution to its original published binding.
     * @param provider identity of the contribution that supplies the model
     * @param modelId exact provider model selector
     * @param runtimeImplementationDigest digest of the actual model implementation binding
     * @param releaseModelBindingId model-binding key in the original publication
     */
    record ModelLink(ContributionIdentity provider, String modelId, String runtimeImplementationDigest,
            String releaseModelBindingId) {
        /**
         * Validates the exact model, provider, and implementation identities.
         * @param provider identity of the contribution that supplies the model
         * @param modelId exact provider model selector
         * @param runtimeImplementationDigest digest of the actual model implementation binding
         * @param releaseModelBindingId model-binding key in the original publication
         */
        public ModelLink {
            Objects.requireNonNull(provider);
            modelId = WireScalars.unicode(modelId, "modelId", 256);
            runtimeImplementationDigest = DurableBindingIdentities.requireDigest(runtimeImplementationDigest,
                    "runtimeImplementationDigest");
            releaseModelBindingId = WireScalars.opaqueRef(releaseModelBindingId, "releaseModelBindingId");
        }
    }
}
