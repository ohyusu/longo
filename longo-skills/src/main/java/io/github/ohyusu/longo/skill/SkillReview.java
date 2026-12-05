package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.api.wire.*;
import java.time.*;
import java.util.*;

/**
 * Immutable review evidence. Values and PASS findings do not authenticate a reviewer or grant qualification.
 *
 * @param reviewId original review identity
 * @param subject exact snapshot, policy, loader and runtime bindings
 * @param reviewer declared reviewer identity, authenticated separately by the Host
 * @param recordedAt microsecond-aligned recording time, no later than validFrom
 * @param validFrom inclusive start of the recorded validity interval
 * @param validUntil exclusive end of the recorded validity interval
 * @param findings nonempty unique checks with bounded original evidence references
 */
public record SkillReview(String reviewId, Subject subject, CommandIntentInput.IntentActor reviewer, Instant recordedAt, Instant validFrom, Instant validUntil, List<Finding> findings) {

    /**
     * Canonical schema identifier for retained review evidence.
     */
    public static final String SCHEMA = "cfa.skill-review/1";

    /**
     * Review checks whose recorded findings remain separate from Host authorization.
     */
    public enum Check {

        /** Static manifest and package declaration checks. */
        MANIFEST_LINT,
        /** Review of retained package content. */
        CONTENT_SCAN,
        /** Recorded execution-based behavior evaluation. */
        BEHAVIOR_EVALUATION,
        /** Recorded human review of the bound subject. */
        HUMAN_REVIEW
    }

    /**
     * Recorded check outcomes; PASS is evidence, not an authorization grant.
     */
    public enum Verdict {

        /** The check passed with retained evidence. */
        PASS,
        /** The check reported a failure. */
        FAIL,
        /** The check was not executed and has no evidence references. */
        NOT_RUN
    }

    /**
     * Exact immutable materials and loader binding covered by one review.
     *
     * @param snapshotRef digest of the reviewed complete Skill snapshot
     * @param reviewPolicyRef digest of the exact review policy
     * @param loaderArtifactRef digest of the reviewed loader artifact
     * @param loaderEntrypoint reviewed loader entrypoint
     * @param loaderAbi reviewed loader ABI identifier
     * @param runtimeDescriptorRef digest of the reviewed runtime descriptor
     */
    public record Subject(String snapshotRef, String reviewPolicyRef, String loaderArtifactRef, String loaderEntrypoint, String loaderAbi, String runtimeDescriptorRef) {

        /**
         * Validates digest references and bounded loader identifiers.
         *
         * @param snapshotRef digest of the reviewed complete Skill snapshot
         * @param reviewPolicyRef digest of the exact review policy
         * @param loaderArtifactRef digest of the reviewed loader artifact
         * @param loaderEntrypoint reviewed loader entrypoint
         * @param loaderAbi reviewed loader ABI identifier
         * @param runtimeDescriptorRef digest of the reviewed runtime descriptor
         */
        public Subject {
            snapshotRef = SkillMaterialValues.ref(snapshotRef);
            reviewPolicyRef = SkillMaterialValues.ref(reviewPolicyRef);
            loaderArtifactRef = SkillMaterialValues.ref(loaderArtifactRef);
            runtimeDescriptorRef = SkillMaterialValues.ref(runtimeDescriptorRef);
            loaderEntrypoint = SkillMaterialValues.text(loaderEntrypoint, "loaderEntrypoint", 512);
            loaderAbi = SkillMaterialValues.text(loaderAbi, "loaderAbi", 256);
        }
    }

    /**
     * Structural requirements for review evidence; reviewer authentication belongs to the Host.
     *
     * @param id original policy identity
     * @param revision original policy revision
     * @param requiredChecks nonempty set of checks requiring PASS findings
     * @param permittedReviewers nonempty bounded set of declared reviewer identities
     * @param maxValidity positive microsecond-aligned maximum review validity
     */
    public record Policy(String id, String revision, Set<Check> requiredChecks, Set<CommandIntentInput.IntentActor> permittedReviewers, Duration maxValidity) {

        /**
         * Canonical schema identifier for the original review policy.
         */
        public static final String SCHEMA = "cfa.skill-review-policy/1";

        /**
         * Copies the declared sets and validates their bounds and the validity duration.
         *
         * @param id original policy identity
         * @param revision original policy revision
         * @param requiredChecks nonempty set of checks requiring PASS findings
         * @param permittedReviewers nonempty bounded set of declared reviewer identities
         * @param maxValidity positive microsecond-aligned maximum review validity
         */
        public Policy {
            id = WireScalars.opaqueRef(id, "policyId");
            revision = WireScalars.opaqueRef(revision, "policyRevision");
            requiredChecks = Set.copyOf(requiredChecks);
            permittedReviewers = Set.copyOf(permittedReviewers);
            if (requiredChecks.isEmpty() || permittedReviewers.isEmpty() || permittedReviewers.size() > 64)
                throw new IllegalArgumentException("Review policy cardinality");
            Objects.requireNonNull(maxValidity);
            if (maxValidity.isNegative() || maxValidity.isZero() || maxValidity.getNano() % 1000 != 0)
                throw new IllegalArgumentException("Review validity must be positive microseconds");
            micros(maxValidity);
        }

        @Override
        public String toString() {
            return "SkillReviewPolicy[checks=" + requiredChecks.size() + ", reviewers=" + permittedReviewers.size() + "]";
        }
    }

