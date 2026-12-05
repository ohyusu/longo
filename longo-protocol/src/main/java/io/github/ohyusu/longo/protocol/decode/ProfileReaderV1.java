package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.profile.ProfileOffer;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Strict interpretation of the complete current profile contract.
 *
 * <p>This unstable first-party reader checks structure, the selected profile
 * rules and the canonical value digest. A qualification reference remains an
 * unverified reference. No current defaults, authority lookup, I/O, admission,
 * capacity reservation or automatic recovery is performed.</p>
 * @hidden
 */
public final class ProfileReaderV1 {
    private static final Set<String> NONE = Set.of();
    private static final Set<String> WRAPPER = Set.of("value", "digest");
    private static final Set<String> VALUE = Set.of("schemaVersion", "id", "capabilities", "execution", "guarantees",
            "limits", "retention", "controlRecovery", "formats");
    private static final Set<String> OFFER = Set.of("id", "capabilities", "guarantees");
    private static final Set<String> GUARANTEE = Set.of("id", "version");
    private static final Set<String> LOCAL_EXECUTION = Set.of("kind", "authorityIncarnation", "actions");
    private static final Set<String> PG_EXECUTION =
            Set.of("kind", "transactionDomainRef", "actions", "qualificationRef");
    private static final Set<String> LIMITS = Set.of("session", "observation", "materials");
    private static final Set<String> SESSION = Set.of("maxAcceptedTurns", "maxQueuedTurns", "maxActiveTurns",
            "maxInputBytesPerCommand", "maxRetainedInputBytes", "maxAcceptedCommands", "maxExtraCancelCommands",
            "maxInteractionsPerTurn", "maxSessionUpdates", "maxSessionPauseCauses", "maxChildSessions", "maxChildGoals");
    private static final Set<String> OBSERVATION = Set.of("maxPageItems", "maxPageBytes", "snapshotMaxAgeSeconds",
            "cursorMaxAgeSeconds", "maxConcurrentSnapshotsPerOwner");
    private static final Set<String> MATERIALS = Set.of("maxPayloadBytesPerMaterial", "payloadByteMetric");
    private static final Set<String> LOCAL_RETENTION = Set.of("kind", "receiptRetention", "eventRetention",
            "openScopeKeyGc", "parentCreateIndex", "unresolvedRootGc", "erase");
    private static final Set<String> PG_RETENTION = Set.of("kind", "receiptAfterSealSeconds",
            "stableEventAfterSealOrCommitSeconds", "restorePolicy", "openScopeKeyGc", "parentCreateIndex",
            "unresolvedRootGc", "erase");
    private static final Set<String> LOCAL_RECOVERY =
            Set.of("kind", "maxClaimsPerCommand", "applicationBasis", "lateEvidence");
    private static final Set<String> PG_RECOVERY = Set.of("kind", "maxClaimsPerCommand", "claimLeaseSeconds",
            "retryBackoffSeconds", "exhaustion", "applicationBasis", "lateEvidence");
    private static final Set<String> FORMATS = Set.of("wireWriter", "wireReaders", "intentWriter", "intentReaders",
            "profileWriter", "profileReaders", "materialWriters", "materialReaders");

    private ProfileReaderV1() {
    }

    /**
     * Reads an effective wrapper from one bounded complete body.
     * @param bytes original strict UTF-8 JSON
     * @param maxBytes explicit supported transport bound
     * @return immutable value and verified canonical value digest, without qualification
     */
    public static EffectiveProfile readEffective(byte[] bytes, int maxBytes) {
        return readEffective(root(bytes, maxBytes, ProfileReadException.Reason.INVALID_PROFILE));
    }

