package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * Original READ disclosure provenance retained in the existing CAS, without execution or delivery authority.
 */
final class PostgresReadDisclosures {
    static final String SCHEMA = "cfa.read-disclosure/1";
    static final int MAX_BYTES = 16_384;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> FIELDS = Set.of("schema", "operationId", "source", "binding");
    private static final Set<String> SOURCE_FIELDS = Set.of("turnRef", "submitCommandRef", "runId", "deploymentDigest",
            "releaseRef", "profileRef", "sessionCreatedAt", "acceptedAt", "boundAt", "sourceVisibilityRevision",
            "committedHistoryHead", "originalFrameRef", "materializationEffectId", "materializationObservationRef",
            "providerTurn", "stepDigest", "sourceToolCallId", "toolName", "sourceCallDigest", "sourceInputDigest",
            "sourceInputLength");
    private static final Set<String> BINDING_FIELDS = Set.of("kind", "turnRef", "releaseRef", "toolBindingId",
            "resourceSlot", "resourceContractRef", "credentialSlot", "sessionBindingRef", "resourceBindingId", "target");
    private final String domain;
    private final SessionContractSettings settings;
    private final DurableAgentDeploymentSource deployments;
    private final SessionClosure sessionClosure;

    PostgresReadDisclosures(String domain, SessionContractSettings settings, DurableAgentDeploymentSource deployments) {
        this(domain, settings, deployments, null);
    }

    PostgresReadDisclosures(String domain, SessionContractSettings settings, DurableAgentDeploymentSource deployments,
            SessionClosure sessionClosure) {
        this.domain = domain;
        this.settings = settings;
        this.deployments = deployments;
        this.sessionClosure = sessionClosure;
    }

    ReadDisclosureSource source(Connection c, TurnRef expectedTurn, DurableAgentFrame frame, String frameRef,
            String materializationEffect, String materializationRef, DurableStepEvidence full, DurableToolBinding actual,
            ToolCall call) throws SQLException {
        return source(c, expectedTurn, frame, frameRef, materializationEffect, materializationRef, full, actual, call,
                sourceSession(c, expectedTurn));
    }

