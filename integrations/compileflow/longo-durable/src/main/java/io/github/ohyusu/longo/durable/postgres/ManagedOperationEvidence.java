package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresManagedRuntime.*;
import static io.github.ohyusu.longo.durable.postgres.ManagedMaterialBundle.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;

/** Original native materialization, reservation and adoption joins shared by closed write branches. */
final class ManagedOperationEvidence {
    private static final JsonMapper JSON = JsonMapper.builder().disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    @FunctionalInterface
    interface OperationRoute {
        ExecutionRegistration.ToolRoute require(ExecutionRegistration registration, ReleaseManifest release,
                io.github.ohyusu.longo.durable.binding.DurableToolBinding binding);
    }
    record Preparation(Origin origin, ReleaseManifest release, SessionBinding session,
            Materialized materialized, Bundle bundle, CommandTrust trust, CommandMaterial command,
            StepMaterial step, ApprovalPolicyMaterial policy, PreparedOperationSource source) {}

    /**
     * Builds the same original causal source for every approved operation. Target-specific code runs only
     * after the native reservation, immutable registration and actual materialized Step have been joined.
     */
    static Preparation prepare(PostgresManagedRuntime runtime, ManagedExecutionHost executionHost, ScopeContext scope, SecurityAuthority security,
            DurableAgentFrame pending, io.github.ohyusu.longo.durable.binding.DurableToolBinding binding,
            ToolCall sourceCall, DurableEffectContext preparation, java.util.function.Predicate<EffectiveProfile> capability,
            OperationRoute routes, java.util.function.Function<ExecutionRegistration.ToolRoute, String> inputSchema) {
        Assembly a = runtime.assembly();
        EffectInvocation actual = nativePreparation(pending, sourceCall, preparation);
        if (!(sourceCall.input() instanceof ToolInput.Json)) throw unavailable("Approved operation requires exact JSON input");
        validateReservation(pending, sourceCall);
        Origin original = a.protocol().transaction(c -> origin(c, a, pending));
        if (!capability.test(original.invocation.profile())) throw unavailable("Original Session lacks operation capability");
        verifyOriginalRegistration(a, original);
        ReleaseManifest release = Objects.requireNonNull(executionHost.publication(original.invocation.releaseRef()));
        same(release.digest(), original.invocation.releaseRef(), "original Release");
        MaterialJoins.release(release);
        original.registration.validateRelease(release);
        var route = routes.require(original.registration, release, binding);
        same(sourceCall.toolName(), route.toolName(), "original Tool name");
        SessionBinding session = original.sessionBinding;
        same(session.sessionRef(), original.invocation.sessionRef(), "original Session binding");
        same(session.releaseRef(), release.digest(), "Session Release");
        same(session.effectiveProfileDigest(), original.invocation.profile().digest(), "accepted profile");
        if (session.boundAt().isBefore(original.invocation.sessionCreatedAt())
                || session.boundAt().isAfter(original.invocation.boundAt()))
            throw unavailable("Session binding differs from original Run bind");
        var materialized = a.protocol().transaction(c -> materialized(c, a, pending));
        var full = materialized.step().evidence();
        var deployment = a.deployments().resolve(new io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest(pending.bindingDigest()))
                .orElseThrow(() -> unavailable("Pinned deployment unavailable"));
        var selectedModel = full.selectedModel(deployment);
        String modelSlot = original.registration.modelRoutes().entrySet().stream().filter(entry -> {
            var value = entry.getValue();
            return value.contribution().equals(full.modelProvider()) && value.modelId().equals(full.modelId())
                    && value.runtimeImplementationRef().equals("sha256:" + selectedModel.implementationDigest());
        }).map(Map.Entry::getKey).reduce((x, y) -> { throw unavailable("Ambiguous original model binding"); })
                .orElseThrow(() -> unavailable("Selected Step model is not registered"));
        List<String> visible = full.tools().stream().map(tool -> {
            var resolved = tool.resolve(deployment);
            var exact = original.registration.toolRoutes().get(resolved.toolName());
            actualRoute(exact, resolved);
            ToolBinding declared = release.toolBindings().get(resolved.toolName());
            if (resolved.tool().tool().effectKind() == EffectKind.READ_ONLY) {
                if (!(declared instanceof ReadToolBinding) || !(exact instanceof ExecutionRegistration.ReadRoute))
                    throw unavailable("Visible READ differs from original Release");
            } else {
                routes.require(original.registration, release, resolved);
            }
            return resolved.toolName();
        }).sorted().toList();
        if (!visible.contains(route.toolName())) throw unavailable("Original Tool was not visible in the Step");
        var evidence = materialized.runtime();
        MaterialJoins.runtime(evidence.attestation(), evidence.compatibility(), evidence.descriptor(), release);
        schemaContent(release, session.resolvedDefaults());
        schemaContent(release, evidence.descriptor().environment());
        var actor = new ActorRef(original.submit.actor().issuerId(), original.submit.actor().subjectId(),
                ActorRef.Kind.valueOf(original.submit.actor().kind().name()));
        var trust = new CommandTrust(original.invocation.sessionRef().scope(), scope,
                original.invocation.submitCommandRef(), actor, actor, security, original.invocation.acceptedAt());
        Bundle bundle = new Bundle();
        materialized.blocks().forEach(bundle::add);
        var command = new CommandMaterial(original.invocation.submitCommandRef(), CommandMaterial.Kind.SUBMIT,
                io.github.ohyusu.longo.api.wire.CommandIntentCodec.encode(original.submit).digest(), trust.digest(), session.digest(),
                content(bundle, release, "cfa.submit-request/1",
                        io.github.ohyusu.longo.api.wire.CommandIntentCodec.encodeRequest(original.submit).bytes()),
                original.invocation.acceptedAt(), original.invocation.sourceVisibilityRevision());
        var run = new RunRef(((EffectiveProfile.PgExecution) original.invocation.profile().value().execution())
                .transactionDomainRef(), pending.agentRunId());
        var step = new StepMaterial(new StepRef(run, materialized.step().materializationEffectId()),
                original.invocation.turnRef(), original.invocation.submitCommandRef(), command.digest(), trust.digest(),
                session.digest(), release.digest(), original.invocation.committedHistoryHead(),
                content(bundle, release, "cfa.durable-materialization-observation/1", materialized.bytes()),
                content(bundle, release, "cfa.durable-effective-conversation/1", JSON.writeValueAsBytes(Map.of("messages", full.conversation()))),
                modelSlot, visible, content(bundle, release, "cfa.durable-provider-options/1", JSON.writeValueAsBytes(full.modelOptions())),
                evidence.attestation().digest(), original.invocation.sourceVisibilityRevision());
        var policy = new ApprovalPolicyMaterial(release.policies().approval());
        Instant preparedAt = actual.observedBeginInvocationAcceptedAt();
        Instant expiresAt = Instant.parse(pending.toolApprovalRequest().get("deadline").toString());
        if (!preparedAt.isBefore(expiresAt) || expiresAt.isAfter(preparation.deadline()))
            throw unavailable("Original preparation deadline elapsed");
        var source = new PreparedOperationSource(original.invocation.turnRef(), original.invocation.submitCommandRef(),
                new OccurrenceRef(run, actual.effectId()), step.digest(), trust.digest(), session.digest(), release.digest(),
                sourceCall.id().value(), route.toolName(), content(bundle, release, inputSchema.apply(route),
                sourceCall.input().raw().getBytes(java.nio.charset.StandardCharsets.UTF_8)), route.resourceBindingId(), policy.digest(),
                preparedAt, expiresAt, original.invocation.sourceVisibilityRevision());
        return new Preparation(original, release, session, materialized, bundle, trust, command, step, policy, source);
    }