    /**
     * Reads an already framed effective wrapper, including nested response use.
     * @param wrapper complete object from the strict syntax stage
     * @return immutable profile declaration without authority or execution guarantees
     */
    public static EffectiveProfile readEffective(RawJsonValue.ObjectValue wrapper) {
        Objects.requireNonNull(wrapper, "wrapper");
        EffectiveProfile.Value value;
        String digest;
        try {
            JsonFields.exact(wrapper, WRAPPER, NONE);
            digest = text(wrapper, "digest");
            value = value(object(wrapper, "value"));
        } catch (ProfileReadException failure) {
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new ProfileReadException(ProfileReadException.Reason.INVALID_PROFILE);
        }
        // Value is fully validated and immutable. Only this narrow call verifies
        // the declared digest; neither wrapper bytes nor current defaults enter it.
        try {
            return EffectiveProfile.of(value, digest);
        } catch (IllegalArgumentException failure) {
            throw new ProfileReadException(ProfileReadException.Reason.DIGEST_MISMATCH);
        }
    }

    /**
     * Reads an advertised offer from one bounded complete body.
     * @param bytes original strict UTF-8 JSON
     * @param maxBytes explicit supported transport bound
     * @return immutable advertisement, not an effective profile or reservation
     */
    public static ProfileOffer readOffer(byte[] bytes, int maxBytes) {
        return readOffer(root(bytes, maxBytes, ProfileReadException.Reason.INVALID_OFFER));
    }

    /**
     * Reads an advertisement while retaining unknown profile/guarantee identifiers and guarantee order.
     * Capabilities use a closed vocabulary and must be unique and canonically ordered.
     * @param offer complete object from the strict syntax stage
     * @return immutable advertisement, without claiming support for its identifiers
     */
    public static ProfileOffer readOffer(RawJsonValue.ObjectValue offer) {
        Objects.requireNonNull(offer, "offer");
        try {
            JsonFields.exact(offer, OFFER, NONE);
            return ProfileOffer.of(text(offer, "id"), capabilities(offer), guarantees(offer));
        } catch (ProfileReadException failure) {
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new ProfileReadException(ProfileReadException.Reason.INVALID_OFFER);
        }
    }

    private static RawJsonValue.ObjectValue root(byte[] bytes, int maxBytes, ProfileReadException.Reason invalid) {
        try {
            return StrictJsonReader.read(bytes, maxBytes).root();
        } catch (WireDecodeException failure) {
            throw new ProfileReadException(
                    failure.reason() == WireDecodeException.Reason.BYTE_LIMIT ? ProfileReadException.Reason.BYTE_LIMIT : invalid);
        }
    }

