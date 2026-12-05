package io.github.ohyusu.longo.durable.material;

import java.util.*;

/**
 * Explicit typed dependency inventory. It performs no I/O and does not claim that external artifact pins or authority evidence exist.
 * @hidden
 */
public final class MaterialClosure {
    private MaterialClosure() {
    }

    /**
     * Enumerates Blob declarations embedded in the closed material graph without loading their contents.
     *
     * @param material original typed material whose embedded values are traversed
     * @return immutable list of encountered Blob declarations, preserving repeated occurrences
     * @throws IllegalArgumentException if the graph contains an unsupported value branch
     */
    public static List<Blob> blobs(Material material) {
        Collector c = new Collector();
        walk(Objects.requireNonNull(material), c);
        return List.copyOf(c.blobs);
    }

    /**
     * Enumerates schema-bearing content declarations embedded in one publication.
     *
     * @param material exact publication whose nested content and codec associations are inspected
     * @return immutable list of declared content occurrences; referenced bytes are not fetched or verified
     */
    public static List<SchemaContent> contents(ReleaseManifest material) {
        Collector c = new Collector();
        walk(material, c);
        return List.copyOf(c.contents);
    }

    static List<ImplementationDescriptor> implementations(ReleaseManifest material) {
        Collector c = new Collector();
        walk(material, c);
        return List.copyOf(c.implementations);
    }

    /**
     * Classifies references using the already verified enclosing Release, including embedded Blob declarations.
     * The inventory does not recursively load referenced material or establish that external evidence exists.
     *
     * @param material original typed material whose outgoing references are inspected
     * @param exactRelease verified enclosing Release whose identity and schema must match
     * @return immutable list with duplicate full reference values removed, retaining distinct roles and kinds
     */
    public static List<MaterialReference> directReferences(Material material, ReleaseManifest exactRelease) {
        return directReferences(material, Objects.requireNonNull(exactRelease), Optional.empty());
    }

    /** Resolves an approval's prepared schema from its verified original operation, never from the digest alone. */
    public static List<MaterialReference> directReferences(Material material, ReleaseManifest exactRelease,
            PreparedOperation exactPrepared) {
        Objects.requireNonNull(exactRelease);
        Objects.requireNonNull(exactPrepared);
        MaterialValues.same(exactRelease.digest(), exactPrepared.source().releaseRef(), "prepared Release");
        String preparedRef;
        if (material instanceof ApprovalFact fact) {
            preparedRef = fact.preparedCallRef();
        } else if (material instanceof NativeAdoptionEvidence evidence) {
            preparedRef = evidence.preparedCallRef();
        } else {
            throw MaterialValues.invalid("material does not carry a shared prepared-operation reference");
        }
        MaterialValues.same(preparedRef, exactPrepared.digest(), "original prepared operation");
        return directReferences(material, exactRelease, Optional.of(exactPrepared));
    }

