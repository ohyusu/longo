package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SkillReviewTest {
    static final CommandIntentInput.IntentActor REVIEWER = new CommandIntentInput.IntentActor("host", "reviewer", CommandIntentInput.ActorKind.HUMAN);
    static final String REF = "sha256:" + "1".repeat(64);
    static final Instant FROM = Instant.parse("2026-10-27T00:00:00.123456Z");
    static final SkillReview.Policy POLICY = new SkillReview.Policy("skill-policy", "v1", EnumSet.allOf(SkillReview.Check.class), Set.of(REVIEWER), Duration.ofHours(1));

    @Test void exactReviewAndPolicyRoundTripWithExclusiveExpiry() {
        var policyBytes = SkillReviewCodec.policy(POLICY);
        assertEquals(POLICY, SkillReviewCodec.readPolicy(policyBytes.bytes()));
        var review = review(POLICY, findings());
        var encoded = SkillReviewCodec.review(review);
        assertEquals(review, SkillReviewCodec.readReview(encoded.bytes()));
        assertTrue(review.satisfies(POLICY));
        assertFalse(review.contains(FROM.minusNanos(1)));
        assertTrue(review.contains(FROM));
        assertTrue(review.contains(review.validUntil().minusNanos(1)));
        assertFalse(review.contains(review.validUntil()));
        assertFalse(new String(encoded.bytes(), StandardCharsets.UTF_8).contains("releaseRef"));
        assertThrows(IllegalArgumentException.class, () -> new SkillReview("review", review.subject(), REVIEWER, FROM, FROM.plusNanos(1), review.validUntil(), findings()));
        assertThrows(IllegalArgumentException.class, () -> new SkillReview("review", review.subject(), REVIEWER, FROM.plusSeconds(1), FROM, review.validUntil(), findings()));
    }

    @Test void exactPolicyReviewerAndFindingsAreRequiredButValuesDoNotGrantTrust() {
        var review = review(POLICY, findings());
        var other = new SkillReview.Policy("skill-policy", "v2", POLICY.requiredChecks(), POLICY.permittedReviewers(), POLICY.maxValidity());
        assertFalse(review.satisfies(other));
        var unauthorized = new SkillReview("review", review.subject(), new CommandIntentInput.IntentActor("elsewhere", "reviewer", CommandIntentInput.ActorKind.HUMAN), FROM, FROM, FROM.plusSeconds(60), findings());
        assertFalse(unauthorized.satisfies(POLICY));
        for(var verdict : List.of(SkillReview.Verdict.FAIL, SkillReview.Verdict.NOT_RUN)) {
            var values = new ArrayList<>(findings());
            values.set(0, new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT, verdict, List.of()));
            assertFalse(review(POLICY, values).satisfies(POLICY));
        }
        var tooLong = new SkillReview("review", review.subject(), REVIEWER, FROM, FROM, FROM.plusSeconds(3601), findings());
        assertFalse(tooLong.satisfies(POLICY));
        var secondSubject = new SkillReview.Subject("sha256:" + "2".repeat(64), review.subject().reviewPolicyRef(), REF, "Loader", "abi1", REF);
        assertNotEquals(SkillReviewCodec.review(review).digest(), SkillReviewCodec.review(new SkillReview("review", secondSubject, REVIEWER, FROM, FROM, FROM.plusSeconds(60), findings())).digest());
        // Structural policy matching deliberately cannot authenticate the claimed reviewer or source origin.
        assertTrue(review.satisfies(POLICY));
    }

    @Test void rejectsAmbiguousWireAndMismatchedEvidenceClosureDescriptors() {
        var review = review(POLICY, findings());
        String wire = new String(SkillReviewCodec.review(review).bytes(), StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, () -> SkillReviewCodec.readReview(wire.replace("\"verdict\":\"PASS\"", "\"verdict\":\"APPROVED\"").getBytes(StandardCharsets.UTF_8)));
        assertThrows(RuntimeException.class, () -> SkillReviewCodec.readReview(wire.replace("\"reviewId\":", "\"unknown\":true,\"reviewId\":").getBytes(StandardCharsets.UTF_8)));
        assertThrows(RuntimeException.class, () -> SkillReviewCodec.readReview((wire + " ").getBytes(StandardCharsets.UTF_8)));
        var first = new SkillReview.EvidenceRef(REF, 1, "text/plain");
        var different = new SkillReview.EvidenceRef(REF, 2, "text/plain");
        assertThrows(IllegalArgumentException.class, () -> review(POLICY, List.of(new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT, SkillReview.Verdict.PASS, List.of(first)), new SkillReview.Finding(SkillReview.Check.CONTENT_SCAN, SkillReview.Verdict.PASS, List.of(different)))));
        assertThrows(IllegalArgumentException.class, () -> new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT, SkillReview.Verdict.PASS, List.of()));
    }

    @Test void enforcesDistinctEvidenceBytesReferenceCountAndActualCanonicalLimit() {
        var evidence = new ArrayList<SkillReview.EvidenceRef>();
        for(int i=0;i<5;i++) evidence.add(new SkillReview.EvidenceRef("sha256:" + String.format("%064x", i), 1_048_576, "application/octet-stream"));
        assertThrows(IllegalArgumentException.class, () -> review(POLICY, List.of(new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT, SkillReview.Verdict.PASS, evidence))));
        var refs = new ArrayList<SkillReview.EvidenceRef>();
        for(int i=0;i<64;i++) refs.add(new SkillReview.EvidenceRef("sha256:" + String.format("%064x", i), 1, "application/octet-stream"));
        var two = List.of(new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT, SkillReview.Verdict.PASS, refs), new SkillReview.Finding(SkillReview.Check.CONTENT_SCAN, SkillReview.Verdict.PASS, List.of(refs.get(0))));
        assertThrows(IllegalArgumentException.class, () -> review(POLICY, two));
        var maximumRefs = review(POLICY, List.of(new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT, SkillReview.Verdict.PASS, refs)));
        assertTrue(SkillReviewCodec.review(maximumRefs).byteLength() < 262_144);
        assertThrows(IllegalArgumentException.class, () -> SkillReviewCodec.readReview(new byte[262_145]));
    }

    static SkillReview review(SkillReview.Policy policy, List<SkillReview.Finding> findings) {
        return new SkillReview("review", new SkillReview.Subject(REF, SkillReviewCodec.policy(policy).digest(), REF, "Loader", "abi1", REF), REVIEWER, FROM, FROM, FROM.plusSeconds(60), findings);
    }
    static List<SkillReview.Finding> findings() {
        return Arrays.stream(SkillReview.Check.values()).map(c -> new SkillReview.Finding(c, SkillReview.Verdict.PASS, List.of(new SkillReview.EvidenceRef(REF, 1, "text/plain")))).toList();
    }
}