    /**
     * Bounded reference to original review evidence; the referenced bytes are resolved separately.
     *
     * @param digest digest reference to the original evidence bytes
     * @param byteLength declared evidence length from one byte through one MiB
     * @param mediaType bounded evidence media type
     */
    public record EvidenceRef(String digest, long byteLength, String mediaType) {

        /**
         * Validates the evidence digest, declared byte length and media type.
         *
         * @param digest digest reference to the original evidence bytes
         * @param byteLength declared evidence length from one byte through one MiB
         * @param mediaType bounded evidence media type
         */
        public EvidenceRef {
            digest = SkillMaterialValues.ref(digest);
            if (byteLength < 1 || byteLength > 1_048_576)
                throw new IllegalArgumentException("Review evidence byte limit");
            mediaType = SkillMaterialValues.text(mediaType, "mediaType", 128);
        }
    }

    /**
     * One recorded check result and its immutable evidence references.
     *
     * @param check review check being reported
     * @param verdict recorded result of this check
     * @param evidence bounded unique evidence references required for PASS and absent for NOT_RUN
     */
    public record Finding(Check check, Verdict verdict, List<EvidenceRef> evidence) {

        /**
         * Copies evidence and enforces uniqueness, cardinality and verdict consistency.
         *
         * @param check review check being reported
         * @param verdict recorded result of this check
         * @param evidence bounded unique evidence references required for PASS and absent for NOT_RUN
         */
        public Finding {
            Objects.requireNonNull(check);
            Objects.requireNonNull(verdict);
            evidence = List.copyOf(evidence);
            if (evidence.size() > 64 || new HashSet<>(evidence.stream().map(EvidenceRef::digest).toList()).size() != evidence.size())
                throw new IllegalArgumentException("Review finding evidence bound");
            if (verdict == Verdict.PASS && evidence.isEmpty() || verdict == Verdict.NOT_RUN && !evidence.isEmpty())
                throw new IllegalArgumentException("Review verdict evidence mismatch");
        }
    }

    /**
     * Validates original bindings, time ordering and aggregate evidence bounds, then orders findings by check.
     *
     * @param reviewId original review identity
     * @param subject exact snapshot, policy, loader and runtime bindings
     * @param reviewer declared reviewer identity, authenticated separately by the Host
     * @param recordedAt microsecond-aligned recording time, no later than validFrom
     * @param validFrom inclusive start of the recorded validity interval
     * @param validUntil exclusive end of the recorded validity interval
     * @param findings nonempty unique checks with bounded original evidence references
     */
    public SkillReview {
        reviewId = WireScalars.opaqueRef(reviewId, "reviewId");
        Objects.requireNonNull(subject);
        Objects.requireNonNull(reviewer);
        recordedAt = SkillMaterialValues.time(recordedAt);
        validFrom = SkillMaterialValues.time(validFrom);
        validUntil = SkillMaterialValues.time(validUntil);
        if (recordedAt.isAfter(validFrom) || !validFrom.isBefore(validUntil))
            throw new IllegalArgumentException("Review validity interval");
        findings = List.copyOf(findings);
        if (findings.isEmpty() || findings.size() > Check.values().length)
            throw new IllegalArgumentException("Review finding count");
        var checks = new HashSet<Check>();
        var refs = new HashMap<String, EvidenceRef>();
        long total = 0;
        int count = 0;
        for (var f : findings) {
            if (!checks.add(f.check()))
                throw new IllegalArgumentException("Duplicate review check");
            for (var e : f.evidence()) {
                if (++count > 64)
                    throw new IllegalArgumentException("Review evidence reference count");
                var old = refs.putIfAbsent(e.digest(), e);
                if (old != null && !old.equals(e))
                    throw new IllegalArgumentException("Review evidence identity mismatch");
                if (old == null) {
                    total = Math.addExact(total, e.byteLength());
                    if (total > 4L * 1_048_576)
                        throw new IllegalArgumentException("Review evidence aggregate bound");
                }
            }
        }
        findings = findings.stream().sorted(Comparator.comparing(f -> f.check().name())).toList();
    }

    /**
     * Pure structural policy matching; the Host still authenticates the endorsement and current eligibility.
     *
     * @param policy exact policy whose digest, reviewers, checks and validity limit must match
     * @return whether all required structural conditions hold and no finding reports FAIL
     */
    public boolean satisfies(Policy policy) {
        Objects.requireNonNull(policy);
        if (!SkillReviewCodec.policy(policy).digest().equals(subject.reviewPolicyRef()) || !policy.permittedReviewers().contains(reviewer) || Duration.between(validFrom, validUntil).compareTo(policy.maxValidity()) > 0)
            return false;
        for (var check : policy.requiredChecks()) if (findings.stream().noneMatch(f -> f.check() == check && f.verdict() == Verdict.PASS))
            return false;
        return findings.stream().noneMatch(f -> f.verdict() == Verdict.FAIL);
    }

    /**
     * Checks the immutable time interval only; this is not a current authorization decision.
     *
     * @param now instant to compare with the retained validity interval
     * @return whether now is at or after validFrom and before validUntil
     */
    public boolean contains(Instant now) {
        Objects.requireNonNull(now);
        return !now.isBefore(validFrom) && now.isBefore(validUntil);
    }

    static long micros(Duration value) {
        return Math.addExact(Math.multiplyExact(value.getSeconds(), 1_000_000L), value.getNano() / 1000);
    }

    @Override
    public String toString() {
        return "SkillReview[findings=" + findings.size() + "]";
    }
}
