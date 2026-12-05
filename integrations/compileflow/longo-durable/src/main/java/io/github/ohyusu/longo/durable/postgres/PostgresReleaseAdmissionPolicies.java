package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.management.ManagementValues;
import java.util.Map;
import java.util.Set;
import io.github.ohyusu.longo.api.management.ManagementCommandReceipt;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicy;
import io.github.ohyusu.longo.api.management.ManagementReceipt;
import io.github.ohyusu.longo.api.management.ReleaseExecutionRevocationRequest;
import io.github.ohyusu.longo.api.management.ReleaseExecutionRevocationReceipt;
import io.github.ohyusu.longo.api.management.ReleaseExecutionEligibility;
import io.github.ohyusu.longo.durable.runtime.ReleaseExecutionSubject;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicyUpdate;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * First-party admission configuration on the existing source transaction and protected CAS.
 *
 * <p>Every operation participates in the caller's active transaction; none commits, closes,
 * starts workers, resolves a publication, or calls an external authority. The management owner
 * must check current permission before lookup/replay and qualify all requested publications before
 * replace. Actor values are authenticated inputs from that owner, never authentication by themselves.
 * Returned mutation values are candidates until the caller confirms commit. A missing lookup is
 * NOT_OBSERVED, not evidence that an earlier/in-flight command did not apply.</p>
 * @hidden
 */
public final class PostgresReleaseAdmissionPolicies {
    private static final String POLICY_SCHEMA = "compileflow-agent.release-admission-policy/v1";
    private static final String INTENT_SCHEMA = "compileflow-agent.release-admission-intent/v1";
    private static final String RECEIPT_SCHEMA = "compileflow-agent.management-command-receipt/v1";
    private final String scope;
    private final SessionContractSettings settings;

    /**
     * Binds admission-policy storage to one source domain without opening a transaction.
     * @param executionScope exact source execution scope whose policy is owned here
     * @param settings Session contract and protected material storage for that domain
     */
    public PostgresReleaseAdmissionPolicies(String executionScope, SessionContractSettings settings) {
        scope = WireScalars.opaqueRef(executionScope, "executionScope");
        if (scope.length() > 160) {
            throw new IllegalArgumentException("Execution scope exceeds domain bound");
        }
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * Exact immutable policy bytes suitable for an additional original SESSION material root.
     *
     * @param policy immutable policy whose canonical content is retained
     * @param material exact canonical encoding of that policy
     */
    public record Snapshot(ReleaseAdmissionPolicy policy, CanonicalMaterial material) {
        /**
         * Requires the supplied canonical bytes and digest to encode exactly the supplied policy.
         * @param policy immutable policy whose canonical content is retained
         * @param material exact canonical encoding of that policy
         */
        public Snapshot {
            Objects.requireNonNull(policy, "policy");
            Objects.requireNonNull(material, "material");
            CanonicalMaterial expected = ManagementCodec.policy(policy);
            if (!expected.digest().equals(material.digest()) || !Arrays.equals(expected.bytes(), material.bytes())) {
                throw new IllegalArgumentException("Policy snapshot bytes differ");
            }
        }

        /**
         * Returns the content identity of this exact policy snapshot.
         * @return the canonical policy digest
         */
        public String policyRef() {
            return material.digest();
        }
    }

    /**
     * Sanitized categories for admission-policy management failures.
     */
    public enum Code {
        /**
         * The original actor and command key identify a different canonical update.
         */
        KEY_CONFLICT,
        /**
         * The expected policy revision no longer matches the retained head.
         */
        REVISION_CONFLICT,
        EXECUTION_REVISION_CONFLICT,
        RELEASE_ALREADY_REVOKED,
        /**
         * Retained policy facts, identity joins, or canonical content are inconsistent.
         */
        INTEGRITY_FAILURE,
        /**
         * The required admission-policy state is not available.
         */
        UNAVAILABLE
    }

    /**
     * Sanitized management failure; no actor, command key, SQL or payload is retained.
     */
    public static final class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /**
         * Failure category retained by Java serialization.
         * @serial sanitized category without actor, command key, SQL, or payload
         */
        private final Code code;

        private Failure(Code code) {
            super(code.name());
            this.code = code;
        }

        /**
         * Returns the sanitized admission-policy failure category.
         * @return the category safe to disclose without retained command contents
         */
        public Code code() {
            return code;
        }
    }

