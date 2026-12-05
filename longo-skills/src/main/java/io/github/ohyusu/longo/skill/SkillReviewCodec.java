package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.api.wire.*;
import java.time.*;
import java.util.*;
import static io.github.ohyusu.longo.skill.SkillMaterialValues.*;

/**
 * Strict canonical original review materials; it never issues an approval or consults current permissions.
 */
public final class SkillReviewCodec {

    /**
     * Encodes the exact review policy using canonical field and set ordering.
     *
     * @param p original review policy
     * @return canonical policy bytes and their digest
     */
    public static CanonicalMaterial policy(SkillReview.Policy p) {
        return encode(Map.of("schema", SkillReview.Policy.SCHEMA, "id", p.id(), "revision", p.revision(), "requiredChecks", p.requiredChecks().stream().map(Enum::name).sorted().toList(), "permittedReviewers", p.permittedReviewers().stream().sorted(Comparator.comparing(CommandIntentInput.IntentActor::issuerId).thenComparing(CommandIntentInput.IntentActor::subjectId).thenComparing(a -> a.kind().name())).map(SkillMaterialValues::actor).toList(), "maxValidityMicros", Long.toString(SkillReview.micros(p.maxValidity()))));
    }

    /**
     * Reads a policy and rejects extra fields, duplicates or bytes differing from its canonical encoding.
     *
     * @param canonical complete canonical policy bytes
     * @return validated original policy
     */
    public static SkillReview.Policy readPolicy(byte[] canonical) {
        var f = root(canonical, SkillReview.Policy.SCHEMA, "schema", "id", "revision", "requiredChecks", "permittedReviewers", "maxValidityMicros");
        var checks = new HashSet<SkillReview.Check>();
        for (var v : arr(f.get("requiredChecks"))) if (!checks.add(SkillReview.Check.valueOf(str(v))))
            throw new IllegalArgumentException("Duplicate review check");
        var reviewers = new HashSet<CommandIntentInput.IntentActor>();
        for (var v : arr(f.get("permittedReviewers"))) if (!reviewers.add(actor(v)))
            throw new IllegalArgumentException("Duplicate reviewer");
        long us = count(f.get("maxValidityMicros"));
        var result = new SkillReview.Policy(str(f.get("id")), str(f.get("revision")), checks, reviewers, Duration.ofSeconds(us / 1_000_000, (us % 1_000_000) * 1000));
        exact(canonical, policy(result));
        return result;
    }

    /**
     * Encodes the retained review and its exact subject and evidence references.
     *
     * @param r original immutable review evidence
     * @return canonical review bytes and their digest
     */
    public static CanonicalMaterial review(SkillReview r) {
        var s = r.subject();
        var subject = Map.of("snapshotRef", s.snapshotRef(), "reviewPolicyRef", s.reviewPolicyRef(), "loaderArtifactRef", s.loaderArtifactRef(), "loaderEntrypoint", s.loaderEntrypoint(), "loaderAbi", s.loaderAbi(), "runtimeDescriptorRef", s.runtimeDescriptorRef());
        return encode(Map.of("schema", SkillReview.SCHEMA, "reviewId", r.reviewId(), "subject", subject, "reviewer", actor(r.reviewer()), "recordedAt", r.recordedAt().toString(), "validFrom", r.validFrom().toString(), "validUntil", r.validUntil().toString(), "findings", r.findings().stream().map(f -> Map.of("check", f.check().name(), "verdict", f.verdict().name(), "evidence", f.evidence().stream().map(e -> Map.of("digest", e.digest(), "byteLength", Long.toString(e.byteLength()), "mediaType", e.mediaType())).toList())).toList()));
    }

    /**
     * Reads original review evidence and requires exact canonical byte equality.
     *
     * @param canonical complete canonical review bytes
     * @return validated review evidence, without granting current authorization
     */
    public static SkillReview readReview(byte[] canonical) {
        var f = root(canonical, SkillReview.SCHEMA, "schema", "reviewId", "subject", "reviewer", "recordedAt", "validFrom", "validUntil", "findings");
        var s = obj(f.get("subject"), "snapshotRef", "reviewPolicyRef", "loaderArtifactRef", "loaderEntrypoint", "loaderAbi", "runtimeDescriptorRef");
        var subject = new SkillReview.Subject(str(s.get("snapshotRef")), str(s.get("reviewPolicyRef")), str(s.get("loaderArtifactRef")), str(s.get("loaderEntrypoint")), str(s.get("loaderAbi")), str(s.get("runtimeDescriptorRef")));
        var findings = new ArrayList<SkillReview.Finding>();
        for (var v : arr(f.get("findings"))) {
            var x = obj(v, "check", "verdict", "evidence");
            var evidence = new ArrayList<SkillReview.EvidenceRef>();
            for (var b : arr(x.get("evidence"))) {
                var e = obj(b, "digest", "byteLength", "mediaType");
                evidence.add(new SkillReview.EvidenceRef(str(e.get("digest")), count(e.get("byteLength")), str(e.get("mediaType"))));
            }
            findings.add(new SkillReview.Finding(SkillReview.Check.valueOf(str(x.get("check"))), SkillReview.Verdict.valueOf(str(x.get("verdict"))), evidence));
        }
        var r = new SkillReview(str(f.get("reviewId")), subject, actor(f.get("reviewer")), Instant.parse(str(f.get("recordedAt"))), Instant.parse(str(f.get("validFrom"))), Instant.parse(str(f.get("validUntil"))), findings);
        exact(canonical, review(r));
        return r;
    }

    private SkillReviewCodec() {
    }
}
