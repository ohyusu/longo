package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import java.time.Instant;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.SelectedCommandReader;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Arrays;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Original CREATE binding retention and reads on the caller's existing transaction.
 * @hidden
 */
public final class PostgresSessionBindings {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private PostgresSessionBindings() {
    }

    /**
     * Original CREATE binding closure with its exact execution registration and requirements.
     * @param binding original Session binding retained by CREATE
     * @param registration execution registration joined to that original binding
     * @param definitionDigest exact agent definition identity at Session creation
     * @param requirement execution requirement validated against the registration and definition
     */
    public record Retained(SessionBinding binding, ExecutionRegistration registration, String definitionDigest,
            ExecutionRequirement requirement) {
        /**
         * Verifies the binding, registration, and requirement identity joins.
         * @param binding original Session binding retained by CREATE
         * @param registration execution registration joined to that original binding
         * @param definitionDigest exact agent definition identity at Session creation
         * @param requirement execution requirement validated against the registration and definition
         */
        public Retained {
            Objects.requireNonNull(binding);
            Objects.requireNonNull(registration);
            DurableBindingIdentities.requireDigest(definitionDigest,
                    "definitionDigest");
            registration.validateSessionBinding(binding);
            Objects.requireNonNull(requirement).validateRegistration(registration, definitionDigest);
        }
    }

    static String retain(Connection c, SessionContractSettings settings, SessionBinding binding,
            SessionBindingResolver.Prepared prepared) throws SQLException {
        for (SessionBindingResolver.Block block : prepared.blocks()) {
            String stored = PostgresSessionMaterials.retain(c, settings, binding.sessionRef().scope(), "SESSION",
                    binding.sessionRef().sessionId(), block.schema(), block.bytes());
            same(stored, block.digest());
        }
        return PostgresSessionMaterials.retain(c, settings, binding.sessionRef().scope(), "SESSION",
                binding.sessionRef().sessionId(), binding.schema(), binding.bytes());
    }

    /**
     * Reads the original Session binding after verifying its retained CREATE closure.
     * The caller establishes current read or execute authority; this method never commits or closes.
     * @param c caller-owned transaction used for original root and material reads
     * @param settings Session contract and protected storage namespace
     * @param executionScope original source execution domain
     * @param exact exact Session already authorized by the caller
     * @return the verified original Session binding
     * @throws SQLException if the original source rows or protected material cannot be read
     */
    public static SessionBinding read(Connection c, SessionContractSettings settings, String executionScope,
            SessionRef exact) throws SQLException {
        return readRetained(c, settings, executionScope, exact).binding();
    }

