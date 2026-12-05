package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Unique first-party canonical writer for complete effective profile values.
 * The wrapper and digest are excluded; encoding does not establish qualification.
 * @hidden
 */
public final class ProfileCodec {
    private static final int MAX_BYTES = 1_024 * 1_024;

    private ProfileCodec() {
    }

    /**
     * Encodes the original typed value with exact array order.
     * @param value complete validated profile value
     * @return canonical UTF-8 bytes and their SHA-256 digest
     */
    public static CanonicalMaterial encode(EffectiveProfile.Value value) {
        return new CanonicalMaterial(RestrictedJcs.encode(valueNode(value), MAX_BYTES));
    }

    static RestrictedJcs.Value valueNode(EffectiveProfile.Value value) {
        Objects.requireNonNull(value, "value");
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("schemaVersion", text(value.schemaVersion()));
        fields.put("id", text(value.id()));
        fields.put("capabilities", strings(value.capabilities().stream().map(Enum::name).toList()));
        fields.put("execution", execution(value.execution()));
        List<RestrictedJcs.Value> guarantees = new ArrayList<>();
        for (GuaranteeRef guarantee : value.guarantees()) {
            guarantees.add(RestrictedJcs.object(Map.of("id", text(guarantee.id()), "version", count(guarantee.version()))));
        }
        fields.put("guarantees", RestrictedJcs.array(guarantees));
        fields.put("limits", limits(value.limits()));
        fields.put("retention", retention(value.retention()));
        fields.put("controlRecovery", controlRecovery(value.controlRecovery()));
        fields.put("formats", formats(value.formats()));
        value.contextCapabilities().ifPresent(c -> fields.put("contextCapabilities", contextCapabilities(c)));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value contextCapabilities(EffectiveProfile.ContextCapabilities value) {
        var policies = new ArrayList<RestrictedJcs.Value>();
        for (var policy : value.policies()) {
            policies.add(RestrictedJcs.object(Map.of("kind", text(policy.kind().name()),
                    "policyId", text(policy.policyId()))));
        }
        return RestrictedJcs.object(Map.of("schemaVersion", text(value.schemaVersion()),
                "policies", RestrictedJcs.array(policies),
                "maxConcurrentExecutionsPerRun", count(value.maxConcurrentExecutionsPerRun())));
    }

    private static RestrictedJcs.Value execution(EffectiveProfile.Execution value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("kind", text(value.kind()));
        List<RestrictedJcs.Value> actions = new ArrayList<>();
        for (EffectiveProfile.Action action : value.actions()) {
            actions.add(text(action.name()));
        }
        fields.put("actions", RestrictedJcs.array(actions));
        if (value instanceof EffectiveProfile.LocalExecution local) {
            fields.put("authorityIncarnation", text(local.authorityIncarnation()));
        } else if (value instanceof EffectiveProfile.PgExecution pg) {
            fields.put("transactionDomainRef", text(pg.transactionDomainRef()));
            fields.put("qualificationRef", text(pg.qualificationRef()));
        } else {
            throw new IllegalArgumentException("Unsupported profile execution kind");
        }
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value limits(EffectiveProfile.Limits value) {
        var fields=new LinkedHashMap<String,RestrictedJcs.Value>();fields.put("session",sessionLimits(value.session()));fields.put("observation",observationLimits(value.observation()));fields.put("materials",materialLimits(value.materials()));
        value.forks().ifPresent(v->fields.put("forks",RestrictedJcs.object(Map.of("maxDepth",count(v.maxDepth()),
                "maxSourceFacts",count(v.maxSourceFacts()),"maxSourceMessages",count(v.maxSourceMessages()),"maxSourceBytes",count(v.maxSourceBytes())))));
        value.context().ifPresent(c->{var a=new LinkedHashMap<String,RestrictedJcs.Value>();
            a.put("maxPreparations",count(c.maxPreparations()));a.put("maxPendingPreparations",count(c.maxPendingPreparations()));
            a.put("maxRetainedCandidateBytes",count(c.maxRetainedCandidateBytes()));a.put("maxCandidateBytes",count(c.maxCandidateBytes()));
            a.put("maxSourceItems",count(c.maxSourceItems()));a.put("maxQueryCharacters",count(c.maxQueryCharacters()));
            a.put("maxSummaryCharacters",count(c.maxSummaryCharacters()));a.put("maxRetrievalItems",count(c.maxRetrievalItems()));
            a.put("maxAdoptionsPerPreparation",count(c.maxAdoptionsPerPreparation()));a.put("maxModelAttemptsPerPreparation",count(c.maxModelAttemptsPerPreparation()));
            fields.put("context",RestrictedJcs.object(a));});
        value.memory().ifPresent(m->{var a=new LinkedHashMap<String,RestrictedJcs.Value>();a.put("maxClaims",count(m.maxClaims()));a.put("maxClaimRevisions",count(m.maxClaimRevisions()));a.put("maxSources",count(m.maxSources()));a.put("maxSourcesPerClaim",count(m.maxSourcesPerClaim()));a.put("maxClaimTextBytes",count(m.maxClaimTextBytes()));a.put("maxRetainedClaimTextBytes",count(m.maxRetainedClaimTextBytes()));a.put("maxContributions",count(m.maxContributions()));a.put("maxSourceRevocations",count(m.maxSourceRevocations()));a.put("maxAdmittedObservationBytes",count(m.maxAdmittedObservationBytes()));a.put("maxRetainedDependencyReferences",count(m.maxRetainedDependencyReferences()));a.put("maxRetainedEvidenceBytesPerSession",count(m.maxRetainedEvidenceBytesPerSession()));a.put("maxStepEvidenceBytes",count(m.maxStepEvidenceBytes()));a.put("maxMessageLineageBytes",count(m.maxMessageLineageBytes()));fields.put("memory",RestrictedJcs.object(a));});
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value sessionLimits(EffectiveProfile.SessionLimits value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("maxAcceptedTurns", count(value.maxAcceptedTurns()));
        fields.put("maxQueuedTurns", count(value.maxQueuedTurns()));
        fields.put("maxActiveTurns", count(value.maxActiveTurns()));
        fields.put("maxInputBytesPerCommand", count(value.maxInputBytesPerCommand()));
        fields.put("maxRetainedInputBytes", count(value.maxRetainedInputBytes()));
        fields.put("maxAcceptedCommands", count(value.maxAcceptedCommands()));
        fields.put("maxExtraCancelCommands", count(value.maxExtraCancelCommands()));
        fields.put("maxInteractionsPerTurn", count(value.maxInteractionsPerTurn()));
        fields.put("maxSessionUpdates", count(value.maxSessionUpdates()));
        fields.put("maxSessionPauseCauses", count(value.maxSessionPauseCauses()));
        fields.put("maxChildSessions", count(value.maxChildSessions()));
        fields.put("maxChildGoals", count(value.maxChildGoals()));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value observationLimits(EffectiveProfile.ObservationLimits value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("maxPageItems", count(value.maxPageItems()));
        fields.put("maxPageBytes", count(value.maxPageBytes()));
        fields.put("snapshotMaxAgeSeconds", count(value.snapshotMaxAgeSeconds()));
        fields.put("cursorMaxAgeSeconds", count(value.cursorMaxAgeSeconds()));
        fields.put("maxConcurrentSnapshotsPerOwner", count(value.maxConcurrentSnapshotsPerOwner()));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value materialLimits(EffectiveProfile.MaterialLimits value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("payloadByteMetric", text(value.payloadByteMetric()));
        fields.put("maxPayloadBytesPerMaterial", count(value.maxPayloadBytesPerMaterial()));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value retention(EffectiveProfile.Retention value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("kind", text(value.kind()));
        fields.put("openScopeKeyGc", text(value.openScopeKeyGc()));
        fields.put("parentCreateIndex", text(value.parentCreateIndex()));
        fields.put("unresolvedRootGc", text(value.unresolvedRootGc()));
        fields.put("erase", text(value.erase()));
        if (value instanceof EffectiveProfile.LocalRetention local) {
            fields.put("receiptRetention", text(local.receiptRetention()));
            fields.put("eventRetention", text(local.eventRetention()));
        } else if (value instanceof EffectiveProfile.PgRetention pg) {
            fields.put("receiptAfterSealSeconds", count(pg.receiptAfterSealSeconds()));
            fields.put("stableEventAfterSealOrCommitSeconds", count(pg.stableEventAfterSealOrCommitSeconds()));
            fields.put("restorePolicy", text(pg.restorePolicy()));
        } else {
            throw new IllegalArgumentException("Unsupported profile retention kind");
        }
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value controlRecovery(EffectiveProfile.ControlRecovery value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("kind", text(value.kind()));
        fields.put("maxClaimsPerCommand", count(value.maxClaimsPerCommand()));
        fields.put("applicationBasis", text(value.applicationBasis()));
        fields.put("lateEvidence", text(value.lateEvidence()));
        if (value instanceof EffectiveProfile.PgControlRecovery pg) {
            fields.put("claimLeaseSeconds", count(pg.claimLeaseSeconds()));
            List<RestrictedJcs.Value> backoffs = new ArrayList<>();
            for (long seconds : pg.retryBackoffSeconds()) {
                backoffs.add(count(seconds));
            }
            fields.put("retryBackoffSeconds", RestrictedJcs.array(backoffs));
            fields.put("exhaustion", text(pg.exhaustion()));
        } else if (!(value instanceof EffectiveProfile.LocalControlRecovery)) {
            throw new IllegalArgumentException("Unsupported profile recovery kind");
        }
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value formats(EffectiveProfile.Formats value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("wireWriter", text(value.wireWriter()));
        fields.put("wireReaders", strings(value.wireReaders()));
        fields.put("intentWriter", text(value.intentWriter()));
        fields.put("intentReaders", strings(value.intentReaders()));
        fields.put("profileWriter", text(value.profileWriter()));
        fields.put("profileReaders", strings(value.profileReaders()));
        fields.put("materialWriters", strings(value.materialWriters()));
        fields.put("materialReaders", strings(value.materialReaders()));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value strings(List<String> values) {
        List<RestrictedJcs.Value> result = new ArrayList<>();
        for (String value : values) {
            result.add(text(value));
        }
        return RestrictedJcs.array(result);
    }

    private static RestrictedJcs.Value count(long value) {
        return text(Long.toString(value));
    }

    private static RestrictedJcs.Value text(String value) {
        return RestrictedJcs.string(value);
    }
}