    ReadDisclosureSource source(Connection c, TurnRef expectedTurn, DurableAgentFrame frame, String frameRef,
            String materializationEffect, String materializationRef, DurableStepEvidence full, DurableToolBinding actual,
            ToolCall call, SourceSession sourceSession) throws SQLException {
        Row head = row(c,
                "SELECT h.*,d.transaction_domain_ref FROM cfa_durable_session_head h "
                + "JOIN cfa_durable_application_domain d USING(scope_id) WHERE h.scope_id=? AND h.session_id=?", domain,
                expectedTurn.sessionRef().sessionId());
        sourceSession.observe(c, expectedTurn, head.fields());
        Row turn = row(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?", domain,
                expectedTurn.sessionRef().sessionId(), expectedTurn.turnId());
        Row admission = row(c, "SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=?::uuid", domain,
                frame.agentRunId());
        for (String field :
                List.of("request_id", "session_id", "turn_id", "submit_command_id", "release_ref", "input_digest",
                        "run_id")) {
            same(admission.text(field), turn.text(field));
        }
        same(admission.bytes("canonical_intent"), turn.bytes("canonical_intent"));
        same(admission.instant("bound_at"), turn.instant("bound_at"));
        same(admission.number("bound_revision"), turn.number("bound_revision"));
        same(admission.number("input_position"), turn.number("input_position"));
        same(admission.number("history_head"), turn.number("applied_history_head"));
        same(frame.agentRunId(), turn.text("run_id"));
        same(frame.bindingDigest(), turn.text("definition_id"));
        same(frame.bindingDigest(), head.text("definition_digest"));
        same(head.text("release_ref"), turn.text("release_ref"));
        same(head.text("command_scope_ref"), expectedTurn.sessionRef().scope());
        same(frame.invocationHistory().sessionId(), expectedTurn.sessionRef().sessionId());
        same(frame.invocationHistory().snapshotHead(), turn.number("applied_history_head"));
        same(Instant.parse(frame.acceptedAt()), turn.instant("accepted_at"));
        same(sha(turn.bytes("input_bytes")), turn.text("input_digest"));
        same((long) turn.bytes("input_bytes").length, turn.number("input_byte_length"));
        requireCall(frame, call);
        CommandRef commandRef = CommandRef.of(expectedTurn.sessionRef().scope(), turn.text("submit_command_id"));
        Row command = row(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?", domain,
                commandRef.commandId());
        same(command.text("kind"), "SUBMIT");
        same(command.text("scope_ref"), expectedTurn.sessionRef().scope());
        same(command.text("owner_session_id"), expectedTurn.sessionRef().sessionId());
        same(command.text("target_turn_id"), expectedTurn.turnId());
        same(command.text("profile_ref"), head.text("profile_ref"));
        same(command.text("trusted_context_ref"), head.text("owner_binding_ref"));
        same(command.instant("accepted_at"), turn.instant("accepted_at"));
        same(sha(command.bytes("intent_bytes")), command.text("intent_digest"));
        same(sha(command.bytes("receipt_bytes")), command.text("receipt_digest"));
        CommandReceipt receipt = CommandReceiptReader.read(command.bytes("receipt_bytes"));
        same(receipt.commandRef(), commandRef);
        same(receipt.kind(), CommandReceipt.Kind.SUBMIT);
        if (!(receipt.result() instanceof CommandReceipt.TurnAccepted accepted)) {
            throw failure();
        }
        same(accepted.turnRef(), expectedTurn);
        same(receipt.acceptedAt(), command.instant("accepted_at"));
        same(receipt.admittedRevision(), command.number("admitted_revision"));
        same(receipt.intentFingerprint().version(), command.text("intent_schema"));
        same(receipt.intentFingerprint().digest(), "sha256:" + command.text("intent_digest"));
        same(receipt.effectiveProfile().digest(), "sha256:" + head.text("profile_ref"));
        if (!(receipt.effectiveProfile().value().execution() instanceof EffectiveProfile.PgExecution execution)) {
            throw failure();
        }
        same(execution.transactionDomainRef(), head.text("transaction_domain_ref"));
        Optional<SessionBinding> binding = Optional.empty();
        Optional<ExecutionRegistration> registration = Optional.empty();
        boolean approval =
                receipt.effectiveProfile().value().execution().actions().contains(EffectiveProfile.Action.RESPOND);
        boolean registered = head.fields().get("execution_registration_ref") != null
                || head.fields().get("execution_requirement_ref") != null
                || head.fields().get("session_binding_ref") != null;
        if (registered || approval) {
            var retained = sourceSession.retained(c, expectedTurn, head.fields());
            same(retained.definitionDigest(), frame.bindingDigest());
            binding = Optional.of(retained.binding());
            registration = Optional.of(retained.registration());
        }
        if (approval) {
            Row nativeReceipt = row(c,
                    "SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? "
                    + "AND effect_id=? AND operation='materialize'", settings.storageNamespaceRef(), frame.agentRunId(),
                    materializationEffect);
            same(nativeReceipt.text("result_digest"), bare(materializationRef));
            var original = documents(c, sourceSession.closure).read(bare(materializationRef), DurableAgentProcessActions.Observation.class);
            var runtime = PostgresMaterializationRuntime.read(c, domain, settings,
                    "sha256:" + nativeReceipt.text("request_digest"), materializationEffect, materializationRef,
                    original);
            same(runtime.turnRef(), expectedTurn);
            same(runtime.releaseRef(), "sha256:" + head.text("release_ref"));
        }
        return new ReadDisclosureSource(expectedTurn, commandRef, frame.agentRunId(), frame.bindingDigest(),
                "sha256:" + turn.text("release_ref"), receipt.effectiveProfile(), head.instant("created_at"),
                command.instant("accepted_at"), turn.instant("bound_at"), command.number("accepted_visibility_revision"),
                turn.number("applied_history_head"), frameRef, materializationEffect, materializationRef, full, actual,
                call, binding, registration);
    }

    SessionClosure sessionClosure(Connection c, SessionRef session) {
        return new SessionClosure(c, session,
                () -> PostgresSessionBindings.readRetained(c, settings, domain, session));
    }

    SourceSession sourceSession(Connection c, TurnRef turn) {
        return new SourceSession(c, turn, sessionClosure != null ? sessionClosure : sessionClosure(c, turn.sessionRef()));
    }

    ReadEvidenceCache readCache(Connection c, SessionRef session) {
        if (sessionClosure == null) return null;
        sessionClosure.requireScope(c, session);
        return sessionClosure.cache;
    }

    void verifyCachedSource(Connection c, TurnRef turn) throws SQLException {
        if (sessionClosure == null) throw failure();
        sessionClosure.requireScope(c, turn.sessionRef());
        Row head = row(c, "SELECT h.*,d.transaction_domain_ref FROM cfa_durable_session_head h "
                + "JOIN cfa_durable_application_domain d USING(scope_id) WHERE h.scope_id=? AND h.session_id=?",
                domain, turn.sessionRef().sessionId());
        sessionClosure.observe(c, turn.sessionRef(), head.fields());
    }