    private static EffectiveProfile.Value value(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, VALUE, Set.of("contextCapabilities"));
        String id = text(value, "id");
        if (!"cfa.effective-profile/1".equals(text(value, "schemaVersion"))
                || !Set.of("local-owner-session", "pg-session", "pg-trusted-write").contains(id)) {
            throw new ProfileReadException(ProfileReadException.Reason.UNSUPPORTED_PROFILE);
        }
        return EffectiveProfile.Value.of(id, capabilities(value), execution(object(value, "execution")), guarantees(value),
                limits(object(value, "limits")), retention(object(value, "retention")),
                recovery(object(value, "controlRecovery")), formats(object(value, "formats")),
                JsonFields.optional(value, "contextCapabilities").map(raw -> contextCapabilities(JsonFields.object(raw))));
    }

    private static List<EffectiveProfile.Capability> capabilities(RawJsonValue.ObjectValue parent) {
        var names = strings(parent, "capabilities", EffectiveProfile.Capability.values().length);
        var result = new ArrayList<EffectiveProfile.Capability>(names.size());
        for (String name : names) {
            try {
                result.add(EffectiveProfile.Capability.valueOf(name));
            } catch (IllegalArgumentException unsupported) {
                throw new ProfileReadException(ProfileReadException.Reason.UNSUPPORTED_PROFILE);
            }
        }
        return List.copyOf(result);
    }

    private static EffectiveProfile.ContextCapabilities contextCapabilities(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("schemaVersion", "policies", "maxConcurrentExecutionsPerRun"), NONE);
        constant(value, "schemaVersion", EffectiveProfile.ContextCapabilities.SCHEMA);
        var rawPolicies = JsonFields.array(JsonFields.required(value, "policies"));
        if (rawPolicies.elements().isEmpty() || rawPolicies.elements().size() > 16) throw JsonFields.invalid();
        var policies = new ArrayList<EffectiveProfile.ContextPolicy>();
        for (var raw : rawPolicies.elements()) {
            var policy = JsonFields.object(raw);
            JsonFields.exact(policy, Set.of("kind", "policyId"), NONE);
            policies.add(new EffectiveProfile.ContextPolicy(
                    ContextPreparationRequest.Kind.valueOf(text(policy, "kind")),
                    text(policy, "policyId")));
        }
        return new EffectiveProfile.ContextCapabilities(policies, positive(value, "maxConcurrentExecutionsPerRun"));
    }

    private static List<GuaranteeRef> guarantees(RawJsonValue.ObjectValue parent) {
        RawJsonValue.ArrayValue array = JsonFields.array(JsonFields.required(parent, "guarantees"));
        if (array.elements().size() > 64) {
            throw JsonFields.invalid();
        }
        List<GuaranteeRef> result = new ArrayList<>(array.elements().size());
        for (RawJsonValue raw : array.elements()) {
            RawJsonValue.ObjectValue item = JsonFields.object(raw);
            JsonFields.exact(item, GUARANTEE, NONE);
            result.add(GuaranteeRef.of(text(item, "id"), positive(item, "version")));
        }
        return List.copyOf(result);
    }

    private static EffectiveProfile.Execution execution(RawJsonValue.ObjectValue value) {
        String kind = text(value, "kind");
        if (kind.equals("PROCESS_LOCAL")) {
            JsonFields.exact(value, LOCAL_EXECUTION, NONE);
            return EffectiveProfile.LocalExecution.of(text(value, "authorityIncarnation"), actions(value));
        }
        if (kind.equals("POSTGRES_SAME_TRANSACTION_DOMAIN")) {
            JsonFields.exact(value, PG_EXECUTION, NONE);
            return EffectiveProfile.PgExecution.of(text(value, "transactionDomainRef"), actions(value),
                    text(value, "qualificationRef"));
        }
        throw JsonFields.invalid();
    }

    private static List<EffectiveProfile.Action> actions(RawJsonValue.ObjectValue parent) {
        List<String> values = strings(parent, "actions", EffectiveProfile.Action.values().length);
        List<EffectiveProfile.Action> actions = new ArrayList<>(values.size());
        for (String value : values) {
            actions.add(EffectiveProfile.Action.valueOf(value));
        }
        return List.copyOf(actions);
    }

    private static EffectiveProfile.Limits limits(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, LIMITS, Set.of("memory", "context", "forks"));
        RawJsonValue.ObjectValue session = object(value, "session");
        JsonFields.exact(session, SESSION, NONE);
        EffectiveProfile.SessionLimits sessionLimits = EffectiveProfile.SessionLimits.of(positive(session,
                        "maxAcceptedTurns"), positive(session, "maxQueuedTurns"), positive(session, "maxActiveTurns"),
                positive(session, "maxInputBytesPerCommand"), positive(session, "maxRetainedInputBytes"),
                positive(session, "maxAcceptedCommands"), wide(session, "maxExtraCancelCommands"),
                wide(session, "maxInteractionsPerTurn"), wide(session, "maxSessionUpdates"),
                wide(session, "maxSessionPauseCauses"),
                wide(session, "maxChildSessions"),
                wide(session, "maxChildGoals"));
        RawJsonValue.ObjectValue observation = object(value, "observation");
        JsonFields.exact(observation, OBSERVATION, NONE);
        EffectiveProfile.ObservationLimits observationLimits = EffectiveProfile.ObservationLimits.of(positive(observation,
                        "maxPageItems"), positive(observation, "maxPageBytes"),
                positive(observation, "snapshotMaxAgeSeconds"), positive(observation, "cursorMaxAgeSeconds"),
                positive(observation, "maxConcurrentSnapshotsPerOwner"));
        RawJsonValue.ObjectValue material = object(value, "materials");
        JsonFields.exact(material, MATERIALS, NONE);
        constant(material, "payloadByteMetric", "UTF8_CANONICAL_SCHEMA_BYTES");
        return EffectiveProfile.Limits.of(sessionLimits, observationLimits,
                EffectiveProfile.MaterialLimits.of(positive(material, "maxPayloadBytesPerMaterial")),JsonFields.optional(value,"memory").map(x->{var m=JsonFields.object(x);JsonFields.exact(m,Set.of("maxClaims","maxClaimRevisions","maxSources","maxSourcesPerClaim","maxClaimTextBytes","maxRetainedClaimTextBytes","maxContributions","maxSourceRevocations","maxAdmittedObservationBytes","maxRetainedDependencyReferences","maxRetainedEvidenceBytesPerSession","maxStepEvidenceBytes","maxMessageLineageBytes"),NONE);return new EffectiveProfile.MemoryLimits(positive(m,"maxClaims"),positive(m,"maxClaimRevisions"),positive(m,"maxSources"),positive(m,"maxSourcesPerClaim"),positive(m,"maxClaimTextBytes"),positive(m,"maxRetainedClaimTextBytes"),positive(m,"maxContributions"),positive(m,"maxSourceRevocations"),positive(m,"maxAdmittedObservationBytes"),positive(m,"maxRetainedDependencyReferences"),positive(m,"maxRetainedEvidenceBytesPerSession"),positive(m,"maxStepEvidenceBytes"),positive(m,"maxMessageLineageBytes"));}),JsonFields.optional(value,"context").map(x->{var c=JsonFields.object(x);JsonFields.exact(c,Set.of("maxPreparations","maxPendingPreparations","maxRetainedCandidateBytes","maxCandidateBytes","maxSourceItems","maxQueryCharacters","maxSummaryCharacters","maxRetrievalItems","maxAdoptionsPerPreparation","maxModelAttemptsPerPreparation"),NONE);return new EffectiveProfile.ContextLimits(positive(c,"maxPreparations"),positive(c,"maxPendingPreparations"),positive(c,"maxRetainedCandidateBytes"),positive(c,"maxCandidateBytes"),positive(c,"maxSourceItems"),positive(c,"maxQueryCharacters"),positive(c,"maxSummaryCharacters"),positive(c,"maxRetrievalItems"),positive(c,"maxAdoptionsPerPreparation"),positive(c,"maxModelAttemptsPerPreparation"));}),JsonFields.optional(value,"forks").map(x->{var f=JsonFields.object(x);JsonFields.exact(f,Set.of("maxDepth","maxSourceFacts","maxSourceMessages","maxSourceBytes"),NONE);return new EffectiveProfile.ForkLimits(positive(f,"maxDepth"),positive(f,"maxSourceFacts"),positive(f,"maxSourceMessages"),positive(f,"maxSourceBytes"));}));
    }

    private static EffectiveProfile.Retention retention(RawJsonValue.ObjectValue value) {
        String kind = text(value, "kind");
        if (kind.equals("OWNER_INCARNATION")) {
            JsonFields.exact(value, LOCAL_RETENTION, NONE);
            constant(value, "receiptRetention", "UNTIL_OWNER_END");
            constant(value, "eventRetention", "UNTIL_OWNER_END");
            retentionConstants(value);
            return EffectiveProfile.LocalRetention.of();
        }
        if (kind.equals("SEALED_SCOPE_MINIMUM")) {
            JsonFields.exact(value, PG_RETENTION, NONE);
            constant(value, "restorePolicy", "NO_SERVING_UNTIL_DEPLOYMENT_REQUALIFIED");
            retentionConstants(value);
            return EffectiveProfile.PgRetention.of(positive(value, "receiptAfterSealSeconds"),
                    positive(value, "stableEventAfterSealOrCommitSeconds"));
        }
        throw JsonFields.invalid();
    }

    private static void retentionConstants(RawJsonValue.ObjectValue value) {
        constant(value, "openScopeKeyGc", "DISALLOWED");
        constant(value, "parentCreateIndex", "INDEPENDENT_OF_CHILD_PAYLOAD");
        constant(value, "unresolvedRootGc", "BLOCKED");
        constant(value, "erase", "UNSUPPORTED");
    }

    private static EffectiveProfile.ControlRecovery recovery(RawJsonValue.ObjectValue value) {
        String kind = text(value, "kind");
        if (kind.equals("SINGLE_DELIVERY")) {
            JsonFields.exact(value, LOCAL_RECOVERY, NONE);
            constant(value, "maxClaimsPerCommand", "1");
            recoveryConstants(value);
            return EffectiveProfile.LocalControlRecovery.of();
        }
        if (kind.equals("IDEMPOTENT_SAME_TARGET")) {
            JsonFields.exact(value, PG_RECOVERY, NONE);
            constant(value, "exhaustion", "KEEP_UNKNOWN_CLOSE_CLAIMS");
            recoveryConstants(value);
            List<String> raw = strings(value, "retryBackoffSeconds", 31);
            List<Long> backoff = new ArrayList<>(raw.size());
            for (String item : raw) {
                backoff.add(WireScalars.parsePositiveCount(item, "retryBackoffSeconds"));
            }
            return EffectiveProfile.PgControlRecovery.of(positive(value, "maxClaimsPerCommand"),
                    positive(value, "claimLeaseSeconds"), backoff);
        }
        throw JsonFields.invalid();
    }

    private static void recoveryConstants(RawJsonValue.ObjectValue value) {
        constant(value, "applicationBasis", "EXPLICIT_CONTROL_ACK");
        constant(value, "lateEvidence", "REFINE_OR_REPORT_CONFLICT");
    }

    private static EffectiveProfile.Formats formats(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, FORMATS, NONE);
        return EffectiveProfile.Formats.of(text(value, "wireWriter"), strings(value, "wireReaders", 64),
                text(value, "intentWriter"), strings(value, "intentReaders", 64), text(value, "profileWriter"),
                strings(value, "profileReaders", 64), strings(value, "materialWriters", 64),
                strings(value, "materialReaders", 64));
    }

    private static List<String> strings(RawJsonValue.ObjectValue parent, String field, int maxItems) {
        RawJsonValue.ArrayValue array = JsonFields.array(JsonFields.required(parent, field));
        if (array.elements().size() > maxItems) {
            throw JsonFields.invalid();
        }
        List<String> result = new ArrayList<>(array.elements().size());
        for (RawJsonValue raw : array.elements()) {
            result.add(JsonFields.string(raw));
        }
        return List.copyOf(result);
    }

    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue parent, String field) {
        return JsonFields.object(JsonFields.required(parent, field));
    }

    private static String text(RawJsonValue.ObjectValue parent, String field) {
        return JsonFields.string(JsonFields.required(parent, field));
    }

    private static long positive(RawJsonValue.ObjectValue parent, String field) {
        return JsonFields.positiveCount(JsonFields.required(parent, field));
    }

    private static long wide(RawJsonValue.ObjectValue parent, String field) {
        return JsonFields.wideUInt(JsonFields.required(parent, field));
    }

    private static void constant(RawJsonValue.ObjectValue parent, String field, String expected) {
        if (!expected.equals(text(parent, field))) {
            throw JsonFields.invalid();
        }
    }
}
