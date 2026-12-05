package io.github.ohyusu.longo.durable.postgres;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable association inside the original materialization receipt, never an execution authority.
 * One current grammar retains the optional original configuration; its authority comes from the
 * original CREATE/SUBMIT/admission chain, independently of the material schema tag.
 * @hidden
 */
final class PostgresMaterializationRuntime {
    static final String SCHEMA = "cfa.materialization-runtime/1";
    private static final int MAX_BYTES = 16_384;
    private static final Set<String> FIELDS = Set.of("schema", "scope", "sessionId", "turnId", "releaseRef",
            "deploymentDigest", "requestFrameRef", "runId", "effectId", "stepDigest", "runtimeGeneration",
            "runtimeCapabilityDigest", "stepEvidenceDigest", "attestationRef", "compatibilityRef", "descriptorRef",
            "invocationRef");

    private PostgresMaterializationRuntime() {
    }

    record Retained(TurnRef turnRef, String releaseRef, String deploymentDigest, String requestFrameRef, String runId,
            String effectId, String stepDigest, long runtimeGeneration, String runtimeCapabilityDigest,
            String stepEvidenceDigest, ManagedRefundHost.RuntimeEvidence runtime, InvocationAuthority invocation,
            Optional<String> configurationRef) {
        Retained {
            Objects.requireNonNull(turnRef);
            releaseRef = WireScalars.digest(releaseRef, "releaseRef");
            deploymentDigest = bare(deploymentDigest);
            requestFrameRef = WireScalars.digest(requestFrameRef, "requestFrameRef");
            runId = WireScalars.opaqueRef(runId, "runId");
            effectId = WireScalars.opaqueRef(effectId, "effectId");
            stepDigest = bare(stepDigest);
            WireScalars.positiveCount(runtimeGeneration, "runtimeGeneration");
            runtimeCapabilityDigest = bare(runtimeCapabilityDigest);
            stepEvidenceDigest = WireScalars.digest(stepEvidenceDigest, "stepEvidenceDigest");
            Objects.requireNonNull(runtime);
            Objects.requireNonNull(invocation);
            configurationRef = Objects.requireNonNull(configurationRef, "configurationRef")
                .map(ref -> WireScalars.digest(ref, "configurationRef"));
            same(runId, invocation.occurrenceRef().runRef().runId());
            same(effectId, invocation.occurrenceRef().effectId());
        }
    }