    boolean retainablePublication(Connection c, TurnRef turn, ReleaseManifest release) throws SQLException {
        if (sessionClosure == null) return false;
        sessionClosure.requireScope(c, turn.sessionRef());
        if (sessionClosure.publication == null) {
            // A supplied internal reader has the same fully-verified source contract as read().
            verifyCachedSource(c, turn);
            byte[] bytes = release.bytes();
            String ref = "sha256:" + EvidenceDigests.sha256(bytes);
            same(ref, "sha256:" + sessionClosure.identity.get(SessionClosure.IDENTITY_FIELDS.indexOf("release_ref")));
            if (sessionClosure.cache.pin(new CommonKey("publication"), release, bytes.length * 8L + 2048L)) {
                sessionClosure.publication = release;
                sessionClosure.publicationRef = ref;
            }
        }
        return sessionClosure.publication == release && sessionClosure.retainedFits;
    }

    /** Exact-Turn child; neither this view nor its closure carries disclosure permission. */
    static final class SourceSession {
        static final List<String> IDENTITY_FIELDS = SessionClosure.IDENTITY_FIELDS;
        private final Connection connection;
        private final TurnRef turn;
        private final SessionClosure closure;

        SourceSession(Connection connection, TurnRef turn, OriginalSession original) {
            this(connection, turn, new SessionClosure(connection, turn.sessionRef(), original));
        }

        SourceSession(Connection connection, TurnRef turn, SessionClosure closure) {
            this.connection = Objects.requireNonNull(connection);
            this.turn = Objects.requireNonNull(turn);
            this.closure = Objects.requireNonNull(closure);
            closure.requireScope(connection, turn.sessionRef());
        }

        ReadEvidenceCache readCache(Connection connection, TurnRef turn) {
            if (connection != this.connection || !this.turn.equals(turn)) throw failure();
            closure.requireScope(connection, turn.sessionRef());
            return closure.cache;
        }

        byte[] material(Connection connection, TurnRef turn, SessionContractSettings settings,
                String ref, String schema) throws SQLException {
            readCache(connection, turn);
            return cachedMaterial(connection, settings, ref, schema, closure.cache);
        }

        void observe(Connection connection, TurnRef turn, Map<String, Object> head) {
            if (connection != this.connection || !this.turn.equals(turn)) throw failure();
            closure.observe(connection, turn.sessionRef(), head);
        }

        PostgresSessionBindings.Retained retained(Connection connection, TurnRef turn, Map<String, Object> head)
                throws SQLException {
            if (connection != this.connection || !this.turn.equals(turn)) throw failure();
            return closure.retained(connection, turn.sessionRef(), head);
        }
    }

    /** One authorized Session read's original closure, or one standalone worker Scan's closure. */
    static final class SessionClosure {
        static final List<String> IDENTITY_FIELDS = List.of("scope_id", "session_id", "command_scope_ref",
                "owner_binding_ref", "definition_digest", "release_ref", "profile_ref", "session_binding_ref",
                "execution_registration_ref", "execution_requirement_ref", "creation_policy_ref",
                "parent_scope_ref", "create_command_id", "created_at", "transaction_domain_ref");
        private final Connection connection;
        private final SessionRef session;
        private final OriginalSession original;
        private List<Object> identity;
        private PostgresSessionBindings.Retained retained;
        private final ReadEvidenceCache cache = new ReadEvidenceCache();
        private ReleaseManifest publication;
        private String publicationRef;
        private boolean retainedFits = true;

        SessionClosure(Connection connection, SessionRef session, OriginalSession original) {
            this.connection = Objects.requireNonNull(connection);
            this.session = Objects.requireNonNull(session);
            this.original = Objects.requireNonNull(original);
        }

        private void requireScope(Connection connection, SessionRef session) {
            if (connection != this.connection || !this.session.equals(session)) throw failure();
        }

        private PostgresSessionBindings.Retained retained(Connection connection, SessionRef session,
                Map<String, Object> head) throws SQLException {
            observe(connection, session, head);
            if (retained != null) return retained;
            PostgresSessionBindings.Retained loaded = Objects.requireNonNull(original.read());
            same(loaded.binding().sessionRef(), session);
            long encoded = (long) loaded.binding().bytes().length + loaded.registration().bytes().length
                    + loaded.requirement().bytes().length + loaded.definitionDigest().length() * 2L;
            retainedFits = cache.pin(new CommonKey("retained"), loaded, Math.addExact(2048L, encoded * 8L));
            if (retainedFits) retained = loaded;
            return loaded;
        }