    static void actualRoute(ExecutionRegistration.ToolRoute route,
            io.github.ohyusu.longo.durable.binding.DurableToolBinding binding) {
        if (route == null || !route.toolName().equals(binding.toolName())
                || !route.contribution().equals(binding.tool().provider())
                || !route.runtimeImplementationRef().equals("sha256:" + binding.implementationDigest()))
            throw unavailable("Actual Tool differs from original registration");
    }

    static void retainPreparation(PostgresManagedRuntime runtime, ManagedMaterialHost host, DurableAgentFrame pending,
            Preparation evidence, PreparedOperation prepared, ToolCall sourceCall) {
        same(prepared.source(), evidence.source(), "prepared original source");
        PreparedCallSource.verify(prepared, sourceCall);
        var original = evidence.origin();
        var bundle = evidence.bundle();
        var a = runtime.assembly();
        bundle.add(new MaterialBlock(io.github.ohyusu.longo.api.wire.CommandIntentCodec.INTENT_VERSION,
                io.github.ohyusu.longo.api.wire.CommandIntentCodec.encode(original.submit).bytes()));
        bundle.add(new MaterialBlock(original.invocation.profile().value().schemaVersion(),
                io.github.ohyusu.longo.api.wire.ProfileCodec.encode(original.invocation.profile().value()).bytes()));
        var actual = evidence.materialized().runtime();
        for (Material material : List.of(evidence.release(), evidence.session(), actual.descriptor(), actual.compatibility(),
                actual.attestation(), evidence.trust(), evidence.command(), evidence.step(), evidence.policy(), prepared)) bundle.add(material);
        closeBundle(bundle, evidence.release(), actual.descriptor(), prepared.source().turnRef(), host);
        a.protocol().transaction(c -> {
            Origin current = origin(c, a, pending);
            same(current.invocation, original.invocation, "original admission and visibility");
            same(current.registration.digest(), original.registration.digest(), "original registration");
            same(current.configuration, original.configuration, "original configuration");
            for (MaterialBlock block : bundle.blocks.values()) {
                String retained = PostgresSessionMaterials.retain(c, a.settings(), prepared.source().turnRef().sessionRef().scope(),
                        "TURN", prepared.source().turnRef().turnId(), block.schema, block.bytes);
                same(retained, block.digest(), "retained original material");
            }
            return null;
        });
    }
    record CommittedStep(String runId, String materializationEffectId, String observationRef, Instant observedAt,
            DurableStepEvidence evidence) {
        CommittedStep {
            Objects.requireNonNull(evidence);
            runId = WireScalars.opaqueRef(runId, "runId");
            materializationEffectId = WireScalars.opaqueRef(materializationEffectId, "materializationEffectId");
            observationRef = WireScalars.digest(observationRef, "observationRef");
            Objects.requireNonNull(observedAt);
        }
    }
    record AdoptionPointer(String requestRef, String effectId, String observationRef) {}