    /**
     * Explicit trusted first installation only; restarts never overwrite an existing policy.
     *
     * @param c caller-owned active transaction; this method neither commits nor closes it
     * @param defaultReleaseRef already qualified default release for the initial policy
     * @param admittedReleaseRefs already qualified releases admitted by the initial policy
     * @return the existing original snapshot, or the newly staged initial snapshot pending caller commit
     * @throws SQLException if the original source or protected material operation fails
     */
    public Snapshot bootstrap(Connection c, String defaultReleaseRef, List<String> admittedReleaseRefs)
            throws SQLException {
        return bootstrap(c,defaultReleaseRef,admittedReleaseRefs,Map.of());
    }

    /** First-install review time is checked on the original authoritative database cut. */
    public Snapshot bootstrap(Connection c, String defaultReleaseRef, List<String> admittedReleaseRefs,
            Map<String,ReleaseExecutionSubject> subjects) throws SQLException {
        writable(c);
        // Static CREATE holds this original row FOR SHARE until commit. Bootstrap never locks a parent.
        requireDomain(c, " FOR UPDATE");
        Head existing = head(c, "");
        if (existing != null) {
            return readFact(c, existing.revision(), existing.policyRef()).snapshot();
        }
        try (var query = statement(c, "SELECT 1 FROM cfa_release_admission_policy_fact WHERE scope_id=? LIMIT 1")) {
            query.setString(1, scope);
            try (var rows = query.executeQuery()) {
                if (rows.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
            }
        }
        Instant acceptedAt=now(c);
        if(!subjects.isEmpty() && !subjects.keySet().equals(Set.copyOf(admittedReleaseRefs)))throw failure(Code.INTEGRITY_FAILURE);
        for(var entry:subjects.entrySet())if(!entry.getKey().equals(entry.getValue().releaseRef()) || !entry.getValue().validAt(acceptedAt))throw failure(Code.UNAVAILABLE);
        var policy = new ReleaseAdmissionPolicy(scope, 1, defaultReleaseRef, admittedReleaseRefs, acceptedAt,
                ReleaseAdmissionPolicy.Origin.BOOTSTRAP, Optional.empty());
        var material = ManagementCodec.policy(policy);
        put(c, material, POLICY_SCHEMA);
        insertFact(c, policy, material, null, null, null, null, 1);
        try (var insert =
                statement(c, "INSERT INTO cfa_release_admission_policy_head(scope_id,revision,policy_ref) VALUES(?,1,?)")) {
            insert.setString(1, scope);
            insert.setString(2, digest(material.digest()));
            one(insert.executeUpdate());
        }
        return new Snapshot(policy, material);
    }

    /**
     * Capability state, not permission to bypass a policy. Missing head with facts (or its converse)
     * is corruption. A caller deciding static CREATE must first hold the original domain FOR SHARE.
     *
     * @param c caller-owned active transaction; this method neither commits nor closes it
     * @return whether a mutually consistent policy head and fact set exist
     * @throws SQLException if the original source or protected material operation fails
     */
    public boolean initialized(Connection c) throws SQLException {
        active(c);
        requireDomain(c);
        try (var query = statement(c,
                "SELECT EXISTS(SELECT 1 FROM cfa_release_admission_policy_head WHERE scope_id=?),"
                + "EXISTS(SELECT 1 FROM cfa_release_admission_policy_fact WHERE scope_id=?)")) {
            query.setString(1, scope);
            query.setString(2, scope);
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                boolean headExists = row.getBoolean(1), factsExist = row.getBoolean(2);
                if (headExists != factsExist || row.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                return headExists;
            }
        }
    }

    /**
     * Current state only; it does not establish a particular management command's outcome.
     *
     * @param c caller-owned active transaction; this method neither commits nor closes it
     * @return the exact policy snapshot selected by the current head
     * @throws SQLException if the original source or protected material operation fails
     */
    public Snapshot current(Connection c) throws SQLException {
        active(c);
        requireDomain(c);
        Head selected = head(c, "");
        if (selected == null) {
            throw missingHead(c);
        }
        return readFact(c, selected.revision(), selected.policyRef()).snapshot();
    }

    /**
     * Exact historical fact; never substitutes the current policy or invokes a current resolver.
     */
    Snapshot retained(Connection c, String policyRef) throws SQLException {
        active(c);
        requireDomain(c);
        try (var query =
                statement(c, "SELECT revision FROM cfa_release_admission_policy_fact WHERE scope_id=? AND policy_ref=?")) {
            query.setString(1, scope);
            query.setString(2, digest(policyRef));
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                long revision = row.getLong(1);
                if (row.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                return readFact(c, revision, policyRef).snapshot();
            }
        }
    }

    /**
     * Caller locks the original parent and rechecks its original CREATE key before this shared policy lock.
     *
     * @param c caller-owned active transaction; this method neither commits nor closes it
     * @param expected original policy snapshot used while preparing CREATE
     * @return the same snapshot after its current head is locked and verified
     * @throws SQLException if the original source or protected material operation fails
     */
    public Snapshot lockForCreate(Connection c, Snapshot expected) throws SQLException {
        return lockForCreate(c, expected, expected.policy().defaultReleaseRef(), Optional.empty());
    }

    /** Shared management cut for the exact selected Release; trusted subject was resolved outside SQL. */
    public Snapshot lockForCreate(Connection c, Snapshot expected, String releaseRef,
            Optional<ReleaseExecutionSubject> subject) throws SQLException {
        writable(c);
        requireDomain(c);
        Objects.requireNonNull(expected, "expected");
        Head selected = head(c, " FOR SHARE");
        if (selected == null) {
            throw missingHead(c);
        }
        Snapshot original = readFact(c, selected.revision(), selected.policyRef()).snapshot();
        if (!scope.equals(expected.policy().domainRef()) || !original.policyRef().equals(expected.policyRef())
                || original.policy().revision() != expected.policy().revision()) {
            throw new SessionAuthorityException(SessionAuthorityException.Reason.CONFIG_REVISION_CONFLICT);
        }
        if (!original.policy().admittedReleaseRefs().contains(releaseRef) || revocation(c,releaseRef).isPresent())
            throw new SessionAuthorityException(SessionAuthorityException.Reason.RELEASE_NOT_ADMITTED);
        if (subject.isPresent()) {
            ReleaseExecutionSubject selectedSubject=subject.orElseThrow();
            if (!releaseRef.equals(selectedSubject.releaseRef()) || !selectedSubject.validAt(now(c)))
                throw new SessionAuthorityException(SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
        }
        return original;
    }

    /**
     * Original stable-actor/key lookup; current policy is not consulted or returned in its place.
     *
     * @param c caller-owned active transaction; this method neither commits nor closes it
     * @param actor stable authenticated actor whose current lookup permission the caller has checked
     * @param key original actor-scoped management command key
     * @return the retained original receipt, or empty when no matching receipt is observed
     * @throws SQLException if the original source or protected material operation fails
     */
    public Optional<ManagementCommandReceipt> lookup(Connection c, IntentActor actor, String key) throws SQLException {
        active(c);
        requireDomain(c);
        return lookupReceipt(c, actor, key).map(receipt -> {
            if (receipt instanceof ManagementCommandReceipt policy) return policy;
            throw new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);
        });
    }

    /**
     * Original key takes precedence over current policy, revision, publication or qualification changes.
     *
     * @param c caller-owned active transaction; this method neither commits nor closes it
     * @param actor stable authenticated actor whose current management permission the caller has checked
     * @param key original actor-scoped management command key
     * @param update exact requested policy and expected revision
     * @return the matching original receipt, or empty when that key has not been observed
     * @throws SQLException if the original source or protected material operation fails
     */
    public Optional<ManagementCommandReceipt> replay(Connection c, IntentActor actor, String key,
            ReleaseAdmissionPolicyUpdate update) throws SQLException {
        active(c);
        requireDomain(c);
        CanonicalMaterial intent =
                ManagementCodec.intent(scope, Objects.requireNonNull(actor), Objects.requireNonNull(update));
        return findCommand(c, actor, key).map(stored -> match(stored, intent));
    }

    /**
     * New accepted keys always advance one revision, even when their desired policy is unchanged.
     *
     * @param c caller-owned active transaction; this method neither commits nor closes it
     * @param actor stable authenticated actor whose current management permission the caller has checked
     * @param key original actor-scoped management command key
     * @param update exact requested policy and expected revision
     * @return the original replayed receipt, or a new staged receipt whose commit the caller must confirm
     * @throws SQLException if the original source or protected material operation fails
     */
    public ManagementCommandReceipt replace(Connection c, IntentActor actor, String key,
            ReleaseAdmissionPolicyUpdate update) throws SQLException {
        return replace(c,actor,key,update,Map.of());
    }

    /** Immutable qualified subjects were resolved before SQL; database time decides this new commit. */
    public ManagementCommandReceipt replace(Connection c, IntentActor actor, String key,
            ReleaseAdmissionPolicyUpdate update, Map<String,ReleaseExecutionSubject> subjects) throws SQLException {
        writable(c);
        requireDomain(c);
        key = ManagementValues.commandKey(key);
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(update, "update");
        CanonicalMaterial intent = ManagementCodec.intent(scope, actor, update);
        Optional<Stored> prior = findCommand(c, actor, key);
        if (prior.isPresent()) {
            return match(prior.orElseThrow(), intent);
        }
        Head selected = head(c, " FOR UPDATE");
        if (selected == null) {
            throw missingHead(c);
        }
        // A concurrent writer may have committed this original key while the head lock was awaited.
        prior = findCommand(c, actor, key);
        if (prior.isPresent()) {
            return match(prior.orElseThrow(), intent);
        }
        Snapshot current = readFact(c, selected.revision(), selected.policyRef()).snapshot();
        if (current.policy().revision() != update.expectedRevision() || selected.revision() == Long.MAX_VALUE) {
            throw failure(Code.REVISION_CONFLICT);
        }
        Instant acceptedAt = now(c);
        if (!subjects.isEmpty() && !subjects.keySet().equals(Set.copyOf(update.admittedReleaseRefs())))
            throw failure(Code.INTEGRITY_FAILURE);
        for(String releaseRef:update.admittedReleaseRefs()) {
            if(revocation(c,releaseRef).isPresent())throw failure(Code.RELEASE_ALREADY_REVOKED);
            var subject=subjects.get(releaseRef);
            if(subject!=null && (!releaseRef.equals(subject.releaseRef()) || !subject.validAt(acceptedAt)))
                throw failure(Code.UNAVAILABLE);
        }
        var policy = new ReleaseAdmissionPolicy(scope, selected.revision() + 1, update.defaultReleaseRef(),
                update.admittedReleaseRefs(), acceptedAt, ReleaseAdmissionPolicy.Origin.COMMAND, Optional.of(actor));
        CanonicalMaterial material = ManagementCodec.policy(policy);
        var receipt = new ManagementCommandReceipt(scope, "mgmt_" + UUID.randomUUID(), key, actor, intent.digest(),
                acceptedAt, material.digest(), policy);
        CanonicalMaterial receiptMaterial = ManagementCodec.receipt(receipt);
        put(c, material, POLICY_SCHEMA);
        put(c, intent, INTENT_SCHEMA);
        put(c, receiptMaterial, RECEIPT_SCHEMA);
        insertFact(c, policy, material, update, intent, receipt, receiptMaterial, Math.addExact(selected.factRevision(), 1));
        try (var change = statement(c,
                "UPDATE cfa_release_admission_policy_head SET revision=?,policy_ref=?,fact_revision=fact_revision+1 "
                + "WHERE scope_id=? AND revision=? AND policy_ref=?")) {
            change.setLong(1, policy.revision());
            change.setString(2, digest(material.digest()));
            change.setString(3, scope);
            change.setLong(4, selected.revision());
            change.setString(5, digest(selected.policyRef()));
            one(change.executeUpdate());
        }
        return receipt;
    }

    private ManagementCommandReceipt match(Stored stored, CanonicalMaterial intent) {
        if (stored.intent() == null || !intent.digest().equals(stored.intent().digest())
                || !Arrays.equals(intent.bytes(), stored.intent().bytes())) {
            throw failure(Code.KEY_CONFLICT);
        }
        if (!(stored.receipt() instanceof ManagementCommandReceipt policy)) throw failure(Code.KEY_CONFLICT);
        return policy;
    }

    private Optional<Stored> findCommand(Connection c, IntentActor actor, String key) throws SQLException {
        Objects.requireNonNull(actor, "actor");
        key = ManagementValues.commandKey(key);
        try (var query = statement(c,
                "SELECT revision,policy_ref,fact_kind,fact_revision FROM cfa_release_admission_policy_fact "
                + "WHERE scope_id=? AND actor_issuer=? AND actor_subject=? AND actor_kind=? AND command_key=?")) {
            query.setString(1, scope);
            query.setString(2, actor.issuerId());
            query.setString(3, actor.subjectId());
            query.setString(4, actor.kind().name());
            query.setString(5, key);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                long revision = rows.getLong(1);
                String rawRef = rows.getString(2);
                String kind = rows.getString(3);
                long factRevision = rows.getLong(4);
                if (rows.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                Stored stored = "POLICY".equals(kind) ? readFact(c, revision, ref(rawRef))
                        : "EXECUTION_REVOKE".equals(kind) ? readRevocation(c, factRevision)
                        : invalidStored();
                if (stored.receipt() == null || !stored.receipt().actor().equals(actor)
                        || !stored.receipt().commandKey().equals(key)) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                return Optional.of(stored);
            }
        }
    }

    private record Head(long revision, String policyRef, long factRevision, long executionRevision) {}

    private record Stored(Snapshot snapshot, CanonicalMaterial intent, ManagementReceipt receipt) {}

    private Head head(Connection c, String lock) throws SQLException {
        try (var query =
                statement(c, "SELECT revision,policy_ref,fact_revision,execution_revision,management_schema FROM cfa_release_admission_policy_head WHERE scope_id=?" + lock)) {
            query.setString(1, scope);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                Head result = new Head(rows.getLong(1), ref(rows.getString(2)), rows.getLong(3), rows.getLong(4));
                if(rows.getInt(5)!=2 || result.revision()<1 || result.executionRevision()<0
                        || result.factRevision()!=Math.addExact(result.revision(),result.executionRevision()))throw failure(Code.INTEGRITY_FAILURE);
                if (rows.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                return result;
            }
        }
    }

    /**
     * Every historical lookup verifies all three original CAS objects and their immutable row joins.
     */
    private Stored readFact(Connection c, long revision, String policyRef) throws SQLException {
        try (var query = statement(c,
                "SELECT * FROM cfa_release_admission_policy_fact WHERE scope_id=? AND revision=? AND policy_ref=?")) {
            query.setString(1, scope);
            query.setLong(2, revision);
            query.setString(3, digest(policyRef));
            try (var row = query.executeQuery()) {
                if (!row.next() || !settings.storageNamespaceRef().equals(row.getString("tenant"))) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
                try {
                    byte[] policyBytes = read(c, policyRef, POLICY_SCHEMA);
                    ReleaseAdmissionPolicy policy = ManagementCodec.readPolicy(policyBytes, policyRef);
                    if (!scope.equals(policy.domainRef()) || policy.revision() != revision
                            || !policy.origin().name().equals(row.getString("origin"))
                            || !policy.recordedAt().equals(row.getTimestamp("recorded_at").toInstant())) {
                        throw failure(Code.INTEGRITY_FAILURE);
                    }
                    Snapshot snapshot = new Snapshot(policy, ManagementCodec.policy(policy));
                    Stored result;
                    if (policy.origin() == ReleaseAdmissionPolicy.Origin.BOOTSTRAP) {
                        if (revision != 1 || policy.actor().isPresent() || row.getString("actor_issuer") != null
                                || row.getString("actor_subject") != null || row.getString("actor_kind") != null
                                || row.getString("command_key") != null || row.getString("command_id") != null
                                || row.getObject("expected_revision") != null || row.getString("intent_ref") != null
                                || row.getString("receipt_ref") != null) {
                            throw failure(Code.INTEGRITY_FAILURE);
                        }
                        result = new Stored(snapshot, null, null);
                    } else {
                        IntentActor actor = policy.actor().orElseThrow();
                        if (!actor.issuerId().equals(row.getString("actor_issuer"))
                                || !actor.subjectId().equals(row.getString("actor_subject"))
                                || !actor.kind().name().equals(row.getString("actor_kind"))
                                || row.getLong("expected_revision") != revision - 1 || row.wasNull()) {
                            throw failure(Code.INTEGRITY_FAILURE);
                        }
                        var update =
                                new ReleaseAdmissionPolicyUpdate(revision - 1, policy.defaultReleaseRef(),
                                        policy.admittedReleaseRefs());
                        CanonicalMaterial intent = ManagementCodec.intent(scope, actor, update);
                        String originalIntentRef = ref(row.getString("intent_ref"));
                        if (!intent.digest().equals(originalIntentRef)
                                || !Arrays.equals(intent.bytes(), read(c, originalIntentRef, INTENT_SCHEMA))) {
                            throw failure(Code.INTEGRITY_FAILURE);
                        }
                        String receiptRef = ref(row.getString("receipt_ref"));
                        byte[] receiptBytes = read(c, receiptRef, RECEIPT_SCHEMA);
                        ManagementCommandReceipt receipt = ManagementCodec.readReceipt(receiptBytes, receiptRef);
                        if (!receipt.domainRef().equals(scope) || !receipt.actor().equals(actor)
                                || !receipt.commandKey().equals(row.getString("command_key"))
                                || !receipt.commandId().equals(row.getString("command_id"))
                                || !receipt.intentDigest().equals(intent.digest())
                                || !receipt.policyRef().equals(policyRef) || !receipt.policy().equals(policy)
                                || !receipt.acceptedAt().equals(policy.recordedAt())
                                || !Arrays.equals(ManagementCodec.receipt(receipt).bytes(), receiptBytes)) {
                            throw failure(Code.INTEGRITY_FAILURE);
                        }
                        result = new Stored(snapshot, intent, receipt);
                    }
                    if (row.next()) {
                        throw failure(Code.INTEGRITY_FAILURE);
                    }
                    return result;
                } catch (Failure integrity) {
                    throw integrity;
                } catch (RuntimeException invalidOriginal) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
            }
        }
    }

    private void insertFact(Connection c, ReleaseAdmissionPolicy policy, CanonicalMaterial policyMaterial,
            ReleaseAdmissionPolicyUpdate update, CanonicalMaterial intent, ManagementCommandReceipt receipt,
            CanonicalMaterial receiptMaterial, long factRevision) throws SQLException {
        try (var insert = statement(c,
                "INSERT INTO cfa_release_admission_policy_fact(scope_id,revision,tenant,policy_ref,"
                + "origin,recorded_at,actor_issuer,actor_subject,actor_kind,command_key,command_id,expected_revision,intent_ref,receipt_ref,fact_revision) "
                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            IntentActor actor = policy.actor().orElse(null);
            insert.setString(1, scope);
            insert.setLong(2, policy.revision());
            insert.setString(3, settings.storageNamespaceRef());
            insert.setString(4, digest(policyMaterial.digest()));
            insert.setString(5, policy.origin().name());
            insert.setTimestamp(6, Timestamp.from(policy.recordedAt()));
            insert.setString(7, actor == null ? null : actor.issuerId());
            insert.setString(8, actor == null ? null : actor.subjectId());
            insert.setString(9, actor == null ? null : actor.kind().name());
            insert.setString(10, receipt == null ? null : receipt.commandKey());
            insert.setString(11, receipt == null ? null : receipt.commandId());
            insert.setObject(12, update == null ? null : update.expectedRevision());
            insert.setString(13, intent == null ? null : digest(intent.digest()));
            insert.setString(14, receiptMaterial == null ? null : digest(receiptMaterial.digest()));
            insert.setLong(15, factRevision);
            one(insert.executeUpdate());
        }
    }

    private static final String EXECUTION_RESULT_SCHEMA = "cfa.release-execution-revocation-result/1";

    /** Original union lookup. The caller supplies current management authority. */
    public Optional<ManagementReceipt> lookupReceipt(Connection c, IntentActor actor, String key) throws SQLException {
        active(c); requireDomain(c);
        return findCommand(c, actor, key).map(Stored::receipt);
    }

    /** Exact retry precedes current revision and subject/qualification checks. */
    public Optional<ReleaseExecutionRevocationReceipt> replayRevocation(Connection c, IntentActor actor, String key,
            ReleaseExecutionRevocationRequest request) throws SQLException {
        active(c); requireDomain(c);
        var intent = ManagementCodec.revocationIntent(scope, actor, request);
        return findCommand(c, actor, key).map(stored -> matchRevocation(stored, intent));
    }

    /** Appends one permanent tombstone to the original management command fact set. */
    public ReleaseExecutionRevocationReceipt revoke(Connection c, IntentActor actor, String key,
            ReleaseExecutionRevocationRequest request, ReleaseExecutionSubject subject) throws SQLException {
        writable(c); requireDomain(c);
        key = ManagementValues.commandKey(key);
        var intent = ManagementCodec.revocationIntent(scope, actor, request);
        var prior = findCommand(c, actor, key);
        if (prior.isPresent()) return matchRevocation(prior.orElseThrow(), intent);
        Head selected = head(c, " FOR UPDATE");
        if (selected == null) throw missingHead(c);
        prior = findCommand(c, actor, key);
        if (prior.isPresent()) return matchRevocation(prior.orElseThrow(), intent);
        if (selected.executionRevision() != request.expectedExecutionRevision()
                || selected.executionRevision() == Long.MAX_VALUE || selected.factRevision() == Long.MAX_VALUE)
            throw failure(Code.EXECUTION_REVISION_CONFLICT);
        if (revocation(c, request.releaseRef()).isPresent()) throw failure(Code.RELEASE_ALREADY_REVOKED);
        if (!Objects.requireNonNull(subject).releaseRef().equals(request.releaseRef())) throw failure(Code.INTEGRITY_FAILURE);
        long revision = selected.executionRevision() + 1;
        Instant acceptedAt = now(c);
        var result = new ReleaseExecutionRevocationReceipt.Result(request.releaseRef(), revision, subject.digest());
        var resultMaterial = ManagementCodec.revocationResult(result);
        var receipt = new ReleaseExecutionRevocationReceipt(scope, "mgmt_" + UUID.randomUUID(), key, actor,
                intent.digest(), acceptedAt, resultMaterial.digest(), result);
        var receiptMaterial = ManagementCodec.receipt(receipt);
        put(c, subject.material(), ReleaseExecutionSubject.SCHEMA);
        put(c, resultMaterial, EXECUTION_RESULT_SCHEMA);
        put(c, intent, ManagementCodec.REVOCATION_INTENT_SCHEMA);
        put(c, receiptMaterial, ReleaseExecutionRevocationReceipt.SCHEMA);
        try (var q = statement(c, "INSERT INTO cfa_release_admission_policy_fact(scope_id,fact_revision,fact_kind,tenant,"
                + "origin,recorded_at,actor_issuer,actor_subject,actor_kind,command_key,command_id,intent_ref,receipt_ref,"
                + "execution_revision,expected_execution_revision,release_ref,execution_ref,subject_ref) "
                + "VALUES(?,?,'EXECUTION_REVOKE',?,'COMMAND',?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            q.setString(1, scope); q.setLong(2, selected.factRevision()+1); q.setString(3,settings.storageNamespaceRef());
            q.setTimestamp(4,Timestamp.from(acceptedAt)); q.setString(5,actor.issuerId());q.setString(6,actor.subjectId());
            q.setString(7,actor.kind().name());q.setString(8,key);q.setString(9,receipt.commandId());
            q.setString(10,digest(intent.digest()));q.setString(11,digest(receiptMaterial.digest()));
            q.setLong(12,revision);q.setLong(13,request.expectedExecutionRevision());q.setString(14,digest(request.releaseRef()));
            q.setString(15,digest(resultMaterial.digest()));q.setString(16,digest(subject.digest()));one(q.executeUpdate());
        }
        try (var q = statement(c,"UPDATE cfa_release_admission_policy_head SET fact_revision=fact_revision+1,"
                + "execution_revision=?,execution_ref=? WHERE scope_id=? AND fact_revision=? AND execution_revision=?")) {
            q.setLong(1,revision);q.setString(2,digest(resultMaterial.digest()));q.setString(3,scope);
            q.setLong(4,selected.factRevision());q.setLong(5,selected.executionRevision());one(q.executeUpdate());
        }
        return receipt;
    }

    /** Current cut, shared-locked through the caller's transaction; NOT_REVOKED grants nothing else. */
    public ReleaseExecutionEligibility eligibility(Connection c, String releaseRef) throws SQLException {
        active(c); requireDomain(c); WireScalars.digest(releaseRef,"releaseRef");
        Head selected=head(c," FOR SHARE");if(selected==null)throw missingHead(c);
        var revoked=revocation(c,releaseRef);
        return new ReleaseExecutionEligibility(scope,releaseRef,selected.executionRevision(),
                revoked.isPresent()?ReleaseExecutionEligibility.State.REVOKED:ReleaseExecutionEligibility.State.NOT_REVOKED,
                now(c),revoked.map(value->ManagementCodec.receipt(value).digest()));
    }

    Optional<ReleaseExecutionRevocationReceipt> revocation(Connection c,String releaseRef) throws SQLException {
        try(var q=statement(c,"SELECT fact_revision FROM cfa_release_admission_policy_fact WHERE scope_id=? AND release_ref=?")) {
            q.setString(1,scope);q.setString(2,digest(releaseRef));
            try(var r=q.executeQuery()) {
                if(!r.next())return Optional.empty();long revision=r.getLong(1);
                if(r.next())throw failure(Code.INTEGRITY_FAILURE);
                return Optional.of((ReleaseExecutionRevocationReceipt)readRevocation(c,revision).receipt());
            }
        }
    }

    private ReleaseExecutionRevocationReceipt matchRevocation(Stored value,CanonicalMaterial intent) {
        if(value.intent()==null || !intent.digest().equals(value.intent().digest())
                || !Arrays.equals(intent.bytes(),value.intent().bytes())
                || !(value.receipt() instanceof ReleaseExecutionRevocationReceipt))throw failure(Code.KEY_CONFLICT);
        return (ReleaseExecutionRevocationReceipt)value.receipt();
    }

    private Stored readRevocation(Connection c,long factRevision) throws SQLException {
        try(var q=statement(c,"SELECT * FROM cfa_release_admission_policy_fact WHERE scope_id=? AND fact_revision=?")) {
            q.setString(1,scope);q.setLong(2,factRevision);
            try(var r=q.executeQuery()) {
                if(!r.next() || !settings.storageNamespaceRef().equals(r.getString("tenant"))
                        || !"EXECUTION_REVOKE".equals(r.getString("fact_kind")))throw failure(Code.INTEGRITY_FAILURE);
                try {
                    String receiptRef=ref(r.getString("receipt_ref"));
                    var decoded=ManagementCodec.readCommandReceipt(read(c,receiptRef,ReleaseExecutionRevocationReceipt.SCHEMA),receiptRef);
                    if(!(decoded instanceof ReleaseExecutionRevocationReceipt receipt))throw failure(Code.INTEGRITY_FAILURE);
                    var request=new ReleaseExecutionRevocationRequest(r.getLong("expected_execution_revision"),ref(r.getString("release_ref")));
                    var intent=ManagementCodec.revocationIntent(scope,receipt.actor(),request);
                    var resultMaterial=ManagementCodec.revocationResult(receipt.result());
                    var subject=ReleaseExecutionSubject.read(read(c,receipt.result().subjectRef(),ReleaseExecutionSubject.SCHEMA));
                    if(!receipt.domainRef().equals(scope)||!receipt.actor().issuerId().equals(r.getString("actor_issuer"))
                            ||!receipt.actor().subjectId().equals(r.getString("actor_subject"))||!receipt.actor().kind().name().equals(r.getString("actor_kind"))
                            ||!receipt.commandKey().equals(r.getString("command_key"))||!receipt.commandId().equals(r.getString("command_id"))
                            ||!receipt.acceptedAt().equals(r.getTimestamp("recorded_at").toInstant())
                            ||!receipt.intentDigest().equals(intent.digest())||!intent.digest().equals(ref(r.getString("intent_ref")))
                            ||!Arrays.equals(intent.bytes(),read(c,intent.digest(),ManagementCodec.REVOCATION_INTENT_SCHEMA))
                            ||receipt.result().executionRevision()!=r.getLong("execution_revision")
                            ||receipt.result().executionRevision()!=request.expectedExecutionRevision()+1
                            ||!receipt.result().releaseRef().equals(request.releaseRef())||!receipt.resultRef().equals(ref(r.getString("execution_ref")))
                            ||!receipt.resultRef().equals(resultMaterial.digest())
                            ||!Arrays.equals(resultMaterial.bytes(),read(c,resultMaterial.digest(),EXECUTION_RESULT_SCHEMA))
                            ||!subject.digest().equals(receipt.result().subjectRef())||!subject.digest().equals(ref(r.getString("subject_ref")))
                            ||!subject.releaseRef().equals(request.releaseRef())||r.next())throw failure(Code.INTEGRITY_FAILURE);
                    return new Stored(null,intent,receipt);
                }catch(Failure ex){throw ex;}catch(RuntimeException ex){throw failure(Code.INTEGRITY_FAILURE);}
            }
        }
    }

    private static Stored invalidStored(){throw failure(Code.INTEGRITY_FAILURE);}

    private void requireDomain(Connection c) throws SQLException {
        requireDomain(c, "");
    }

    private void requireDomain(Connection c, String lock) throws SQLException {
        try (var query = statement(c,
                "SELECT content_tenant FROM cfa_durable_application_domain WHERE singleton=true AND scope_id=?" + lock)) {
            query.setString(1, scope);
            try (var row = query.executeQuery()) {
                if (!row.next() || !settings.storageNamespaceRef().equals(row.getString(1)) || row.next()) {
                    throw failure(Code.INTEGRITY_FAILURE);
                }
            }
        }
    }

    private Failure missingHead(Connection c) throws SQLException {
        try (var query = statement(c, "SELECT 1 FROM cfa_release_admission_policy_fact WHERE scope_id=? LIMIT 1")) {
            query.setString(1, scope);
            try (var row = query.executeQuery()) {
                return failure(row.next() ? Code.INTEGRITY_FAILURE : Code.UNAVAILABLE);
            }
        }
    }

    private byte[] read(Connection c, String ref, String schema) throws SQLException {
        return PostgresSessionMaterials.read(c, settings, ref, schema);
    }

    private void put(Connection c, CanonicalMaterial material, String schema) throws SQLException {
        PostgresMaterialStorage.put(c, settings.storageNamespaceRef(), settings.materialProtection(),
                digest(material.digest()), schema, material.bytes());
    }

    private static Instant now(Connection c) throws SQLException {
        try (var query = statement(c, "SELECT pg_catalog.clock_timestamp()");
                var row = query.executeQuery()) {
            if (!row.next()) {
                throw failure(Code.INTEGRITY_FAILURE);
            }
            return row.getTimestamp(1).toInstant();
        }
    }

    private static PreparedStatement statement(Connection c, String sql) throws SQLException {
        PreparedStatement statement = c.prepareStatement(sql);
        try {
            statement.setQueryTimeout(10);
            return statement;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                statement.close();
            } catch (SQLException | RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void active(Connection c) throws SQLException {
        if (Objects.requireNonNull(c, "connection").getAutoCommit()) {
            throw new IllegalArgumentException("Policy operation requires a caller-owned transaction");
        }
    }

    private static void writable(Connection c) throws SQLException {
        active(c);
        if (c.isReadOnly()) {
            throw new IllegalArgumentException("Policy operation requires a writable transaction");
        }
    }

    private static void one(int rows) {
        if (rows != 1) {
            throw failure(Code.INTEGRITY_FAILURE);
        }
    }

    private static String digest(String ref) {
        return WireScalars.digest(ref, "materialRef").substring(7);
    }

    private static String ref(String digest) {
        return "sha256:" + Objects.requireNonNull(digest);
    }

    private static Failure failure(Code code) {
        return new Failure(code);
    }
}