        private void observe(Connection connection, SessionRef session, Map<String, Object> head) {
            requireScope(connection, session);
            List<Object> observed = IDENTITY_FIELDS.stream().map(field -> {
                if (!head.containsKey(field)) throw failure();
                Object value = head.get(field);
                return value instanceof Timestamp timestamp ? timestamp.toInstant() : value;
            }).toList();
            if (identity != null) same(identity, observed);
            else identity = observed;
        }
    }

    private record CommonKey(String kind) {}
    private record MaterialKey(String namespace, Object protectionIdentity, String ref, String schema) {}

    private static byte[] cachedMaterial(Connection c, SessionContractSettings settings, String ref, String schema,
            ReadEvidenceCache cache) throws SQLException {
        if (cache == null) return PostgresSessionMaterials.read(c, settings, ref, schema);
        MaterialKey key = new MaterialKey(settings.storageNamespaceRef(),
                settings.materialProtection().map(MaterialProtection::identity).orElse(null), ref, schema);
        byte[] saved = (byte[]) cache.get(key);
        if (saved != null) return saved.clone();
        byte[] bytes = PostgresSessionMaterials.read(c, settings, ref, schema);
        cache.remember(key, bytes.clone(), bytes.length + 512L + 2L * (ref.length() + schema.length()));
        return bytes;
    }

    private ReleaseManifest publication(Connection c, TurnRef turn, String ref) throws SQLException {
        if (sessionClosure == null) return PostgresReleaseMaterials.readTurn(c, settings, turn, ref);
        sessionClosure.requireScope(c, sessionClosure.session);
        if (sessionClosure.identity == null) throw failure();
        same(ref, "sha256:" + sessionClosure.identity.get(SessionClosure.IDENTITY_FIELDS.indexOf("release_ref")));
        if (sessionClosure.publication != null) {
            same(ref, sessionClosure.publicationRef);
            return sessionClosure.publication;
        }
        ReleaseManifest parsed = PostgresReleaseMaterials.readTurn(c, settings, turn, ref);
        byte[] bytes = parsed.bytes();
        if (sessionClosure.cache.pin(new CommonKey("publication"), parsed, bytes.length * 8L + 2048L)) {
            sessionClosure.publication = parsed;
            sessionClosure.publicationRef = ref;
        }
        return parsed;
    }

    @FunctionalInterface
    interface OriginalSession {
        PostgresSessionBindings.Retained read() throws SQLException;
    }

    String retain(Connection c, String operationId, ReadDisclosureSource source, ReadDisclosureBinding binding)
            throws SQLException {
        CanonicalMaterial release = binding.release().value();
        verify(source, binding, release.digest());
        verifyTargetContract(c, binding);
        retainMaterial(c, source.turnRef(), binding.release().schema(), release);
        if (binding.sessionBinding().isPresent()) {
            retainMaterial(c, source.turnRef(), binding.sessionBinding().orElseThrow());
        }
        if (source.executionRegistration().isPresent()) {
            ExecutionRegistration original = source.executionRegistration().orElseThrow();
            PostgresSessionMaterials.retain(c, settings, source.turnRef().sessionRef().scope(), "TURN",
                    source.turnRef().turnId(), original.schema(), original.bytes());
        }
        byte[] bytes = encode(operationId, source, binding, release.digest());
        return PostgresSessionMaterials.retain(c, settings, source.turnRef().sessionRef().scope(), "TURN",
                source.turnRef().turnId(), SCHEMA, bytes);
    }