    static AdoptionPointer adoptionPointer(Connection c, Assembly a, PreparedOperation p) throws SQLException {
        Row inbox = row(c,
                "SELECT request_ref,native_adoption_evidence_ref FROM cfa_durable_inbox "
                + "WHERE scope_id=? AND session_id=? AND turn_id=? AND prepared_call_ref=? AND binding_run_id=?::uuid",
                a.protocol().scope(), p.source().turnRef().sessionRef().sessionId(), p.source().turnRef().turnId(),
                p.digest().substring(7), p.source().occurrenceRef().runRef().runId());
        String source = "sha256:" + inbox.text("native_adoption_evidence_ref");
        NativeAdoptionEvidence nativeEvidence = NativeAdoptionEvidence.read(PostgresSessionMaterials.read(c,
                        a.settings(), source, NativeAdoptionEvidence.SCHEMA), source);
        same(nativeEvidence.preparedCallRef(), p.digest(), "original adopted P");
        same(nativeEvidence.runRef(), p.source().occurrenceRef().runRef(), "original adopted Run");
        same(nativeEvidence.requestRef(), "sha256:" + inbox.text("request_ref"), "original adopted request");
        Row receipt = row(c,
                "SELECT effect_id FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='approval' "
                + "AND request_digest=? AND result_digest=?", a.settings().storageNamespaceRef(),
                p.source().occurrenceRef().runRef().runId(), inbox.text("request_ref"),
                nativeEvidence.originalObservationRef().substring(7));
        return new AdoptionPointer(nativeEvidence.requestRef(), receipt.text("effect_id"),
                nativeEvidence.originalObservationRef());
    }

    record Reservation(BudgetEvidence budget, List<MaterialBlock> blocks) {}

    /** Pure original admission lookup for native or manual receipt recovery; allocates no new budget or attempt. */
    static String originalProviderTurn(Connection c, Assembly a, PreparedOperation p) throws SQLException {
        Row receipt = row(c, "SELECT result_digest FROM cfa_durable_receipt "
                + "WHERE tenant=? AND run_id=? AND effect_id=? AND operation='admission'",
                a.settings().storageNamespaceRef(), p.source().occurrenceRef().runRef().runId(), p.source().occurrenceRef().effectId());
        var frame = sourceDocuments(c, a, new Bundle())
                .read(receipt.text("result_digest"), DurableAgentProcessActions.Observation.class).frame();
        same(frame.agentRunId(), p.source().occurrenceRef().runRef().runId(), "original receipt Run");
        same(frame.preparedCall(p.source().sourceToolCallId()).orElseThrow(() -> unavailable("Original admission lacks preparation")),
                p.digest(), "original receipt preparation");
        var step = DurableStepEvidence.decode(frame.currentStep());
        return "dturn_" + DurableBindingIdentities.digest(frame.agentRunId() + '\n' + step.providerTurn()).substring(0, 48);
    }

