package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.io.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

/**
 * Independent retained bytes are generated without production readers/writers; joins use a complete finite fixture.
 */
class MaterialContractTest {
    @TestFactory
    Stream<DynamicTest> exactCorpus() throws Exception {
        var cases = JsonMapper.builder().build().readTree(bytes("cases"));
        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            var item = cases.get(i);
            String id = item.get("id").asString(), file = item.get("file").asString(), schema =
                    item.get("schema").asString(), digest = item.get("digest").asString();
            boolean accept = item.get("accept").booleanValue();
            tests.add(DynamicTest.dynamicTest(id, () -> {
                byte[] source = resource(file);
                if (accept) {
                    Material actual = read(schema, source, digest);
                    assertThat(actual.bytes()).containsExactly(source);
                    assertThat(actual.digest()).isEqualTo(digest);
                } else {
                    assertThatThrownBy(() -> read(schema, source, digest)).isInstanceOf(IllegalArgumentException.class);
                }
            }));
        }
        return tests.stream();
    }

    @Test
    void missingBusinessKeyIsDistinctFromMismatchedRequestEvidence() throws Exception {
        var f = new Fixture();
        var old = f.submit;
        var descriptor = old.requestContent();
        for (var metadata : List.of(Optional.<Map<String, String>>empty(), Optional.of(Map.of("other", "value")),
                Optional.of(Map.of("refundRequestId", "not/opaque")))) {
            var original = new CommandIntentInput.Submit(f.binding.sessionRef(), f.originalSubmit().actor(),
                    new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(
                            List.of(MessageContent.text("Refund O17")), metadata),
                            Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
            var body = CommandIntentCodec.encodeRequest(original);
            var request = new SchemaContent(descriptor.schemaId(), descriptor.schemaRevision(), descriptor.codecId(),
                    new Blob(body.digest(), body.bytes().length, descriptor.content().mediaType()));
            var command = new CommandMaterial(old.commandRef(), old.kind(), CommandIntentCodec.encode(original).digest(),
                    old.trustRef(), old.sessionBindingRef(), request, old.acceptedAt(), old.sourceVisibilityRevision());
            assertThat(MaterialJoins.findRefundRequestId(command, original)).isEmpty();
            assertThatThrownBy(() -> MaterialJoins.findRefundRequestId(old, original))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void readSlotMustDeclareResourceAccessEvenWhenItsIdentityAndAudienceMatch() throws Exception {
        var release = new Fixture().release;
        var template = (PgWriteToolBinding) release.toolBindings().values().iterator().next();
        var original = (PgResourceContract) release.resourceContracts().get(template.resourceSlot());
        var reader = new ReadToolBinding(template.contract(), template.implementation(),
                template.prepareImplementation(), template.inputSchema(), template.outputSchema(),
                template.resourceSlot(), template.credentialSlot(), original.contract(), new ReadRecovery(1));
        var resource = new ReadResourceContract(original.resolver(), original.contract(), template.credentialSlot());
        var slot = release.credentialSlots().get(template.credentialSlot());
        for (var action : List.of(CredentialSlot.RequiredActions.READ_RESOURCE,
                CredentialSlot.RequiredActions.MODEL_INFER)) {
            var credentials = new LinkedHashMap<>(release.credentialSlots());
            credentials.put(template.credentialSlot(), new CredentialSlot(slot.resolverContract(), slot.audience(), List.of(action)));
            var read = new ReleaseManifest(release.definition(), release.executionArtifacts(), release.modelBindings(),
                    Map.of("reader", reader), release.policies(), release.codecs(), release.runtimeContract(),
                    Map.of(template.resourceSlot(), resource), credentials);
            if (action == CredentialSlot.RequiredActions.READ_RESOURCE) MaterialJoins.release(read);
            else assertThatThrownBy(() -> MaterialJoins.release(read)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void modelSlotMustDeclareInference() throws Exception {
        String source = new String(bytes("release"), StandardCharsets.UTF_8);
        MaterialJoins.release(ReleaseManifest.read(bytes("release")));
        byte[] wrong = source.replace("MODEL_INFER", "READ_RESOURCE").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> MaterialJoins.release(ReleaseManifest.read(wrong)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void completeRefundChainKeepsDistinctRealPreparationAndDispatchOccurrences() throws Exception {
        Fixture f = new Fixture();
        assertThat(f.profile.value().id()).isEqualTo("pg-trusted-write");
        assertThat(f.profile.value().capabilities()).isEmpty();
        assertThat(f.profile.value().formats().materialReaders()).hasSize(34).contains(ApprovalPolicyMaterial.SCHEMA);
        f.prepared();
        f.approved();
        f.dispatched();
        MaterialJoins.receipt(f.receipt, f.result, f.dispatch, f.prepared, f.approval);
        MaterialJoins.runtime(f.runtime, f.compatibility, f.descriptor, f.release);
        assertThat(f.prepared.source().occurrenceRef().effectId()).isNotEqualTo(f.dispatch.occurrenceRef().effectId());
        assertThat(f.prepared.source().occurrenceRef().runRef()).isEqualTo(f.dispatch.occurrenceRef().runRef());
        assertThat(MaterialJoins.refundRequestId(f.submit, f.originalSubmit())).isEqualTo("refund79");
    }

    @Test
    void sessionUpdatesKeepTheCompleteStrongPreparationChain() throws Exception {
        Fixture f = new Fixture();
        EffectiveProfile profile = EffectiveProfile.withSessionUpdates(f.profile, 4);
        var oldBinding = f.binding;
        var binding = new SessionBinding(oldBinding.sessionRef(), oldBinding.releaseRef(), oldBinding.resourceBindings(),
                oldBinding.modelBindings(), profile.digest(), oldBinding.resolvedDefaults(), oldBinding.boundAt());
        var oldCommand = f.submit;
        var command = new CommandMaterial(oldCommand.commandRef(), oldCommand.kind(), oldCommand.requestIntentRef(),
                oldCommand.trustRef(), binding.digest(), oldCommand.requestContent(), oldCommand.acceptedAt(),
                oldCommand.sourceVisibilityRevision());
        var oldStep = f.step;
        var step = new StepMaterial(oldStep.stepRef(), oldStep.turnRef(), oldStep.submitCommandRef(), command.digest(),
                oldStep.trustRef(), binding.digest(), oldStep.releaseRef(), oldStep.committedHistoryHead(),
                oldStep.contextManifest(), oldStep.effectiveConversation(), oldStep.selectedModelBinding(),
                oldStep.visibleToolBindingIds(), oldStep.providerOptions(), oldStep.runtimeAttestationRef(),
                oldStep.sourceVisibilityRevision());
        var oldCall = f.prepared;
        var s = oldCall.source();
        var source = new PreparedOperationSource(s.turnRef(), s.submitCommandRef(), s.occurrenceRef(), step.digest(),
                s.commandTrustRef(), binding.digest(), s.releaseRef(), s.sourceToolCallId(), s.toolBindingId(),
                s.sourceInput(), s.resourceBindingId(), s.approvalPolicyRef(), s.preparedAt(), s.expiresAt(),
                s.sourceVisibilityRevision());
        var call = new PreparedCall(source, oldCall.finalParameters(), oldCall.resource(), oldCall.operation(),
                oldCall.sqlTemplateRef());
        MaterialJoins.prepared(call, step, command, f.trustA, binding, f.release, f.intent, f.originalSubmit(), profile,
                f.policy);
        assertThatThrownBy(() -> MaterialJoins.prepared(call, step, command, f.trustA, f.binding, f.release, f.intent,
                f.originalSubmit(), profile, f.policy)).isInstanceOf(IllegalArgumentException.class);
        var readOnly = EffectiveProfile.withSessionUpdates(ProfileReaderV1.readEffective(bytes("readonly-profile"),
                1048576), 4);
        assertThatThrownBy(() -> MaterialJoins.prepared(call, step, command, f.trustA, binding, f.release, f.intent,
                f.originalSubmit(), readOnly, f.policy)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("strong refund profile");
    }

    @Test
    void pauseControlsRetainCompletePreparationApprovalDispatchReceiptJoins() throws Exception {
        Fixture f = new Fixture();
        var profile = EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(f.profile, 3), 4);
        Map<String,String> replacements = new LinkedHashMap<>();
        replacements.put(f.profile.digest(), profile.digest());
        var binding = SessionBinding.read(rebase(f.binding, replacements)); replacements.put(f.binding.digest(),binding.digest());
        var command = CommandMaterial.read(rebase(f.submit,replacements)); replacements.put(f.submit.digest(),command.digest());
        var step = StepMaterial.read(rebase(f.step,replacements)); replacements.put(f.step.digest(),step.digest());
        var prepared = PreparedCall.read(rebase(f.prepared,replacements)); replacements.put(f.prepared.digest(),prepared.digest());
        MaterialJoins.prepared(prepared,step,command,f.trustA,binding,f.release,f.intent,f.originalSubmit(),profile,f.policy);
        var responseIntent = new CommandIntentInput.Respond(f.approval.interactionRef(), f.originalResponse().actor(),
            new CommandIntentInput.RespondRequest(4,new CommandIntentInput.Approve(prepared.digest())),Optional.empty());
        var request = CommandIntentCodec.encodeRequest(responseIntent);
        replacements.put(f.response.requestIntentRef(),CommandIntentCodec.encode(responseIntent).digest());
        replacements.put(f.response.requestContent().content().digest(),request.digest());
        assertThat(request.bytes().length).isEqualTo(f.response.requestContent().content().byteLength());
        var response = CommandMaterial.read(rebase(f.response,replacements));replacements.put(f.response.digest(),response.digest());
        var nativeEvidence = NativeAdoptionEvidence.read(rebase(f.nativeEvidence,replacements));replacements.put(f.nativeEvidence.digest(),nativeEvidence.digest());
        var approval = ApprovalFact.read(rebase(f.approval,replacements));replacements.put(f.approval.digest(),approval.digest());
        var selection = new ApprovalBinding(nativeEvidence.interactionRef(),4,nativeEvidence.runRef(),nativeEvidence.sourceRef(),
            nativeEvidence.requestRef(),prepared.digest(),nativeEvidence.commandRef(),nativeEvidence.decisionRef(),nativeEvidence.waitId(),
            nativeEvidence.waitOccurrenceSequence(),nativeEvidence.observedResultDigest());
        MaterialJoins.approval(approval,prepared,f.trustB,response,binding,responseIntent,nativeEvidence,selection);
        var dispatch = DispatchEvidence.read(rebase(f.dispatch,replacements));replacements.put(f.dispatch.digest(),dispatch.digest());
        var tool = new ToolDispatchBinding(dispatch.occurrenceRef(),prepared.digest(),step.digest(),prepared.source().turnRef(),prepared.source().toolBindingId(),prepared.source().sourceToolCallId());
        MaterialJoins.dispatch(dispatch,prepared,approval,f.trustA,f.trustB,binding,f.invocation,f.runtime,tool);
        var receipt = TargetReceipt.read(rebase(f.receipt,replacements));
        MaterialJoins.receipt(receipt,f.result,dispatch,prepared,approval);
        MaterialJoins.runtime(f.runtime,f.compatibility,f.descriptor,f.release);
        assertThat(profile.value().formats().materialReaders()).contains("cfa.turn-pause-application/1");
        assertThatThrownBy(()->MaterialJoins.prepared(prepared,step,command,f.trustA,f.binding,f.release,f.intent,f.originalSubmit(),profile,f.policy))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->MaterialJoins.approval(f.approval,prepared,f.trustB,response,binding,responseIntent,nativeEvidence,selection))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->MaterialJoins.dispatch(dispatch,prepared,approval,f.trustA,f.trustB,f.binding,f.invocation,f.runtime,tool))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->MaterialJoins.receipt(f.receipt,f.result,dispatch,prepared,approval)).isInstanceOf(IllegalArgumentException.class);
        var readOnly = EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(ProfileReaderV1.readEffective(bytes("readonly-profile"),1048576),3),4);
        assertThatThrownBy(()->MaterialJoins.prepared(prepared,step,command,f.trustA,binding,f.release,f.intent,f.originalSubmit(),readOnly,f.policy))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("strong refund profile");
    }
    @TestFactory
    Stream<DynamicTest> trustedWriteCapabilitiesKeepTheOriginalPreparationAuthority() {
        return Stream.of("memory", "child", "fork", "memory-child-fork")
                .map(capability -> DynamicTest.dynamicTest(capability, () -> {
                    Fixture f = new Fixture();
                    EffectiveProfile profile = switch (capability) {
                        case "memory" -> EffectiveProfile.withManagedMemory(f.profile);
                        case "child" -> EffectiveProfile.withManagedChildSessions(
                                EffectiveProfile.withTurnPublication(EffectiveProfile.withTurnPauseControls(
                                        EffectiveProfile.withSessionUpdates(f.profile, 2), 2)), 2, 2);
                        case "fork" -> EffectiveProfile.withSessionForks(f.profile,
                                new EffectiveProfile.ForkLimits(2, 32, 32, 8192));
                        default -> EffectiveProfile.withSessionForks(EffectiveProfile.withManagedChildSessions(
                                EffectiveProfile.withManagedMemory(EffectiveProfile.withTurnPublication(
                                        EffectiveProfile.withTurnPauseControls(
                                                EffectiveProfile.withSessionUpdates(f.profile, 2), 2))), 2, 2),
                                new EffectiveProfile.ForkLimits(2, 32, 32, 8192));
                    };
                    Map<String, String> replacements = new LinkedHashMap<>();
                    replacements.put(f.profile.digest(), profile.digest());
                    var binding = SessionBinding.read(rebase(f.binding, replacements));
                    replacements.put(f.binding.digest(), binding.digest());
                    var command = CommandMaterial.read(rebase(f.submit, replacements));
                    replacements.put(f.submit.digest(), command.digest());
                    var step = StepMaterial.read(rebase(f.step, replacements));
                    replacements.put(f.step.digest(), step.digest());
                    var prepared = PreparedCall.read(rebase(f.prepared, replacements));
                    MaterialJoins.prepared(prepared, step, command, f.trustA, binding, f.release, f.intent,
                            f.originalSubmit(), profile, f.policy);
                    assertThatThrownBy(() -> MaterialJoins.prepared(prepared, step, command, f.trustA, f.binding,
                            f.release, f.intent, f.originalSubmit(), profile, f.policy))
                            .isInstanceOf(IllegalArgumentException.class);
                    assertThatThrownBy(() -> MaterialJoins.prepared(prepared, step, command, f.trustB, binding,
                            f.release, f.intent, f.originalSubmit(), profile, f.policy))
                            .isInstanceOf(IllegalArgumentException.class);
                    assertThatThrownBy(() -> MaterialJoins.prepared(prepared, step, command, f.trustA, binding,
                            f.release, f.intent, f.originalSubmit(), f.profile, f.policy))
                            .isInstanceOf(IllegalArgumentException.class);
                    assertThat(f.profile.value().id()).isEqualTo("pg-trusted-write");
                    assertThat(f.binding.effectiveProfileDigest()).isEqualTo(f.profile.digest());
                }));
    }

    private static byte[] rebase(Material original,Map<String,String> replacements) {
        String value = new String(original.bytes(),StandardCharsets.UTF_8);
        // Component-only exact digest substitution: every replacement remains a same-width scalar;
        // canonical keys, original timestamps, invocation identities and artifact bytes are unchanged.
        for(var entry:replacements.entrySet()) value=value.replace("\""+entry.getKey()+"\"","\""+entry.getValue()+"\"");
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void readOnlyProfileCannotAuthorizeAnOtherwiseSelfConsistentRefundChain() throws Exception {
        Fixture f = new Fixture();
        var readOnly = ProfileReaderV1.readEffective(bytes("readonly-profile"), 1048576);
        var binding = SessionBinding.read(bytes("readonly-binding"));
        var command = CommandMaterial.read(bytes("readonly-submit"));
        var step = StepMaterial.read(bytes("readonly-step"));
        var call = PreparedCall.read(bytes("readonly-prepared"));
        assertThat(readOnly.value().id()).isEqualTo("pg-session");
        assertThat(binding.effectiveProfileDigest()).isEqualTo(readOnly.digest());
        MaterialJoins.command(command, f.trustA, binding, f.originalSubmit());
        assertThat(call.source().sessionBindingRef()).isEqualTo(binding.digest());
        assertThat(call.source().stepMaterialRef()).isEqualTo(step.digest());
        assertThat(step.commandMaterialRef()).isEqualTo(command.digest());
        assertThatThrownBy(() -> MaterialJoins.prepared(call, step, command, f.trustA, binding, f.release, f.intent,
                f.originalSubmit(), readOnly, f.policy))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("strong refund profile");
    }

    @Test
    void policyIncludesImplementationAndRejectsSubstitution() throws Exception {
        Fixture f = new Fixture();
        MaterialJoins.approvalPolicy(f.policy, f.release);
        var old = f.policy.binding();
        var altered = new ApprovalPolicyMaterial(
                new PolicyBinding(new ImplementationDescriptor(old.implementation().artifactId(), "malicious.Other",
                                old.implementation().abi()), old.configuration()));
        assertThat(altered.digest()).isNotEqualTo(f.policy.digest());
        assertThatThrownBy(() -> MaterialJoins.approvalPolicy(altered, f.release)).isInstanceOf(
                IllegalArgumentException.class);
    }

    @Test
    void wrongRunAndSubstitutedPreparedCallAreRejectedAtDispatch() throws Exception {
        Fixture f = new Fixture();
        ToolDispatchBinding original = f.toolBinding();
        var wrongRun = new ToolDispatchBinding(new OccurrenceRef(new RunRef("other-domain",
                                f.dispatch.occurrenceRef().runRef().runId()), f.dispatch.occurrenceRef().effectId()),
                original.preparedCallRef(), original.stepMaterialRef(), original.turnRef(), original.toolBindingId(),
                original.sourceToolCallId());
        assertThatThrownBy(() -> f.dispatched(wrongRun)).isInstanceOf(IllegalArgumentException.class);
        var changedP = new ToolDispatchBinding(original.occurrenceRef(), "sha256:" + "b".repeat(64),
                original.stepMaterialRef(), original.turnRef(), original.toolBindingId(), original.sourceToolCallId());
        assertThatThrownBy(() -> f.dispatched(changedP)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void selectedWaitOccurrenceAndOriginalDecisionDigestCannotBeSubstituted() throws Exception {
        Fixture f = new Fixture();
        var original = f.selection();
        var wrongOccurrence = new ApprovalBinding(original.interactionRef(), original.requestRevision(),
                original.runRef(), original.sourceRef(), original.requestRef(), original.preparedCallRef(),
                original.responseCommandRef(), original.decisionRef(), original.waitId(),
                original.waitOccurrenceSequence() + 1, original.nativeResultDigest());
        assertThatThrownBy(() -> f.approved(f.approval, f.nativeEvidence, wrongOccurrence))
            .isInstanceOf(IllegalArgumentException.class);
        var wrongDecision = new ApprovalBinding(original.interactionRef(), original.requestRevision(), original.runRef(),
                original.sourceRef(), original.requestRef(), original.preparedCallRef(), original.responseCommandRef(),
                "sha256:" + "c".repeat(64), original.waitId(), original.waitOccurrenceSequence(),
                original.nativeResultDigest());
        assertThatThrownBy(() -> f.approved(f.approval, f.nativeEvidence, wrongDecision))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lateProjectionPreservesHistoricalApprovalAndFirstApplicationObservation() throws Exception {
        Fixture f = new Fixture();
        Instant late = Instant.parse("2026-10-25T02:00:00.000000Z");
        var n = f.nativeEvidence;
        var evidence = new NativeAdoptionEvidence(n.commandRef(), n.interactionRef(), n.runRef(), n.sourceRef(),
                n.requestRef(), n.preparedCallRef(), n.decisionRef(), n.waitId(), n.waitOccurrenceSequence(), n.originalObservationRef(),
                n.observedAt(), n.observedResultDigest(), n.deliverySeqAtCut(),
                new AuthorityCut(n.observedCut().scope(), n.observedCut().revision(), late), late);
        var a = f.approval;
        var lateFact = new ApprovalFact(a.interactionRef(), a.interactionRevision(), a.preparedCallRef(),
                a.responseCommandRef(), a.responseCommandMaterialRef(), a.approverTrustRef(), a.decision(),
                a.approvalPolicyRef(), evidence.digest(), a.adoptedSessionRevision(), a.waitObservedAt(), late,
                a.expiresAt(), a.sourceVisibilityRevision());
        f.approved(lateFact, evidence, f.selection());
        assertThat(lateFact.waitObservedAt()).isEqualTo(n.observedAt());
        assertThat(lateFact.projectedAt()).isAfter(lateFact.expiresAt());
    }

    @Test
    void targetTimeAtExpiryCannotBecomeANewWritePermit() throws Exception {
        Fixture f = new Fixture();
        var d = f.dispatch;
        var a = d.authorization();
        var expiredAuth = new TargetAuthEvidence(a.targetAuthorityId(), a.tenantId(), a.applicationId(),
                a.securityRevision(), f.prepared.source().expiresAt(), a.initiator(), a.approver(), a.executor(),
                a.approvalFactRef());
        var expired = new DispatchEvidence(d.occurrenceRef(), d.dispatchAttemptId(), d.preparedCallRef(),
                d.approvalFactRef(), d.commandTrustRef(), d.sessionBindingRef(), d.releaseRef(), d.operation(),
                expiredAuth, d.credentialResolution(), d.budget(), d.executionAuthority(), d.runtimeAttestationRef(),
                d.sourceVisibilityRevision());
        assertThatThrownBy(() -> MaterialJoins.dispatch(expired, f.prepared, f.approval, f.trustA, f.trustB, f.binding,
                f.invocation, f.runtime, f.toolBinding()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void originalReceiptIsNeverReboundToLaterPreparation() throws Exception {
        Fixture f = new Fixture();
        MaterialJoins.originalReceipt(f.prepared.operation(), f.prepared.resource(), f.receipt);
        var r = f.prepared.resource();
        var changed = TargetResource.order(r.targetAuthorityId(), r.tenantId(), r.applicationId(), r.accountId(),
                r.namespace(), "different-order");
        assertThatThrownBy(() -> MaterialJoins.originalReceipt(f.prepared.operation(), changed, f.receipt))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(f.receipt.preparedCallRef()).isEqualTo(f.prepared.digest());
    }

    @Test
    void canonicalBytesAndCollectionsAreOwnedAndFingerprintIsNotClosureContent() throws Exception {
        Fixture f = new Fixture();
        byte[] before = f.prepared.bytes(), copy = f.prepared.bytes();
        copy[0] = 0;
        assertThat(f.prepared.bytes()).containsExactly(before);
        assertThatThrownBy(() -> f.release.toolBindings().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(MaterialClosure.directReferences(f.invocation, f.release)).isEmpty();
        assertThat(MaterialClosure.directReferences(f.prepared, f.release))
            .anyMatch(ref -> ref.digest().equals(f.policy.digest())
                    && ref.expectedSchema().orElse("").equals(ApprovalPolicyMaterial.SCHEMA));
        assertThat(MaterialClosure.directReferences(f.nativeEvidence, f.release, f.prepared))
            .filteredOn(ref -> ref.kind() == MaterialReference.Kind.SOURCE_EVIDENCE)
            .hasSize(4);
    }


    @Test
    void exactPreparedClosureBindsBaseAndReviewedReleaseShapesWithoutSchemaInference() throws Exception {
        Fixture f = new Fixture();
        var reviewed = SkillMaterialClosureTest.reviewed(f.release);
        for (var release : List.of(f.release, reviewed)) {
            var prepared = PreparedCall.read(new String(f.prepared.bytes(), StandardCharsets.UTF_8)
                    .replace(f.release.digest(), release.digest()).getBytes(StandardCharsets.UTF_8));
            var evidence = NativeAdoptionEvidence.read(new String(f.nativeEvidence.bytes(), StandardCharsets.UTF_8)
                    .replace(f.prepared.digest(), prepared.digest()).getBytes(StandardCharsets.UTF_8));
            assertThat(MaterialClosure.directReferences(evidence, release, prepared))
                    .anyMatch(ref -> ref.digest().equals(prepared.digest())
                            && ref.expectedSchema().orElse("").equals(prepared.schema()));
            var otherRelease = release.equals(f.release) ? reviewed : f.release;
            assertThatThrownBy(() -> MaterialClosure.directReferences(evidence, otherRelease, prepared))
                    .isInstanceOf(IllegalArgumentException.class);
            var changed = PreparedCall.read(new String(prepared.bytes(), StandardCharsets.UTF_8)
                    .replace(prepared.source().approvalPolicyRef(), "sha256:" + "f".repeat(64)).getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> MaterialClosure.directReferences(evidence, release, changed))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void wrongDigestRawBlobAndActorAreRejected() throws Exception {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> PreparedCall.read(f.prepared.bytes(), "sha256:" + "f".repeat(64)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialJoins.verifyBlob(f.submit.requestContent().content(), new byte[] {1, 2}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialJoins.command(f.submit, f.trustB, f.binding, f.originalSubmit()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(PreparedCall.read(bytes("max-counter")).source().sourceVisibilityRevision()).isEqualTo(Long.MAX_VALUE);
    }

    private static Material read(String schema, byte[] bytes, String digest) {
        return switch (schema) {
            case ReleaseManifest.SCHEMA -> ReleaseManifest.read(bytes, digest);
            case ApprovalPolicyMaterial.SCHEMA -> ApprovalPolicyMaterial.read(bytes, digest);
            case SessionBinding.SCHEMA -> SessionBinding.read(bytes, digest);
            case CommandTrust.SCHEMA -> CommandTrust.read(bytes, digest);
            case CommandMaterial.SCHEMA -> CommandMaterial.read(bytes, digest);
            case RuntimeDescriptor.SCHEMA -> RuntimeDescriptor.read(bytes, digest);
            case RuntimeCompatibility.SCHEMA -> RuntimeCompatibility.read(bytes, digest);
            case RuntimeAttestation.SCHEMA -> RuntimeAttestation.read(bytes, digest);
            case StepMaterial.SCHEMA -> StepMaterial.read(bytes, digest);
            case RefundIntent.SCHEMA -> RefundIntent.read(bytes, digest);
            case PreparedCall.SCHEMA -> PreparedCall.read(bytes, digest);
            case NativeAdoptionEvidence.SCHEMA -> NativeAdoptionEvidence.read(bytes, digest);
            case ApprovalFact.SCHEMA -> ApprovalFact.read(bytes, digest);
            case InvocationAuthority.SCHEMA -> InvocationAuthority.read(bytes, digest);
            case DispatchEvidence.SCHEMA -> DispatchEvidence.read(bytes, digest);
            case RefundResult.SCHEMA -> RefundResult.read(bytes, digest);
            case TargetReceipt.SCHEMA -> TargetReceipt.read(bytes, digest);
            default -> throw new IllegalArgumentException("unknown test schema");
        };
    }

    private static byte[] bytes(String name) throws IOException {
        return resource(name + ".json");
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream input = MaterialContractTest.class.getResourceAsStream("/material-v2/" + name)) {
            if (input == null) {
                throw new IOException("missing fixture");
            }
            return input.readAllBytes();
        }
    }

    private static final class Fixture {
        final ReleaseManifest release = ReleaseManifest.read(bytes("release"));
        final ApprovalPolicyMaterial policy = ApprovalPolicyMaterial.read(bytes("policy"));
        final SessionBinding binding = SessionBinding.read(bytes("binding"));
        final CommandTrust trustA = CommandTrust.read(bytes("trustA")), trustB = CommandTrust.read(bytes("trustB"));
        final CommandMaterial submit = CommandMaterial.read(bytes("submit")), response =
                CommandMaterial.read(bytes("response"));
        final StepMaterial step = StepMaterial.read(bytes("step"));
        final RefundIntent intent = RefundIntent.read(bytes("intent"));
        final PreparedCall prepared = PreparedCall.read(bytes("prepared"));
        final ApprovalFact approval = ApprovalFact.read(bytes("approval"));
        final NativeAdoptionEvidence nativeEvidence = NativeAdoptionEvidence.read(bytes("native"));
        final InvocationAuthority invocation = InvocationAuthority.read(bytes("invocation"));
        final DispatchEvidence dispatch = DispatchEvidence.read(bytes("dispatch"));
        final RefundResult result = RefundResult.read(bytes("result"));
        final TargetReceipt receipt = TargetReceipt.read(bytes("receipt"));
        final RuntimeAttestation runtime = RuntimeAttestation.read(bytes("runtimeAttestation"));
        final RuntimeDescriptor descriptor = RuntimeDescriptor.read(bytes("runtimeDescriptor"));
        final RuntimeCompatibility compatibility = RuntimeCompatibility.read(bytes("runtimeCompatibility"));
        final EffectiveProfile profile = ProfileReaderV1.readEffective(bytes("profile"), 1048576);

        Fixture() throws IOException {
        }

        CommandIntentInput.Submit originalSubmit() {
            return new CommandIntentInput.Submit(binding.sessionRef(),
                    new CommandIntentInput.IntentActor("users", "A", CommandIntentInput.ActorKind.HUMAN),
                    new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(List.of(MessageContent.text(
                                            "Refund O17")), Optional.of(Map.of("refundRequestId", "refund79"))),
                            Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
        }

        CommandIntentInput.Respond originalResponse() {
            return new CommandIntentInput.Respond(approval.interactionRef(),
                    new CommandIntentInput.IntentActor("users", "B", CommandIntentInput.ActorKind.HUMAN),
                    new CommandIntentInput.RespondRequest(4, new CommandIntentInput.Approve(prepared.digest())),
                    Optional.empty());
        }

        ApprovalBinding selection() {
            var n = nativeEvidence;
            return new ApprovalBinding(n.interactionRef(), 4, n.runRef(), n.sourceRef(), n.requestRef(),
                    n.preparedCallRef(), n.commandRef(), n.decisionRef(), n.waitId(), n.waitOccurrenceSequence(), n.observedResultDigest());
        }

        ToolDispatchBinding toolBinding() {
            return new ToolDispatchBinding(dispatch.occurrenceRef(), prepared.digest(), prepared.source().stepMaterialRef(),
                    prepared.source().turnRef(), prepared.source().toolBindingId(), prepared.source().sourceToolCallId());
        }

        void prepared() {
            MaterialJoins.prepared(prepared, step, submit, trustA, binding, release, intent, originalSubmit(), profile,
                    policy);
        }

        void approved() {
            approved(approval, nativeEvidence, selection());
        }

        void approved(ApprovalFact fact, NativeAdoptionEvidence evidence, ApprovalBinding selected) {
            MaterialJoins.approval(fact, prepared, trustB, response, binding, originalResponse(), evidence, selected);
        }

        void dispatched() {
            dispatched(toolBinding());
        }

        void dispatched(ToolDispatchBinding actual) {
            MaterialJoins.dispatch(dispatch, prepared, approval, trustA, trustB, binding, invocation, runtime, actual);
        }
    }
}