    Optional<String> reference(Connection c, List<String> sourceRefs) throws SQLException {
        String[] digests =
                sourceRefs
            .stream()
            .map(ref -> WireScalars.digest(ref, "sourceRef").substring(7))
            .toArray(String[]::new);
        try (var s = c.prepareStatement(
                "SELECT DISTINCT digest FROM cfa_durable_material_root WHERE tenant=? AND schema_id=? AND digest::text=ANY(?)")) {
            bind(s, settings.storageNamespaceRef(), SCHEMA, c.createArrayOf("text", digests));
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                String result = "sha256:" + r.getString(1);
                if (r.next()) {
                    throw failure();
                }
                return Optional.of(result);
            }
        }
    }

    Optional<ReadDisclosureBinding> read(Connection c, String operationId, List<String> sourceRefs) throws SQLException {
        Optional<String> ref = reference(c, sourceRefs);
        if (ref.isEmpty()) {
            return Optional.empty();
        }
        byte[] bytes = PostgresSessionMaterials.read(c, settings, ref.orElseThrow(), SCHEMA);
        Map<String, Object> root = parse(bytes, ref.orElseThrow());
        same(string(root, "operationId"), operationId);
        Map<String, Object> original = object(root.get("source"), SOURCE_FIELDS);
        TurnRef turn = turn(original.get("turnRef"));
        String frameRef = string(original, "originalFrameRef");
        String materializationRef = string(original, "materializationObservationRef");
        EvidenceDocuments docs = documents(c);
        DurableAgentFrame frame = docs.read(bare(frameRef), DurableAgentFrame.class);
        var materialization = docs.read(bare(materializationRef), DurableAgentProcessActions.Observation.class);
        same(frame.agentRunId(), materialization.frame().agentRunId());
        same(frame.bindingDigest(), materialization.frame().bindingDigest());
        DurableStepEvidence full = DurableStepEvidence.decode(materialization.frame().currentStep());
        same(full.compactAfterProvider(), DurableStepEvidence.decode(frame.currentStep()));
        Row receipt = row(c,
                "SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? "
                + "AND effect_id=? AND operation='materialize'", settings.storageNamespaceRef(), frame.agentRunId(),
                string(original, "materializationEffectId"));
        same(receipt.text("result_digest"), bare(materializationRef));
        ToolCall call = originalCall(frame, string(original, "sourceToolCallId"));
        var deployment = deployments
            .resolve(new DurableAgentBindingDigest(frame.bindingDigest()))
            .orElseThrow(() -> new SessionAuthorityException(SessionAuthorityException.Reason.RELEASE_UNAVAILABLE));
        var actual = full.findTool(call.toolName()).orElseThrow(PostgresReadDisclosures::failure).resolve(deployment);
        ReadDisclosureSource source = source(c, turn, frame, frameRef, string(original, "materializationEffectId"),
                materializationRef, full, actual, call);
        verifySource(original, operationId, source);
        Map<String, Object> fields = object(root.get("binding"), BINDING_FIELDS);
        String releaseRef = string(fields, "releaseRef");
        ReleaseManifest release = publication(c, turn, releaseRef);
        ReadDisclosureBinding.Kind kind = ReadDisclosureBinding.Kind.valueOf(string(fields, "kind"));
        Optional<SessionBinding> session = Optional.empty();
        Optional<String> resource = Optional.empty();
        Optional<TargetResource> target = Optional.empty();
        if (kind == ReadDisclosureBinding.Kind.TARGET_RESOURCE) {
            String sessionRef = string(fields, "sessionBindingRef");
            // The original Retained closure already checked these exact canonical bytes and identity.
            SessionBinding originalSession = source.sessionBinding().orElseThrow(PostgresReadDisclosures::failure);
            same(originalSession.digest(), sessionRef);
            session = Optional.of(originalSession);
            resource = Optional.of(string(fields, "resourceBindingId"));
            target = Optional.of(TargetResource.read(canonical(fields.get("target"))));
        } else {
            same(fields.get("sessionBindingRef"), "");
            same(fields.get("resourceBindingId"), "");
            same(fields.get("target"), Map.of());
        }
        ReadDisclosureBinding binding = new ReadDisclosureBinding(kind, turn(fields.get("turnRef")), release,
                string(fields, "toolBindingId"), string(fields, "resourceSlot"), string(fields, "resourceContractRef"),
                string(fields, "credentialSlot"), session, resource, target);
        // The original bytes and this ref were validated together by ReleaseManifest.read above.
        verify(source, binding, releaseRef);
        verifyTargetContract(c, binding);
        same(bytes, encode(operationId, source, binding, releaseRef));
        return Optional.of(binding);
    }

    static byte[] encode(String operationId, ReadDisclosureSource source, ReadDisclosureBinding binding) {
        return encode(operationId, source, binding, binding.releaseRef());
    }

    private static byte[] encode(String operationId, ReadDisclosureSource source, ReadDisclosureBinding binding,
            String verifiedReleaseRef) {
        verify(source, binding, verifiedReleaseRef);
        same(readOperationId(source.runId(), source.fullStep(), source.sourceCall()), operationId);
        byte[] bytes = canonical(Map.of("schema", SCHEMA, "operationId", operationId, "source", sourceFields(source),
                "binding", bindingFields(binding, verifiedReleaseRef)));
        if (bytes.length > MAX_BYTES) {
            throw failure();
        }
        return bytes;
    }

    static Map<String, Object> parse(byte[] bytes, String digest) {
        if (bytes.length < 1 || bytes.length > MAX_BYTES || !digest.equals("sha256:" + sha(bytes))) {
            throw failure();
        }
        StrictJsonReader.read(bytes, MAX_BYTES);
        Map<String, Object> root = object(JSON.readValue(bytes, Map.class), FIELDS);
        same(root.get("schema"), SCHEMA);
        same(bytes, canonical(root));
        object(root.get("source"), SOURCE_FIELDS);
        object(root.get("binding"), BINDING_FIELDS);
        return root;
    }

    static void verify(ReadDisclosureSource source, ReadDisclosureBinding binding) {
        verify(source, binding, binding.releaseRef());
    }

    private static void verify(ReadDisclosureSource source, ReadDisclosureBinding binding, String verifiedReleaseRef) {
        same(binding.turnRef(), source.turnRef());
        same(verifiedReleaseRef, source.releaseRef());
        // Publication fixes declared tool keys to actual Tool names. A newly invented alias is not a grant.
        same(binding.toolBindingId(), source.actualBinding().toolName());
        if (binding.sessionBinding().isPresent()) {
            SessionBinding session = binding.sessionBinding().orElseThrow();
            same(session.digest(), source.sessionBinding().orElseThrow(PostgresReadDisclosures::failure).digest());
            same(session.effectiveProfileDigest(), source.profile().digest());
            if (!(source.sourceCall().input() instanceof ToolInput.Json)) {
                throw failure();
            }
            // The published schema selects the source contract, never the target kind. Online
            // resources (including an ORDER) are fixed by their original contract, not model fields.
            if (onlineResource(binding) == null) {
                RawJsonValue selector = StrictJsonReader
                        .read(source.sourceCall().input().raw().getBytes(StandardCharsets.UTF_8), 4096).root();
                if (!(selector instanceof RawJsonValue.ObjectValue object)
                        || !object.members().keySet().equals(Set.of("orderId"))
                        || !(object.members().get("orderId") instanceof RawJsonValue.StringValue order)) {
                    throw failure();
                }
                same("ORDER", binding.target().orElseThrow().kind());
                same(order.value(), binding.target().orElseThrow().resourceId());
            }
            if (session.boundAt().isBefore(source.sessionCreatedAt()) || session.boundAt().isAfter(source.boundAt())) {
                throw failure();
            }
        }
    }

    /**
     * The original CREATE closure has already checked the Session root for every contract blob.
     * Reuse those exact protected bytes, never a currently configured Host contract or target.
     */
    private void verifyTargetContract(Connection c, ReadDisclosureBinding binding) throws SQLException {
        ReadResourceContract contract = onlineResource(binding);
        if (contract == null) return;
        if (contract.contract().content().byteLength() > 65_536) throw failure();
        byte[] bytes = cachedMaterial(c, settings, contract.contract().content().digest(), "opaque-bytes/v1",
                sessionClosure == null ? null : sessionClosure.cache);
        verifyOnlineTarget(binding, bytes);
    }

    /** Exact fixed-target join, independent of current disclosure permission and Tool arguments. */
    static void verifyOnlineTarget(ReadDisclosureBinding binding, byte[] original) {
        ReadResourceContract contract = onlineResource(binding);
        if (contract == null || original.length < 1 || original.length > 65_536
                || original.length != contract.contract().content().byteLength()) throw failure();
        same(contract.contract().content().digest(), "sha256:" + sha(original));
        StrictJsonReader.read(original, 65_536);
        Map<String, Object> fields = object(JSON.readValue(original, Map.class),
                Set.of("kind", "target", "resourceId", "description", "disclosure", "adoption"));
        same(original, canonical(fields));
        same(string(fields, "kind"), "CURRENT_BOUND_ONLINE_RESOURCE");
        same(string(fields, "disclosure"), "CURRENT_EXACT_TARGET_RESOURCE");
        same(string(fields, "adoption"), "CURRENT_RESOURCE_ACCESS");
        string(fields, "description");
        same(string(fields, "resourceId"), binding.resourceSlot());
        same(contract.credentialSlot(), binding.credentialSlot());
        Map<String, Object> target = object(fields.get("target"),
                Set.of("kind", "authorityId", "accountId", "namespace", "resourceId", "credential"));
        TargetResource exact = binding.target().orElseThrow(PostgresReadDisclosures::failure);
        same(string(target, "kind"), exact.kind());
        same(string(target, "authorityId"), exact.targetAuthorityId());
        same(string(target, "accountId"), exact.accountId());
        same(string(target, "namespace"), exact.namespace());
        same(string(target, "resourceId"), exact.resourceId());
        ResourceBinding resource = binding.sessionBinding().orElseThrow(PostgresReadDisclosures::failure)
                .resourceBindings().get(binding.resourceBindingId().orElseThrow(PostgresReadDisclosures::failure));
        if (resource == null) throw failure();
        same(resource.audience(), exact.targetAuthorityId());
        Map<String, Object> credential = object(target.get("credential"), Set.of("authorityId", "logicalId"));
        same(string(credential, "authorityId"), resource.credentialRef().authorityId());
        same(string(credential, "logicalId"), resource.credentialRef().logicalId());
    }

    private static ReadResourceContract onlineResource(ReadDisclosureBinding binding) {
        if (binding.kind() != ReadDisclosureBinding.Kind.TARGET_RESOURCE) return null;
        ResourceContract value = binding.release().resourceContracts().get(binding.resourceSlot());
        return value instanceof ReadResourceContract read
                && ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA.equals(read.contract().schemaId()) ? read : null;
    }

    static void verifySource(Map<String, Object> retained, String operationId, ReadDisclosureSource actual) {
        same(sourceFields(actual), object(retained, SOURCE_FIELDS));
        same(readOperationId(actual.runId(), actual.fullStep(), actual.sourceCall()), operationId);
    }

    static Map<String, Object> sourceFields(ReadDisclosureSource source) {
        Map<String, Object> fields = new TreeMap<>();
        fields.put("turnRef", turnFields(source.turnRef()));
        fields.put("submitCommandRef",
                Map.of("scope", source.submitCommandRef().scope(), "commandId", source.submitCommandRef().commandId()));
        fields.put("runId", source.runId());
        fields.put("deploymentDigest", source.deploymentDigest());
        fields.put("releaseRef", source.releaseRef());
        fields.put("profileRef", source.profile().digest());
        fields.put("sessionCreatedAt", WireScalars.microInstant(source.sessionCreatedAt()));
        fields.put("acceptedAt", WireScalars.microInstant(source.acceptedAt()));
        fields.put("boundAt", WireScalars.microInstant(source.boundAt()));
        fields.put("sourceVisibilityRevision", Long.toString(source.sourceVisibilityRevision()));
        fields.put("committedHistoryHead", Long.toString(source.committedHistoryHead()));
        fields.put("originalFrameRef", source.originalFrameRef());
        fields.put("materializationEffectId", source.materializationEffectId());
        fields.put("materializationObservationRef", source.materializationObservationRef());
        fields.put("providerTurn", Integer.toString(source.fullStep().providerTurn()));
        fields.put("stepDigest", source.fullStep().stepDigest());
        fields.put("sourceToolCallId", source.sourceCall().id().value());
        fields.put("toolName", source.sourceCall().toolName());
        fields.put("sourceCallDigest", "sha256:" + sha(canonical(AgentObservationCodec.encodeToolCall(source.sourceCall()))));
        byte[] input = source.sourceCall().input().raw().getBytes(StandardCharsets.UTF_8);
        fields.put("sourceInputDigest", "sha256:" + sha(input));
        fields.put("sourceInputLength", Long.toString(input.length));
        return Map.copyOf(fields);
    }

    private static Map<String, Object> bindingFields(ReadDisclosureBinding binding, String verifiedReleaseRef) {
        Map<String, Object> result = new TreeMap<>();
        result.put("kind", binding.kind().name());
        result.put("turnRef", turnFields(binding.turnRef()));
        result.put("releaseRef", verifiedReleaseRef);
        result.put("toolBindingId", binding.toolBindingId());
        result.put("resourceSlot", binding.resourceSlot());
        result.put("resourceContractRef", binding.resourceContractRef());
        result.put("credentialSlot", binding.credentialSlot());
        result.put("sessionBindingRef", binding.sessionBinding().map(SessionBinding::digest).orElse(""));
        result.put("resourceBindingId", binding.resourceBindingId().orElse(""));
        result.put("target",
                binding
                    .target()
                    .map(t -> Map.of("targetAuthorityId", t.targetAuthorityId(), "tenantId", t.tenantId(),
                            "applicationId", t.applicationId(), "accountId", t.accountId(), "namespace", t.namespace(),
                            "kind", t.kind(), "resourceId", t.resourceId()))
                    .orElse(Map.of()));
        return Map.copyOf(result);
    }

    static String readOperationId(String run, DurableStepEvidence step, ToolCall call) {
        return "op_"
                + sha(
                        canonical(Map.of("kind", "READ", "run", run, "providerTurn",
                                Integer.toString(step.providerTurn()), "step", step.stepDigest(), "sourceToolCall",
                                call.id().value())));
    }

    private static void requireCall(DurableAgentFrame frame, ToolCall call) {
        same(AgentObservationCodec.encodeToolCall(originalCall(frame, call.id().value())),
                AgentObservationCodec.encodeToolCall(call));
    }

    private static ToolCall originalCall(DurableAgentFrame frame, String callId) {
        if (!frame.currentToolCall().isEmpty()) {
            ToolCall call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
            if (call.id().value().equals(callId)) {
                return call;
            }
        }
        var state =
                DurableAgentStateCodec.decode(frame.agentState(), AgentRunLimitsCodec.decode(frame.runLimits()));
        if (state.phase() != AgentLoopState.Phase.TOOLS_PENDING
                || state.messages().isEmpty()) {
            throw failure();
        }
        List<ToolCall> matches = state
            .messages()
            .get(state.messages().size() - 1)
            .toolCalls()
            .stream()
            .filter(c -> c.id().value().equals(callId))
            .toList();
        if (matches.size() != 1) {
            throw failure();
        }
        return matches.get(0);
    }

    private EvidenceDocuments documents(Connection c) {
        return documents(c, sessionClosure);
    }

    private EvidenceDocuments documents(Connection c, SessionClosure closure) {
        if (closure != null) closure.requireScope(c, closure.session);
        ReadEvidenceCache cache = closure == null ? null : closure.cache;
        return new EvidenceDocuments(new DurableEvidenceStore() {
            private long total;

            public byte[] get(String digest) {
                try {
                    byte[] bytes =
                            cachedMaterial(c, settings, "sha256:" + digest,
                                    "cfa.runtime-evidence-block/1", cache);
                    total += bytes.length;
                    if (total > 64L * 1024 * 1024) {
                        throw failure();
                    }
                    return bytes;
                } catch (SQLException e) {
                    throw new IllegalStateException("Read source unavailable", e);
                }
            }

            public void put(String digest, byte[] bytes) {
                throw failure();
            }

            public Optional<String> receipt(String r, String e, String o, String q) {
                throw failure();
            }

            public void confirm(String r, String e, String o, String q, String v) {
                throw failure();
            }
        }, cache);
    }

    private void retainMaterial(Connection c, TurnRef turn, Material material) throws SQLException {
        retainMaterial(c, turn, material.schema(), material.value());
    }

    private void retainMaterial(Connection c, TurnRef turn, String schema, CanonicalMaterial value) throws SQLException {
        same(PostgresSessionMaterials.retain(c, settings, turn.sessionRef().scope(), "TURN", turn.turnId(),
                        schema, value.bytes()), value.digest());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, Set<String> fields) {
        if (!(value instanceof Map<?, ?> map) || !map.keySet().equals(fields)) {
            throw failure();
        }
        return (Map<String, Object>) map;
    }

    private static String string(Map<String, Object> value, String key) {
        if (!(value.get(key) instanceof String text)) {
            throw failure();
        }
        return text;
    }

    private static Map<String, Object> turnFields(TurnRef turn) {
        return Map.of("sessionRef",
                Map.of("scope", turn.sessionRef().scope(), "sessionId", turn.sessionRef().sessionId()), "turnId",
                turn.turnId());
    }

    private static TurnRef turn(Object value) {
        var t = object(value, Set.of("sessionRef", "turnId"));
        var s = object(t.get("sessionRef"), Set.of("scope", "sessionId"));
        return TurnRef.of(SessionRef.of(string(s, "scope"), string(s, "sessionId")), string(t, "turnId"));
    }

    private static Row row(Connection c, String sql, Object... values) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, values);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw failure();
                }
                Map<String, Object> result = new HashMap<>();
                for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                    result.put(r.getMetaData().getColumnLabel(i), r.getObject(i));
                }
                if (r.next()) {
                    throw failure();
                }
                return new Row(result);
            }
        }
    }

    private record Row(Map<String, Object> fields) {
        String text(String key) {
            return Objects.requireNonNull(fields.get(key)).toString();
        }

        byte[] bytes(String key) {
            return (byte[]) Objects.requireNonNull(fields.get(key));
        }

        long number(String key) {
            return ((Number) Objects.requireNonNull(fields.get(key))).longValue();
        }

        Instant instant(String key) {
            return ((Timestamp) Objects.requireNonNull(fields.get(key))).toInstant();
        }
    }

    private static String bare(String ref) {
        return WireScalars.digest(ref, "materialRef").substring(7);
    }

    private static byte[] canonical(Object value) {
        return PostgresSessionMaterials.canonical(value);
    }

    private static String sha(byte[] bytes) {
        return EvidenceDigests.sha256(bytes);
    }

    private static void same(Object a, Object b) {
        if (!(a instanceof byte[] x && b instanceof byte[] y ? Arrays.equals(x, y) : Objects.equals(a, b))) {
            throw failure();
        }
    }

    private static RuntimeException failure() {
        return PostgresSessionMaterials.failure();
    }

    private static void bind(PreparedStatement s, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            s.setObject(i + 1, values[i]);
        }
    }
}