    static Reservation reservation(Connection c, Assembly a, PreparedOperation p, ToolInvocation invocation,
            CommandTrust originalTrust) throws SQLException {
        Row receipt = row(c,
                "SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='admission'",
                a.settings().storageNamespaceRef(), p.source().occurrenceRef().runRef().runId(), p.source().occurrenceRef().effectId());
        Bundle source = new Bundle();
        var observed = sourceDocuments(c, a, source)
            .read(receipt.text("result_digest"), DurableAgentProcessActions.Observation.class);
        DurableAgentFrame frame = observed.frame();
        same(frame.agentRunId(), invocation.runId().value(), "original reservation Run");
        same(frame
                    .preparedCall(invocation.callId().value())
                    .orElseThrow(() -> unavailable("Native admission did not commit this P")), p.digest(),
                "original admitted P");
        ToolCall call = ToolCall.of(invocation.callId(), invocation.toolName(), invocation.input(), Map.of());
        validateReservation(frame, call);
        var step = DurableStepEvidence.decode(frame.currentStep());
        String providerTurn = "dturn_"
                + DurableBindingIdentities
                    .digest(frame.agentRunId() + '\n' + step.providerTurn())
                    .substring(0, 48);
        same(invocation.turnId().value(), providerTurn, "original provider turn");
        same(originalTrust.digest(), p.source().commandTrustRef(), "original budget trust");
        String identity = InternalMaterialCodec
            .encode(Map.of("authority", originalTrust.scopeContext().authorityId(), "run", frame.agentRunId(),
                            "toolCall", p.source().sourceToolCallId()), 4096)
            .digest();
        Instant deadline = frame.deadlineBound().isBefore(p.source().expiresAt()) ? frame.deadlineBound() : p.source().expiresAt();
        return new Reservation(new BudgetEvidence(originalTrust.scopeContext().authorityId(), frame.agentRunId(),
                        "tool_" + identity.substring(7), deadline), List.copyOf(source.blocks.values()));
    }

    /** Joins the pending approval to the currently admitted native preparation attempt. */
    static EffectInvocation nativePreparation(DurableAgentFrame pending, ToolCall sourceCall,
            DurableEffectContext preparation) {
        EffectInvocation actual = preparation.invocationAuthority()
                .orElseThrow(() -> unavailable("Native preparation authority missing"));
        if (EffectInvocation.current().orElse(null) != actual || !actual.operation().equals("DISPATCH")
                || !actual.runId().equals(pending.agentRunId()) || !actual.effectId().equals(preparation.effectId())
                || pending.toolApprovalRequest().isEmpty() || pending.interactionCreatedCount() < 1
                || pending.interactionCreatedCount() > DurableAgentInteractions.LIMIT) {
            throw unavailable("Preparation does not identify the admitted native occurrence");
        }
        same(AgentObservationCodec.decodeToolCall(pending.toolApprovalRequest().get("toolCall")), sourceCall,
                "original approval source ToolCall");
        return actual;
    }

    /**
     * Confirms the original deterministic whole-batch reservation, not a new per-attempt allocation.
     */
    static void validateReservation(DurableAgentFrame frame, ToolCall source) {
        var limits = AgentRunLimitsCodec.decode(frame.runLimits());
        var state = DurableAgentStateCodec.decode(frame.agentState(), limits);
        if (state.phase() != AgentLoopState.Phase.TOOLS_PENDING
                || state.messages().isEmpty()) {
            throw unavailable("Original reserved Tool batch missing");
        }
        var calls = state.messages().get(state.messages().size() - 1).toolCalls();
        if (calls.isEmpty() || state.toolCalls() < calls.size() || state.toolCalls() > limits.maxToolCalls()) {
            throw unavailable("Original Tool reservation is outside its Run budget");
        }
        long matches = calls
            .stream()
            .filter(v -> v.id().equals(source.id()) && v.toolName().equals(source.toolName())
                    && v.input().equals(source.input()))
            .count();
        if (matches != 1) {
            throw unavailable("Source Tool call is not one exact reserved batch member");
        }
        if (frame.toolAdmissionIndex() < 0 || frame.toolAdmissionIndex() >= calls.size()
                || !calls.get(frame.toolAdmissionIndex()).id().equals(source.id())) {
            throw unavailable("Native admission does not identify this original reservation");
        }
    }