    /**
     * Verifies original CREATE roots, publication, registration, requirements, and bounded material closure.
     * Current Host publication state cannot replace an original Session root.
     * @param c caller-owned transaction used for original root and material reads
     * @param settings Session contract and protected storage namespace
     * @param executionScope original source execution domain
     * @param exact exact Session already authorized by the caller
     * @return the original binding and execution registration closure
     * @throws SQLException if the caller's source transaction cannot read the retained closure
     */
    public static Retained readRetained(Connection c, SessionContractSettings settings, String executionScope,
            SessionRef exact) throws SQLException {
        verifyCreationPolicy(c, settings, executionScope, exact);
        String ref, releaseRef, profileRef, registrationRef, definitionDigest, requirementRef;
        Instant created;
        try (var s = c.prepareStatement(
                "SELECT session_binding_ref,release_ref,profile_ref,created_at,execution_registration_ref,definition_digest,execution_requirement_ref FROM cfa_durable_session_head "
                + "WHERE scope_id=? AND session_id=? AND command_scope_ref=?")) {
            s.setString(1, executionScope);
            s.setString(2, exact.sessionId());
            s.setString(3, exact.scope());
            s.setQueryTimeout(10);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) {
                    throw failure();
                }
                if (rows.getString(1) == null || rows.getString(5) == null || rows.getString(7) == null) {
                    throw new SessionAuthorityException(SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
                }
                ref = "sha256:" + rows.getString(1);
                releaseRef = "sha256:" + rows.getString(2);
                profileRef = "sha256:" + rows.getString(3);
                created = rows.getTimestamp(4).toInstant();
                registrationRef = "sha256:" + rows.getString(5);
                definitionDigest = rows.getString(6);
                requirementRef = "sha256:" + rows.getString(7);
                if (rows.next()) {
                    throw failure();
                }
            }
        }
        requireRoot(c, settings, exact, ref, SessionBinding.SCHEMA);
        SessionBinding binding =
                SessionBinding.read(PostgresSessionMaterials.read(c, settings, ref, SessionBinding.SCHEMA), ref);
        same(binding.sessionRef(), exact);
        same(binding.releaseRef(), releaseRef);
        same(binding.effectiveProfileDigest(), profileRef);
        same(binding.boundAt(), created);
        ReleaseManifest release = PostgresReleaseMaterials.readSession(c, settings, exact, releaseRef);
        byte[] releaseBytes = release.bytes();
        SessionBindingResolver.Prepared.validateBindings(release, binding.resourceBindings(), binding.modelBindings(),
                binding.resolvedDefaults());
        ExecutionRegistration registration = readRegistration(c, settings, exact, registrationRef);
        byte[] registrationBytes = registration.bytes();
        registration.validateRelease(release);
        registration.validateSessionBinding(binding);
        requireRoot(c, settings, exact, requirementRef, ExecutionRequirement.SCHEMA);
        byte[] requirementBytes =
                PostgresSessionMaterials.read(c, settings, requirementRef, ExecutionRequirement.SCHEMA);
        ExecutionRequirement requirement = ExecutionRequirement.read(requirementBytes, requirementRef);
        requirement.validateRelease(release, registration, definitionDigest);
        requireRoot(c, settings, exact, profileRef, "cfa.effective-profile/1");
        byte[] profileBytes = PostgresSessionMaterials.read(c, settings, profileRef, "cfa.effective-profile/1");
        // Recheck the same original small-material closure retained by CREATE. Another Session's
        // CAS object or a currently available Host publication cannot replace this Session's root.
        Map<String, Blob> required = new LinkedHashMap<>();
        for (Blob blob : SessionBindingResolver.Prepared.requiredBlobs(release)) {
            required(required, blob);
        }
        required(required, binding.resolvedDefaults().content());
        for (ResourceBinding resource : binding.resourceBindings().values()) {
            required(required, release.credentialSlots().get(resource.credentialSlot()).resolverContract().content());
        }
        for (ResolvedModelBinding model : binding.modelBindings().values()) {
            required(required, release.credentialSlots().get(model.credentialSlot()).resolverContract().content());
        }
        long total =
                (long) releaseBytes.length + profileBytes.length + registrationBytes.length + requirementBytes.length;
        if (total > 64L * 1024 * 1024) {
            throw failure();
        }
        for (Blob blob : required.values()) {
            requireRoot(c, settings, exact, blob.digest(), "opaque-bytes/v1");
            byte[] bytes = PostgresSessionMaterials.read(c, settings, blob.digest(), "opaque-bytes/v1");
            if (bytes.length != blob.byteLength()) {
                throw failure();
            }
            total = Math.addExact(total, bytes.length);
            if (total > 64L * 1024 * 1024) {
                throw failure();
            }
        }
        return new Retained(binding, registration, definitionDigest, requirement);
    }

    /**
     * Verifies associated CREATE policy evidence for both preview and strong Sessions. Historical
     * NULL rows retain their original static contract; current policy and Host state are irrelevant.
     * Callers must already establish the exact Session and current read/execute authority.
     *
     * @param c caller-owned transaction used for original root and material reads
     * @param settings Session contract and protected storage namespace
     * @param executionScope original source execution domain
     * @param exact exact Session already authorized by the caller
     * @throws SQLException if the original CREATE receipt or policy evidence cannot be read
     */
    public static void verifyCreationPolicy(Connection c, SessionContractSettings settings, String executionScope,
            SessionRef exact) throws SQLException {
        String policyRef, releaseRef, profileRef, parentScope, createCommand, ownerBinding;
        Instant created;
        try (var s = c.prepareStatement(
                "SELECT creation_policy_ref,release_ref,profile_ref,parent_scope_ref,"
                + "create_command_id,owner_binding_ref,created_at FROM cfa_durable_session_head "
                + "WHERE scope_id=? AND session_id=? AND command_scope_ref=?")) {
            s.setString(1, executionScope);
            s.setString(2, exact.sessionId());
            s.setString(3, exact.scope());
            s.setQueryTimeout(10);
            try (var row = s.executeQuery()) {
                if (!row.next()) {
                    throw failure();
                }
                String original = row.getString(1);
                if (original == null) {
                    return;
                }
                policyRef = "sha256:" + original;
                releaseRef = "sha256:" + row.getString(2);
                profileRef = "sha256:" + row.getString(3);
                parentScope = row.getString(4);
                createCommand = row.getString(5);
                ownerBinding = row.getString(6);
                created = row.getTimestamp(7).toInstant();
                if (row.next()) {
                    throw failure();
                }
            }
        }
        try {
            requireRoot(c, settings, exact, policyRef, "compileflow-agent.release-admission-policy/v1");
            var original = new PostgresReleaseAdmissionPolicies(executionScope, settings).retained(c, policyRef);
            var policy = original.policy();
            same(policy.domainRef(), executionScope);
            if (!policy.admittedReleaseRefs().contains(releaseRef)) {
                throw failure();
            }
            try (var s = c.prepareStatement(
                    "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=? "
                    + "AND scope_ref=? AND scope_kind='PARENT' AND kind IN('CREATE_SESSION','FORK_SESSION') AND created_session_id=?")) {
                s.setString(1, executionScope);
                s.setString(2, createCommand);
                s.setString(3, parentScope);
                s.setString(4, exact.sessionId());
                s.setQueryTimeout(10);
                try (var row = s.executeQuery()) {
                    if (!row.next()) {
                        throw failure();
                    }
                    same(row.getString("trusted_context_ref"), ownerBinding);
                    same("sha256:" + row.getString("profile_ref"), profileRef);
                    same(row.getTimestamp("accepted_at").toInstant(), created);
                    byte[] intent = row.getBytes("intent_bytes");
                    var fields = StrictJsonReader.read(intent, 1_048_576).root().members();
                    var actorFields = object(fields.get("actor"));
                    var actor = new CommandIntentInput.IntentActor(string(actorFields.get("issuerId")),
                            string(actorFields.get("subjectId")),
                            CommandIntentInput.ActorKind.valueOf(string(actorFields.get("kind"))));
                    Optional<CommandIntentInput.IntentDelegation> delegation = Optional.empty();
                    if (fields.containsKey("delegation")) {
                        var d = object(fields.get("delegation"));
                        delegation = Optional.of(
                                new CommandIntentInput.IntentDelegation(string(d.get("issuerId")),
                                        string(d.get("grantId")),
                                        WireScalars.parseWideUInt(string(d.get("grantRevision")), "grantRevision"),
                                        string(d.get("grantMaterialRef"))));
                    }
                    byte[] request = JSON.writeValueAsBytes(JSON.readTree(intent).get("request"));
                    var decoded = SelectedCommandReader
                        .forVersion(row.getString("intent_schema"))
                        .read(StrictJsonReader.read(request, 1_048_576),
                                "FORK_SESSION".equals(row.getString("kind")) ? new CommandReadContext.Fork(parentScope,actor,delegation)
                                        : new CommandReadContext.Create(parentScope, actor, delegation));
                    same(decoded.canonicalIntent().digest(), "sha256:" + row.getString("intent_digest"));
                    if (!Arrays.equals(intent, decoded.canonicalIntent().bytes())) throw failure();
                    CommandIntentInput.CreateRequest requestIntent;
                    if(decoded.input() instanceof CommandIntentInput.CreateSession create)requestIntent=create.request();
                    else if(decoded.input() instanceof CommandIntentInput.ForkSession fork)requestIntent=PostgresSessionAuthority.createRequest(fork.request().target());
                    else throw failure();
                    same(requestIntent.releaseRef().orElse(policy.defaultReleaseRef()),releaseRef);
                    byte[] receiptBytes = row.getBytes("receipt_bytes");
                    same(row.getString("receipt_schema"), "cfa.command-receipt/1");
                    CommandReceipt receipt = CommandReceiptReader.read(receiptBytes);
                    var canonical = CommandReceiptCodec.encode(receipt);
                    same(canonical.digest(), "sha256:" + row.getString("receipt_digest"));
                    if (!Arrays.equals(canonical.bytes(), receiptBytes)) {
                        throw failure();
                    }
                    same(receipt.commandRef().commandId(), createCommand);
                    same(receipt.commandRef().scope(), parentScope);
                    same(receipt.kind().name(), row.getString("kind"));
                    same(receipt.effectiveProfile().digest(), profileRef);
                    same(receipt.acceptedAt(), created);
                    same(receipt.admittedRevision(), row.getLong("admitted_revision"));
                    same(receipt.intentFingerprint().version(), row.getString("intent_schema"));
                    same(receipt.intentFingerprint().digest(), decoded.canonicalIntent().digest());
                    SessionRef createdSession=receipt.result() instanceof CommandReceipt.SessionCreated createdResult?createdResult.sessionRef()
                            :receipt.result() instanceof CommandReceipt.SessionForked forked?forked.sessionRef():null;
                    if(!exact.equals(createdSession)||row.next())throw failure();
                }
            }
        } catch (SessionAuthorityException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw failure();
        }
    }

    private static Map<String, RawJsonValue> object(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.ObjectValue object)) {
            throw failure();
        }
        return object.members();
    }

    private static String string(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.StringValue string)) {
            throw failure();
        }
        return string.value();
    }

    private static void required(Map<String, Blob> closure, Blob blob) {
        Blob previous = closure.putIfAbsent(blob.digest(), blob);
        if ((previous != null && previous.byteLength() != blob.byteLength()) || closure.size() + 4 > 2048) {
            throw failure();
        }
    }

    /** Verifies the current registration grammar under this original Session root before reading its CAS content. */
    static ExecutionRegistration readRegistration(Connection c, SessionContractSettings settings, SessionRef exact,
            String ref) throws SQLException {
        WireScalars.digest(ref, "registrationRef");
        String schema;
        try (var s = c.prepareStatement(
                "SELECT schema_id FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' "
                + "AND owner_id=? AND tenant=? AND digest=?")) {
            s.setString(1, exact.scope());
            s.setString(2, exact.sessionId());
            s.setString(3, settings.storageNamespaceRef());
            s.setString(4, ref.substring(7));
            s.setQueryTimeout(10);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) throw failure();
                schema = rows.getString(1);
                if (rows.next() || !ExecutionRegistration.SCHEMA.equals(schema)) {
                    throw failure();
                }
            }
        }
        ExecutionRegistration registration = ExecutionRegistration.read(
                PostgresSessionMaterials.read(c, settings, ref, schema), ref);
        same(schema, registration.schema());
        return registration;
    }

    private static void requireRoot(Connection c, SessionContractSettings settings, SessionRef exact, String ref,
            String schema) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT 1 FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' "
                + "AND owner_id=? AND tenant=? AND digest=? AND schema_id=?")) {
            s.setString(1, exact.scope());
            s.setString(2, exact.sessionId());
            s.setString(3, settings.storageNamespaceRef());
            s.setString(4, ref.substring(7));
            s.setString(5, schema);
            s.setQueryTimeout(10);
            try (var rows = s.executeQuery()) {
                if (!rows.next() || rows.next()) {
                    throw failure();
                }
            }
        }
    }

    private static void same(Object left, Object right) {
        if (!Objects.equals(left, right)) {
            throw failure();
        }
    }

    private static SessionAuthorityException failure() {
        return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
    }
}