    static byte[] encode(Retained value) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("schema", SCHEMA);
        fields.put("scope", value.turnRef().sessionRef().scope());
        fields.put("sessionId", value.turnRef().sessionRef().sessionId());
        fields.put("turnId", value.turnRef().turnId());
        fields.put("releaseRef", value.releaseRef());
        fields.put("deploymentDigest", value.deploymentDigest());
        fields.put("requestFrameRef", value.requestFrameRef());
        fields.put("runId", value.runId());
        fields.put("effectId", value.effectId());
        fields.put("stepDigest", value.stepDigest());
        fields.put("runtimeGeneration", Long.toString(value.runtimeGeneration()));
        fields.put("runtimeCapabilityDigest", value.runtimeCapabilityDigest());
        fields.put("stepEvidenceDigest", value.stepEvidenceDigest());
        fields.put("attestationRef", value.runtime().attestation().digest());
        fields.put("compatibilityRef", value.runtime().compatibility().digest());
        fields.put("descriptorRef", value.runtime().descriptor().digest());
        fields.put("invocationRef", value.invocation().digest());
        value.configurationRef().ifPresent(ref -> fields.put("configurationRef", ref));
        byte[] bytes = PostgresSessionMaterials.canonical(fields);
        if (bytes.length > MAX_BYTES) {
            throw failure();
        }
        return bytes;
    }

    /**
     * Reads the original winning receipt and exact CAS association; works after the Turn has terminated/released.
     */
    static Retained read(Connection c, String executionScope, SessionContractSettings settings, String requestFrameRef,
            String effectId, String observationRef, DurableAgentProcessActions.Observation original) throws SQLException {
        return read(c, executionScope, settings, requestFrameRef, effectId, observationRef, original, (schema, bytes) -> {});
    }

    static Retained read(Connection c, String executionScope, SessionContractSettings settings, String requestFrameRef,
            String effectId, String observationRef, DurableAgentProcessActions.Observation original,
            BiConsumer<String, byte[]> blocks) throws SQLException {
        Objects.requireNonNull(original);
        requestFrameRef = WireScalars.digest(requestFrameRef, "requestFrameRef");
        observationRef = WireScalars.digest(observationRef, "observationRef");
        if (original.materializationRuntimeRef() == null || original.frame().currentStep().isEmpty()) {
            throw failure();
        }
        try (var s = c.prepareStatement(
                "SELECT request_digest,result_digest FROM cfa_durable_receipt "
                + "WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize'")) {
            s.setString(1, settings.storageNamespaceRef());
            s.setString(2, original.frame().agentRunId());
            s.setString(3, effectId);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw failure();
                }
                same(requestFrameRef, "sha256:" + r.getString(1));
                same(observationRef, "sha256:" + r.getString(2));
                if (r.next()) {
                    throw failure();
                }
            }
        }
        // Resolve the original admitted configuration, never the Session's current head.
        Optional<SessionConfiguration> configuration =
                PostgresSessionConfigurations.verifyRun(c, settings, executionScope, original.frame());
        String ref = WireScalars.digest(original.materializationRuntimeRef(), "materializationRuntimeRef");
        byte[] bytes = PostgresSessionMaterials.read(c, settings, ref, SCHEMA);
        Map<String, String> fields = parse(bytes, ref);
        same(SCHEMA, fields.get("schema"));
        same(configuration.map(SessionConfiguration::digest), Optional.ofNullable(fields.get("configurationRef")));
        blocks.accept(SCHEMA, bytes);
        TurnRef turn = TurnRef.of(SessionRef.of(fields.get("scope"), fields.get("sessionId")), fields.get("turnId"));
        if (configuration.isPresent()) {
            SessionConfiguration adopted = configuration.orElseThrow();
            same(turn.sessionRef(), adopted.sessionRef());
            sameBytes(adopted.bytes(), readMaterial(c, settings, turn, adopted.digest(), SessionConfiguration.SCHEMA,
                    blocks));
        }
        RuntimeAttestation attestation = RuntimeAttestation.read(readMaterial(c, settings, turn,
                        fields.get("attestationRef"), RuntimeAttestation.SCHEMA, blocks), fields.get("attestationRef"));
        RuntimeCompatibility compatibility = RuntimeCompatibility.read(readMaterial(c, settings, turn,
                        fields.get("compatibilityRef"), RuntimeCompatibility.SCHEMA, blocks),
                fields.get("compatibilityRef"));
        RuntimeDescriptor descriptor = RuntimeDescriptor.read(readMaterial(c, settings, turn,
                        fields.get("descriptorRef"), RuntimeDescriptor.SCHEMA, blocks), fields.get("descriptorRef"));
        InvocationAuthority invocation = InvocationAuthority.read(readMaterial(c, settings, turn,
                        fields.get("invocationRef"), InvocationAuthority.SCHEMA, blocks), fields.get("invocationRef"));
        ReleaseManifest release = PostgresReleaseMaterials.readTurn(c, settings, turn, fields.get("releaseRef"));
        blocks.accept(release.schema(), release.bytes());
        requireRoot(c, settings, turn, ref, SCHEMA);
        Retained value = new Retained(turn, fields.get("releaseRef"), fields.get("deploymentDigest"),
                fields.get("requestFrameRef"), fields.get("runId"), fields.get("effectId"), fields.get("stepDigest"),
                WireScalars.parsePositiveCount(fields.get("runtimeGeneration"), "runtimeGeneration"),
                fields.get("runtimeCapabilityDigest"), fields.get("stepEvidenceDigest"),
                new ManagedRefundHost.RuntimeEvidence(attestation, compatibility, descriptor), invocation,
                configuration.map(SessionConfiguration::digest));
        verify(value, requestFrameRef, effectId, original, release);
        // Historical runtime evidence joins the original CREATE registration, never a current Host.
        PostgresSessionBindings.Retained session =
                PostgresSessionBindings.readRetained(c, settings, executionScope, turn.sessionRef());
        same(session.definitionDigest(), value.deploymentDigest());
        same(session.registration().releaseRef(), value.releaseRef());
        byte[] registrationBytes =
                readMaterial(c, settings, turn, session.registration().digest(), session.registration().schema(), blocks);
        sameBytes(session.registration().bytes(), registrationBytes);
        byte[] requirementBytes =
                readMaterial(c, settings, turn, session.requirement().digest(), ExecutionRequirement.SCHEMA, blocks);
        sameBytes(session.requirement().bytes(), requirementBytes);
        verifyInput(c, settings, value, original, blocks);
        verifyBlobs(c, settings, turn, release, value.runtime(), blocks);
        sameBytes(bytes, encode(value));
        // The original immutable source owns this binding. Do not require the Run still to be active.
        try (var s = c.prepareStatement(
                "SELECT t.session_id,t.turn_id,t.definition_id,t.release_ref,h.command_scope_ref,"
                + "d.transaction_domain_ref,a.session_id,a.turn_id,a.submit_command_id,t.submit_command_id "
                + "FROM cfa_durable_submission t JOIN cfa_durable_session_head h ON h.scope_id=t.scope_id AND h.session_id=t.session_id "
                + "JOIN cfa_durable_application_domain d ON d.scope_id=t.scope_id "
                + "JOIN cfa_durable_admission a ON a.scope_id=t.scope_id AND a.run_id=t.run_id "
                + "WHERE t.scope_id=? AND t.run_id=?::uuid")) {
            s.setString(1, executionScope);
            s.setString(2, value.runId());
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw failure();
                }
                same(turn.sessionRef().sessionId(), r.getString(1));
                same(turn.turnId(), r.getString(2));
                same(value.deploymentDigest(), r.getString(3));
                same(value.releaseRef(), "sha256:" + r.getString(4));
                same(turn.sessionRef().scope(), r.getString(5));
                same(value.invocation().occurrenceRef().runRef().transactionDomainRef(), r.getString(6));
                same(r.getString(1), r.getString(7));
                same(r.getString(2), r.getString(8));
                same(r.getString(9), r.getString(10));
                if (r.next()) {
                    throw failure();
                }
            }
        }
        return value;
    }

    static void verify(Retained value, String requestFrameRef, String effectId,
            DurableAgentProcessActions.Observation original, ReleaseManifest release) {
        same(value.requestFrameRef(), requestFrameRef);
        same(value.effectId(), effectId);
        same(value.runId(), original.frame().agentRunId());
        same(value.deploymentDigest(), original.frame().bindingDigest());
        if (original.frame().invocationHistory() == null) {
            throw failure();
        }
        same(value.turnRef().sessionRef().sessionId(), original.frame().invocationHistory().sessionId());
        DurableStepEvidence step = DurableStepEvidence.decode(original.frame().currentStep());
        same(value.stepDigest(), step.stepDigest());
        same(value.runtimeGeneration(), step.runtimeGeneration());
        same(value.runtimeCapabilityDigest(), step.runtimeCapabilityDigest());
        same(value.stepEvidenceDigest(), stepEvidenceDigest(step));
        same(value.releaseRef(), release.digest());
        MaterialJoins.release(release);
        var runtime = value.runtime();
        MaterialJoins.runtime(runtime.attestation(), runtime.compatibility(), runtime.descriptor(), release);
        Instant begin = value.invocation().observedBeginInvocationAcceptedAt();
        if (runtime.attestation().observedAt().isAfter(begin) || begin.isAfter(original.observedAt())) {
            throw failure();
        }
    }

    static String stepEvidenceDigest(DurableStepEvidence step) {
        var json = JsonMapper
            .builder()
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();
        // Normalize the native portable tree exactly as it will be decoded after persistence.
        byte[] bytes = json.writeValueAsBytes(json.readTree(json.writeValueAsBytes(step.encode())));
        return "sha256:" + EvidenceDigests.sha256(bytes);
    }

    private static void verifyInput(Connection c, SessionContractSettings settings, Retained value,
            DurableAgentProcessActions.Observation original, BiConsumer<String, byte[]> blocks) {
        var documents = new EvidenceDocuments(
                new DurableEvidenceStore() {
                    public byte[] get(String ref) {
                        try {
                            return readMaterial(c, settings, value.turnRef(), "sha256:" + ref,
                                    "cfa.runtime-evidence-block/1", blocks);
                        } catch (SQLException unavailable) {
                            throw failure();
                        }
                    }

                    public void put(String ref, byte[] bytes) {
                        throw failure();
                    }

                    public Optional<String> receipt(String run, String effect, String op, String request) {
                        throw failure();
                    }

                    public void confirm(String run, String effect, String op, String request, String result) {
                        throw failure();
                    }
                });
        var input = documents.read(value.requestFrameRef().substring(7),
                DurableAgentFrame.class);
        same(input.agentRunId(), value.runId());
        same(input.bindingDigest(), value.deploymentDigest());
        if (!input.currentStep().isEmpty() || input.done()) {
            throw failure();
        }
        same(input.invocationHistory(), original.frame().invocationHistory());
        same(input.acceptedAt(), original.frame().acceptedAt());
        same(input.deadline(), original.frame().deadline());
        if (value.configurationRef().isPresent()) {
            same(SessionConfigurationCodec.limits(AgentRunLimitsCodec.decode(input.runLimits())),
                    SessionConfigurationCodec.limits(AgentRunLimitsCodec.decode(original.frame().runLimits())));
        }
    }

    static Map<String, String> parse(byte[] bytes, String expectedRef) {
        same("sha256:" + EvidenceDigests.sha256(bytes), WireScalars.digest(expectedRef, "runtimeRef"));
        var root = StrictJsonReader.read(bytes, MAX_BYTES).root();
        var fields = root.members().keySet();
        if (!fields.containsAll(FIELDS)
                || fields.size() != FIELDS.size() + (fields.contains("configurationRef") ? 1 : 0)) {
            throw failure();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (var entry : root.members().entrySet()) {
            if (!(entry.getValue() instanceof RawJsonValue.StringValue value)) {
                throw failure();
            }
            result.put(entry.getKey(), value.value());
        }
        same(SCHEMA, result.get("schema"));
        if (result.containsKey("configurationRef")) {
            WireScalars.digest(result.get("configurationRef"), "configurationRef");
        }
        sameBytes(bytes, PostgresSessionMaterials.canonical(result));
        return Map.copyOf(result);
    }

    private static byte[] readMaterial(Connection c, SessionContractSettings settings, TurnRef owner, String ref,
            String schema, BiConsumer<String, byte[]> blocks) throws SQLException {
        requireRoot(c, settings, owner, ref, schema);
        byte[] bytes = PostgresSessionMaterials.read(c, settings, ref, schema);
        blocks.accept(schema, bytes);
        return bytes;
    }

    private static void verifyBlobs(Connection c, SessionContractSettings settings, TurnRef owner,
            ReleaseManifest release, ManagedRefundHost.RuntimeEvidence runtime,
            BiConsumer<String, byte[]> blocks) throws SQLException {
        Map<String, Long> expected = new LinkedHashMap<>();
        List<Blob> blobs = new ArrayList<>(SessionBindingResolver.Prepared.requiredBlobs(
                release));
        blobs.addAll(MaterialClosure.blobs(runtime.compatibility()));
        blobs.add(runtime.descriptor().environment().content());
        for (Blob blob : blobs) {
            Long prior = expected.putIfAbsent(blob.digest(), blob.byteLength());
            if (prior != null && prior.longValue() != blob.byteLength()) {
                throw failure();
            }
            if (expected.size() > 2048) {
                throw failure();
            }
        }
        long total = 0;
        for (var blob : expected.entrySet()) {
            byte[] bytes = readMaterial(c, settings, owner, blob.getKey(), "opaque-bytes/v1", blocks);
            total = Math.addExact(total, bytes.length);
            if (bytes.length != blob.getValue() || total > 64L * 1024 * 1024) {
                throw failure();
            }
        }
    }

    private static void requireRoot(Connection c, SessionContractSettings settings, TurnRef owner, String ref,
            String schema) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT 1 FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='TURN' "
                + "AND owner_id=? AND tenant=? AND digest=? AND schema_id=?")) {
            s.setString(1, owner.sessionRef().scope());
            s.setString(2, owner.turnId());
            s.setString(3, settings.storageNamespaceRef());
            s.setString(4, WireScalars.digest(ref, "materialRef").substring(7));
            s.setString(5, schema);
            try (var r = s.executeQuery()) {
                if (!r.next() || r.next()) {
                    throw failure();
                }
            }
        }
    }

    private static String bare(String ref) {
        return EvidenceDigests.require(ref);
    }

    private static void same(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw failure();
        }
    }

    private static void sameBytes(byte[] expected, byte[] actual) {
        if (!Arrays.equals(expected, actual)) {
            throw failure();
        }
    }

    private static IllegalStateException failure() {
        return new IllegalStateException("Original materialization runtime evidence unavailable or inconsistent");
    }
}