    static EvidenceDocuments sourceDocuments(Connection c, Assembly a, Bundle bundle) {
        return new EvidenceDocuments(new DurableEvidenceStore() {
            @Override
            public byte[] get(String bare) {
                try {
                    byte[] bytes =
                            PostgresSessionMaterials.read(c, a.settings(), "sha256:" + bare,
                                    "cfa.runtime-evidence-block/1");
                    same(digest(bytes), "sha256:" + bare, "native evidence block");
                    bundle.add(new MaterialBlock("cfa.runtime-evidence-block/1", bytes));
                    return bytes;
                } catch (SQLException failure) {
                    throw new IllegalStateException("Native evidence unavailable", failure);
                }
            }

            @Override
            public void put(String digest, byte[] value) {
                throw unavailable("Read-only native source");
            }

            @Override
            public Optional<String> receipt(String run, String effect, String operation, String request) {
                throw unavailable("Read-only native source");
            }

            @Override
            public void confirm(String run, String effect, String operation, String request, String result) {
                throw unavailable("Read-only native source");
            }
        });
    }

    record Materialized(CommittedStep step, byte[] bytes, List<MaterialBlock> blocks,
            ManagedMaterialHost.RuntimeEvidence runtime) {}

    /**
     * Reads the original, uncompressed materialization receipt through this same protected transaction.
     */
    static Materialized materialized(Connection c, Assembly a, DurableAgentFrame pending) throws SQLException {
        DurableStepEvidence compact = DurableStepEvidence.decode(pending.currentStep());
        int maximum = AgentRunLimitsCodec.decode(pending.runLimits()).maxProviderTurns();
        Materialized found = null;
        try (var statement = c.prepareStatement(
                "SELECT effect_id,request_digest,result_digest FROM cfa_durable_receipt "
                + "WHERE tenant=? AND run_id=? AND operation='materialize' ORDER BY effect_id LIMIT ?")) {
            statement.setString(1, a.settings().storageNamespaceRef());
            statement.setString(2, pending.agentRunId());
            statement.setInt(3, maximum + 1);
            try (var rows = statement.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    if (++count > maximum) {
                        throw unavailable("Run materialization receipts exceed admitted provider limit");
                    }
                    String effect = rows.getString("effect_id"), ref = rows.getString("result_digest");
                    Bundle original = new Bundle();
                    var documents = sourceDocuments(c, a, original);
                    var observation = documents.read(ref, DurableAgentProcessActions.Observation.class);
                    same(observation.frame().agentRunId(), pending.agentRunId(), "materialization Run");
                    same(observation.frame().bindingDigest(), pending.bindingDigest(), "materialization deployment");
                    if (observation.frame().currentStep().isEmpty()) {
                        continue;
                    }
                    var full = DurableStepEvidence.decode(observation.frame().currentStep());
                    if (!full.compactAfterProvider().equals(compact)) {
                        continue;
                    }
                    if (found != null) {
                        throw unavailable("Exact Step has multiple source materializations");
                    }
                    var runtime = PostgresMaterializationRuntime.read(c, a.protocol().scope(), a.settings(), "sha256:"
                            + rows.getString("request_digest"), effect, "sha256:" + ref, observation, (schema, bytes) -> original.add(
                                    new MaterialBlock(schema, bytes)));
                    found = new Materialized(new CommittedStep(pending.agentRunId(), effect,
                                    "sha256:" + ref, observation.observedAt(), full),
                            JSON.writeValueAsBytes(observation), List.copyOf(original.blocks.values()),
                            runtime.runtime());
                }
            }
        }
        if (found == null) {
            throw unavailable("Original Step materialization receipt unavailable");
        }
        return found;
    }

    static EffectInvocation nativeAttempt(ToolInvocation invocation, DurableEffectContext context, String operation) {
        EffectInvocation actual = context.invocationAuthority().orElseThrow(() -> unavailable("Native invocation authority missing"));
        if (EffectInvocation.current().orElse(null) != actual || !actual.operation().equals(operation)
                || !actual.effectId().equals(context.effectId()) || !actual.runId().equals(invocation.runId().value()))
            throw unavailable("Invocation does not identify the actual native attempt");
        return actual;
    }
    @FunctionalInterface
    interface RuntimeQualifier {
        ManagedMaterialHost.RuntimeEvidence qualify(ReleaseManifest release, DurableStepEvidence step,
                EffectInvocation actual, io.github.ohyusu.longo.api.session.SessionRef originalSession);
    }
    static Optional<String> captureMaterialization(PostgresManagedRuntime runtime, ManagedMaterialHost host,
            RuntimeQualifier qualifier, DurableAgentContinuation input, String effectId,
            DurableAgentFrame observed, DurableEffectContext context) {
        Assembly a = runtime.assembly();
        Bundle bundle = new Bundle();
        Optional<Materialization> validated = runtime.validateMaterialization(input, effectId, observed, context, (schema,
                                                                                                                  bytes
                                                                                                          ) -> bundle.add(
                new MaterialBlock(schema, bytes)));
        if (validated.isEmpty()) {
            return Optional.empty();
        }
        Materialization materialization = validated.orElseThrow();
        Origin original = materialization.original();
        ReleaseManifest release = materialization.release();
        DurableStepEvidence step = materialization.step();
        EffectInvocation actual = materialization.actual();
        ManagedMaterialHost.RuntimeEvidence supplied =
                Objects.requireNonNull(qualifier.qualify(release, step, actual, original.invocation.sessionRef()));
        MaterialJoins.runtime(supplied.attestation(), supplied.compatibility(), supplied.descriptor(), release);
        schemaContent(release, supplied.descriptor().environment());
        if (supplied.attestation().observedAt().isAfter(actual.observedBeginInvocationAcceptedAt())) {
            throw unavailable("Runtime was not observed before actual materialization admission");
        }
        var pg = (EffectiveProfile.PgExecution) original.invocation.profile().value().execution();
        InvocationAuthority invocation = new InvocationAuthority(new OccurrenceRef(new RunRef(pg.transactionDomainRef(),
                                actual.runId()), effectId), "sha256:" + actual.leaseTokenFingerprint(),
                actual.dispatchAttemptNo(), actual.claimAuthorityTime(), actual.leaseUntilAtClaim(),
                actual.observedBeginInvocationAcceptedAt());
        var retained = new PostgresMaterializationRuntime.Retained(original.invocation.turnRef(), release.digest(),
                observed.bindingDigest(), "sha256:" + input.frameRef(), input.runId(), effectId, step.stepDigest(),
                step.runtimeGeneration(), step.runtimeCapabilityDigest(),
                PostgresMaterializationRuntime.stepEvidenceDigest(step), supplied, invocation,
                original.configuration.map(SessionConfiguration::digest));
        for (Material material :
                List.of(release, supplied.attestation(), supplied.compatibility(), supplied.descriptor(), invocation)) {
            bundle.add(material);
        }
        bundle.add(new MaterialBlock(original.registration.schema(), original.registration.bytes()));
        bundle.add(new MaterialBlock(original.requirement.schema(), original.requirement.bytes()));
        original.configuration.ifPresent(value -> bundle.add(new MaterialBlock(
                SessionConfiguration.SCHEMA, value.bytes())));
        ManagedMaterialBundle.closeBundle(bundle, release, supplied.descriptor(), original.invocation.turnRef(), host);
        MaterialBlock envelope =
                new MaterialBlock(PostgresMaterializationRuntime.SCHEMA,
                        PostgresMaterializationRuntime.encode(retained));
        bundle.add(envelope);
        a.protocol().transaction(c -> {
            Origin current = origin(c, a, observed);
            same(current.invocation, original.invocation, "original materialization source");
            same(current.registration.digest(), original.registration.digest(), "original materialization registration");
            same(current.configuration, original.configuration, "original materialization configuration");
            for (MaterialBlock block : bundle.blocks.values()) {
                PostgresSessionMaterials.retain(c, a.settings(), original.invocation.sessionRef().scope(), "TURN",
                        original.invocation.turnRef().turnId(), block.schema, block.bytes);
            }
            return null;
        });
        return Optional.of(envelope.digest());
    }

    static void verifyMaterialization(PostgresManagedRuntime runtime, DurableAgentContinuation input, String effectId, String observationRef,
            DurableAgentProcessActions.Observation original) {
        if (original.frame().currentStep().isEmpty()) {
            if (!original.frame().done() || original.materializationRuntimeRef() != null) {
                throw unavailable("Invalid terminal materialization observation");
            }
            return;
        }
        Assembly a = runtime.assembly();
        a
            .protocol()
            .transaction(c -> PostgresMaterializationRuntime.read(c, a.protocol().scope(), a.settings(),
                    "sha256:" + input.frameRef(), effectId, observationRef, original));
    }

    private ManagedOperationEvidence() {}
}