    private static List<MaterialReference> directReferences(Material material, ReleaseManifest release,
            Optional<PreparedOperation> prepared) {
        LinkedHashSet<MaterialReference> refs = new LinkedHashSet<>();
        blobs(material)
            .forEach(b -> refs.add(
                    new MaterialReference(b.digest(), MaterialReference.Kind.EXACT_BLOB, "blob",
                            Optional.of("opaque-bytes/v1"))));
        if (material instanceof SessionBinding v) {
            release(refs, v.releaseRef(), release);
            source(refs, v.effectiveProfileDigest(), "effective-profile");
            v
                .resourceBindings()
                .values()
                .forEach(b -> raw(refs, b.resolverContractRef(), "resource-resolver-contract"));
            v
                .modelBindings()
                .values()
                .forEach(b -> raw(refs, b.resolverContractRef(), "model-resolver-contract"));
        } else if (material instanceof CommandMaterial v) {
            typed(refs, v.trustRef(), CommandTrust.SCHEMA, "trust");
            typed(refs, v.sessionBindingRef(), SessionBinding.SCHEMA, "binding");
            source(refs, v.requestIntentRef(), "command-intent");
        } else if (material instanceof StepMaterial v) {
            typed(refs, v.commandMaterialRef(), CommandMaterial.SCHEMA, "command");
            typed(refs, v.trustRef(), CommandTrust.SCHEMA, "trust");
            typed(refs, v.sessionBindingRef(), SessionBinding.SCHEMA, "binding");
            release(refs, v.releaseRef(), release);
            typed(refs, v.runtimeAttestationRef(), RuntimeAttestation.SCHEMA, "runtime");
        } else if (material instanceof PreparedOperation v) {
            PreparedOperationSource s = v.source();
            typed(refs, s.stepMaterialRef(), StepMaterial.SCHEMA, "step");
            typed(refs, s.commandTrustRef(), CommandTrust.SCHEMA, "trust");
            typed(refs, s.sessionBindingRef(), SessionBinding.SCHEMA, "binding");
            release(refs, s.releaseRef(), release);
            if (v instanceof PreparedCall refund) {
                typed(refs, refund.operation().intentRef(), RefundIntent.SCHEMA, "intent");
                typed(refs, s.approvalPolicyRef(), ApprovalPolicyMaterial.SCHEMA, "policy");
                raw(refs, refund.sqlTemplateRef(), "sql-template");
            } else if (v instanceof PreparedBusinessOperation) {
                typed(refs, s.approvalPolicyRef(), ApprovalPolicyMaterial.SCHEMA, "policy");
            } else {
                typed(refs, s.approvalPolicyRef(), ApprovalPolicyMaterial.SCHEMA, "policy");
                WorkspaceTarget target = v instanceof PreparedWorkspaceMutation mutation
                        ? mutation.target() : ((PreparedWorkspaceCommand) v).target();
                source(refs, target.planDigest(), "workspace-plan");
                source(refs, target.executionDomainRef(), "workspace-execution-domain");
            }
        } else if (material instanceof RefundIntent v) {
            raw(refs, v.businessSemanticsRef(), "business-semantics");
        } else if (material instanceof ApprovalFact v) {
            typed(refs, v.preparedCallRef(), prepared.map(PreparedOperation::schema).orElse(PreparedCall.SCHEMA), "prepared");
            typed(refs, v.responseCommandMaterialRef(), CommandMaterial.SCHEMA, "response");
            typed(refs, v.approverTrustRef(), CommandTrust.SCHEMA, "approver");
            typed(refs, v.approvalPolicyRef(), ApprovalPolicyMaterial.SCHEMA, "policy");
            typed(refs, v.adoptionEvidenceRef(), NativeAdoptionEvidence.SCHEMA, "native-adoption");
        } else if (material instanceof NativeAdoptionEvidence v) {
            typed(refs, v.preparedCallRef(), prepared.map(PreparedOperation::schema).orElse(PreparedCall.SCHEMA), "prepared");
            source(refs, v.sourceRef(), "native-source");
            source(refs, v.requestRef(), "frozen-request");
            source(refs, v.decisionRef(), "selected-decision");
            source(refs, v.originalObservationRef(), "native-observation");
        } else if (material instanceof DispatchEvidence v) {
            typed(refs, v.preparedCallRef(), PreparedCall.SCHEMA, "prepared");
            typed(refs, v.approvalFactRef(), ApprovalFact.SCHEMA, "approval");
            typed(refs, v.commandTrustRef(), CommandTrust.SCHEMA, "trust");
            typed(refs, v.sessionBindingRef(), SessionBinding.SCHEMA, "binding");
            release(refs, v.releaseRef(), release);
            typed(refs, v.operation().intentRef(), RefundIntent.SCHEMA, "intent");
            typed(refs, v.executionAuthority().invocationAuthorityRef(), InvocationAuthority.SCHEMA, "invocation");
            typed(refs, v.runtimeAttestationRef(), RuntimeAttestation.SCHEMA, "runtime");
        } else if (material instanceof TargetReceipt v) {
            typed(refs, v.preparedCallRef(), PreparedCall.SCHEMA, "prepared");
            typed(refs, v.approvalFactRef(), ApprovalFact.SCHEMA, "approval");
            typed(refs, v.dispatchEvidenceRef(), DispatchEvidence.SCHEMA, "dispatch");
            typed(refs, v.resultRef(), RefundResult.SCHEMA, "result");
            typed(refs, v.operation().intentRef(), RefundIntent.SCHEMA, "intent");
        } else if (material instanceof RefundResult v) {
            typed(refs, v.operation().intentRef(), RefundIntent.SCHEMA, "intent");
        } else if (material instanceof RuntimeAttestation v) {
            release(refs, v.releaseRef(), release);
            typed(refs, v.runtimeDescriptorRef(), RuntimeDescriptor.SCHEMA, "runtime-descriptor");
            typed(refs, v.compatibilityRef(), RuntimeCompatibility.SCHEMA, "compatibility");
        } else if (material instanceof RuntimeCompatibility v) {
            release(refs, v.releaseRef(), release);
            typed(refs, v.runtimeDescriptorRef(), RuntimeDescriptor.SCHEMA, "runtime-descriptor");
        } else if (material instanceof RuntimeDescriptor v) {
            refs.add(
                    new MaterialReference(v.distributionDigest(), MaterialReference.Kind.RUNTIME_DISTRIBUTION,
                            "runtime-distribution", Optional.empty()));
        }
        return List.copyOf(refs);
    }

    private static void release(Set<MaterialReference> refs, String digest, ReleaseManifest exact) {
        if (!exact.digest().equals(digest)) {
            throw MaterialValues.invalid("Original Release reference differs");
        }
        typed(refs, digest, exact.schema(), "release");
    }

    private static void typed(Set<MaterialReference> refs, String digest, String schema, String role) {
        refs.add(new MaterialReference(digest, MaterialReference.Kind.TYPED_MATERIAL, role, Optional.of(schema)));
    }

    private static void raw(Set<MaterialReference> refs, String digest, String role) {
        refs.add(new MaterialReference(digest, MaterialReference.Kind.EXACT_BLOB, role, Optional.of("opaque-bytes/v1")));
    }

    private static void source(Set<MaterialReference> refs, String digest, String role) {
        refs.add(new MaterialReference(digest, MaterialReference.Kind.SOURCE_EVIDENCE, role, Optional.empty()));
    }

    private static final class Collector {
        final List<Blob> blobs = new ArrayList<>();
        final List<SchemaContent> contents = new ArrayList<>();
        final List<ImplementationDescriptor> implementations = new ArrayList<>();
    }

    private static void walk(Object value, Collector c) {
        if (value instanceof ActorRef v) {
            return;
        }
        if (value instanceof ScopeContext v) {
            return;
        }
        if (value instanceof RunRef v) {
            return;
        }
        if (value instanceof OccurrenceRef v) {
            walk(v.runRef(), c);
            return;
        }
        if (value instanceof StepRef v) {
            walk(v.runRef(), c);
            return;
        }
        if (value instanceof Blob v) {
            c.blobs.add(v);
            return;
        }
        if (value instanceof SchemaContent v) {
            c.contents.add(v);
            walk(v.content(), c);
            return;
        }
        if (value instanceof ImplementationDescriptor v) {
            c.implementations.add(v);
            return;
        }
        if (value instanceof ArtifactReference v) {
            walk(v.content(), c);
            return;
        }
        if (value instanceof PlatformRequirements v) {
            v.nativeLibraries().forEach(x -> walk(x, c));
            walk(v.environmentContract(), c);
            return;
        }
        if (value instanceof ExecutionArtifacts v) {
            v.classpath().forEach(x -> walk(x, c));
            walk(v.entrypoint(), c);
            walk(v.platform(), c);
            return;
        }
        if (value instanceof ModelBinding v) {
            walk(v.implementation(), c);
            walk(v.capabilityContract(), c);
            walk(v.options(), c);
            walk(v.endpointContract(), c);
            walk(v.recoveryContract(), c);
            walk(v.costPolicy(), c);
            return;
        }
        if (value instanceof PgWriteToolBinding v) {
            walk(v.contract(), c);
            walk(v.implementation(), c);
            walk(v.inputSchema(), c);
            walk(v.outputSchema(), c);
            walk(v.prepareImplementation(), c);
            walk(v.queryImplementation(), c);
            walk(v.businessSemantics(), c);
            walk(v.sqlTemplate(), c);
            return;
        }
        if (value instanceof ReadToolBinding v) {
            walk(v.contract(), c);
            walk(v.implementation(), c);
            walk(v.prepareImplementation(), c);
            walk(v.inputSchema(), c);
            walk(v.outputSchema(), c);
            walk(v.readContract(), c);
            walk(v.recovery(), c);
            return;
        }
        if (value instanceof BusinessToolBinding v) {
            walk(v.contract(), c); walk(v.implementation(), c); walk(v.prepareImplementation(), c);
            walk(v.queryImplementation(), c); walk(v.inputSchema(), c); walk(v.outputSchema(), c);
            return;
        }
        if (value instanceof WorkspaceToolBinding v) {
            walk(v.contract(), c);
            walk(v.implementation(), c);
            walk(v.prepareImplementation(), c);
            walk(v.observeImplementation(), c);
            walk(v.inputSchema(), c);
            walk(v.outputSchema(), c);
            return;
        }
        if (value instanceof PolicyBinding v) {
            walk(v.implementation(), c);
            walk(v.configuration(), c);
            return;
        }
        if (value instanceof SkillMaterials v) {
            v.chunks().forEach(x -> walk(x, c));
            walk(v.reviewPolicy(), c);
            walk(v.review(), c);
            v.evidence().forEach(x -> walk(x, c));
            return;
        }
        if (value instanceof Policies v) {
            walk(v.step(), c);
            walk(v.context(), c);
            walk(v.approval(), c);
            walk(v.finalization(), c);
            v.skills().ifPresent(x -> walk(x, c));
            v.memoryLoader().ifPresent(x -> walk(x, c));
            v.skillMaterials().ifPresent(x -> walk(x, c));
            return;
        }
        if (value instanceof CodecDescriptor v) {
            walk(v.schemaContent(), c);
            walk(v.reader(), c);
            walk(v.writer(), c);
            return;
        }
        if (value instanceof RuntimeContract v) {
            walk(v.processDefinition(), c);
            walk(v.recoveryContract(), c);
            return;
        }
        if (value instanceof PgResourceContract v) {
            walk(v.resolver(), c);
            walk(v.contract(), c);
            return;
        }
        if (value instanceof ReadResourceContract v) {
            walk(v.resolver(), c);
            walk(v.contract(), c);
            return;
        }
        if (value instanceof BusinessResourceContract v) {
            walk(v.resolver(), c); walk(v.contract(), c); return;
        }
        if (value instanceof WorkspaceResourceContract v) {
            walk(v.resolver(), c);
            walk(v.contract(), c);
            return;
        }
        if (value instanceof CredentialSlot v) {
            walk(v.resolverContract(), c);
            return;
        }
        if (value instanceof ReleaseManifest v) {
            walk(v.definition(), c);
            walk(v.executionArtifacts(), c);
            v.modelBindings().values().forEach(x -> walk(x, c));
            v.toolBindings().values().forEach(x -> walk(x, c));
            walk(v.policies(), c);
            v.codecs().values().forEach(x -> walk(x, c));
            walk(v.runtimeContract(), c);
            v.resourceContracts().values().forEach(x -> walk(x, c));
            v.credentialSlots().values().forEach(x -> walk(x, c));
            return;
        }
        if (value instanceof SecurityAuthority v) {
            return;
        }
        if (value instanceof CommandTrust v) {
            walk(v.scopeContext(), c);
            walk(v.actor(), c);
            walk(v.executionSubject(), c);
            walk(v.securityAuthority(), c);
            return;
        }
        if (value instanceof TargetResource v) {
            return;
        }
        if (value instanceof BusinessKey v) {
            return;
        }
        if (value instanceof BusinessOperationIdentity v) {
            walk(v.identity(), c);
            return;
        }
        if (value instanceof RefundParameters v) {
            return;
        }
        if (value instanceof RefundIntent v) {
            walk(v.operation(), c);
            walk(v.resource(), c);
            walk(v.parameters(), c);
            return;
        }
        if (value instanceof ResourceBinding v) {
            walk(v.credentialRef(), c);
            return;
        }
        if (value instanceof ResolvedModelBinding v) {
            walk(v.credentialRef(), c);
            return;
        }
        if (value instanceof SessionBinding v) {
            v.resourceBindings().values().forEach(x -> walk(x, c));
            v.modelBindings().values().forEach(x -> walk(x, c));
            walk(v.resolvedDefaults(), c);
            return;
        }
        if (value instanceof CommandMaterial v) {
            walk(v.requestContent(), c);
            return;
        }
        if (value instanceof StepMaterial v) {
            walk(v.stepRef(), c);
            walk(v.contextManifest(), c);
            walk(v.effectiveConversation(), c);
            walk(v.providerOptions(), c);
            return;
        }
        if (value instanceof PreparedCall v) {
            walk(v.source().occurrenceRef(), c);
            walk(v.source().sourceInput(), c);
            walk(v.finalParameters(), c);
            walk(v.resource(), c);
            walk(v.operation(), c);
            return;
        }
        if (value instanceof PreparedBusinessOperation v) {
            walk(v.source().sourceInput(), c); walk(v.resource(), c); return;
        }
        if (value instanceof PreparedWorkspaceMutation v) {
            walk(v.source().sourceInput(), c);
            v.changes().forEach(change -> {
                change.before().content().ifPresent(content -> walk(content, c));
                change.after().content().ifPresent(content -> walk(content, c));
            });
            return;
        }
        if (value instanceof PreparedWorkspaceCommand v) {
            walk(v.source().sourceInput(), c);
            walk(v.command().stdin(), c);
            walk(v.command().environment(), c);
            walk(v.command().runner(), c);
            return;
        }
        if (value instanceof ApprovalFact v) {
            walk(v.decision(), c);
            return;
        }
        if (value instanceof TargetAuthEvidence v) {
            walk(v.initiator(), c);
            walk(v.approver(), c);
            walk(v.executor(), c);
            return;
        }
        if (value instanceof CredentialResolutionEvidence v) {
            return;
        }
        if (value instanceof BudgetEvidence v) {
            return;
        }
        if (value instanceof ExecutionAuthorityEvidence v) {
            walk(v.runRef(), c);
            return;
        }
        if (value instanceof InvocationAuthority v) {
            walk(v.occurrenceRef(), c);
            return;
        }
        if (value instanceof RuntimeDescriptor v) {
            v.nativeLibraries().forEach(x -> walk(x, c));
            walk(v.environment(), c);
            return;
        }
        if (value instanceof RuntimeCompatibility v) {
            walk(v.qualificationAuthority(), c);
            v.evidence().forEach(x -> walk(x, c));
            return;
        }
        if (value instanceof RuntimeAttestation v) {
            return;
        }
        if (value instanceof DispatchEvidence v) {
            walk(v.occurrenceRef(), c);
            walk(v.operation(), c);
            walk(v.authorization(), c);
            walk(v.credentialResolution(), c);
            walk(v.budget(), c);
            walk(v.executionAuthority(), c);
            return;
        }
        if (value instanceof RefundResult v) {
            walk(v.operation(), c);
            walk(v.resource(), c);
            return;
        }
        if (value instanceof BusinessReceipt v) {
            // Original result descriptors are inline values, not grants to fetch external content.
            walk(v.resource(), c);
            return;
        }
        if (value instanceof TargetReceipt v) {
            walk(v.operation(), c);
            walk(v.resource(), c);
            return;
        }
        if (value instanceof StorageHeader v) {
            walk(v.scopeContext(), c);
            return;
        }
        if (value instanceof CredentialRef v) {
            return;
        }
        if (value instanceof ReadRecovery v) {
            return;
        }
        if (value instanceof ApprovalDecision.Approve v) {
            return;
        }
        if (value instanceof ApprovalDecision.Reject v) {
            return;
        }
        if (value instanceof ApprovalPolicyMaterial v) {
            walk(v.binding(), c);
            return;
        }
        if (value instanceof NativeAdoptionEvidence
                || value instanceof AuthorityCut) {
            return;
        }
        throw MaterialValues.invalid("unsupported closure value");
    }
}
