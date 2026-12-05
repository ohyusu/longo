package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.skill.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SkillPublicationInputsTest {
    @TempDir Path temporary;
    static final String REF="sha256:"+"a".repeat(64);
    static final CommandIntentInput.IntentActor AUTHOR=new CommandIntentInput.IntentActor("fixture","reviewer",CommandIntentInput.ActorKind.HUMAN);
    private SkillSnapshot snapshot() throws Exception {
        Path root=Files.createDirectory(temporary.resolve("research"));
        Files.writeString(root.resolve("SKILL.md"),"---\nname: research\ndescription: fixed guidance\nmetadata:\n  version: v1\n---\nOriginal instructions\n");
        Files.createDirectory(root.resolve("references"));Files.writeString(root.resolve("references/evidence.txt"),"original retained reference");
        return SkillSnapshot.capture(List.of(root),Set.of("research"),new SkillSnapshot.Origin(SkillSnapshot.Origin.Kind.INDEPENDENT_AUTHORED,AUTHOR,"source-declaration"));
    }
    static SkillPublicationInputs inputs(SkillSnapshot snapshot) {
        byte[] evidence="fixture performed lint and content scan".getBytes(StandardCharsets.UTF_8);
        String ref="sha256:"+EvidenceDigests.sha256(evidence);
        var policy=new SkillReview.Policy("controlled-fixture","v1",Set.of(SkillReview.Check.MANIFEST_LINT,SkillReview.Check.CONTENT_SCAN),Set.of(AUTHOR),Duration.ofHours(1));
        var subject=new SkillReview.Subject(snapshot.manifest().digest(),SkillReviewCodec.policy(policy).digest(),REF,SkillLoader.class.getName(),SkillPublicationInputs.LOADER_ABI,REF);
        var evidenceRef=new SkillReview.EvidenceRef(ref,evidence.length,"text/plain");
        Instant now=Instant.parse("2026-10-27T00:00:00Z");
        var review=new SkillReview("original-review",subject,AUTHOR,now,now,now.plusSeconds(60),List.of(new SkillReview.Finding(SkillReview.Check.MANIFEST_LINT,SkillReview.Verdict.PASS,List.of(evidenceRef)),new SkillReview.Finding(SkillReview.Check.CONTENT_SCAN,SkillReview.Verdict.PASS,List.of(evidenceRef))));
        return new SkillPublicationInputs(snapshot,policy,review,Map.of(ref,evidence));
    }
    @Test void originalRetainedBytesSurviveAuthorPathReplacementAndOwnedRestoreIsRemoved() throws Exception {
        var inputs=inputs(snapshot());
        Files.writeString(temporary.resolve("research/SKILL.md"),"replacement invalid package");
        Files.delete(temporary.resolve("research/references/evidence.txt"));
        Path owned;
        try(var restored=RestoredSkillPublication.open(inputs)) {
            owned=restored.directory();
            assertEquals("original retained reference",Files.readString(owned.resolve("research/references/evidence.txt")));
            assertTrue(Files.readString(owned.resolve("research/SKILL.md")).contains("Original instructions"));
            assertNotNull(restored.contributor());assertFalse(owned.startsWith(temporary));
        }
        assertFalse(Files.exists(owned));
        assertEquals("replacement invalid package",Files.readString(temporary.resolve("research/SKILL.md")));
    }
    @Test void evidenceIsOwnedAndExactUnionWithoutExtraOrChangedContent() throws Exception {
        var inputs=inputs(snapshot());var bytes=inputs.evidence();String ref=bytes.keySet().iterator().next();
        bytes.get(ref)[0]^=1;
        assertThrows(IllegalArgumentException.class,()->new SkillPublicationInputs(inputs.snapshot(),inputs.reviewPolicy(),inputs.review(),bytes));
        assertNotEquals(bytes.get(ref)[0],inputs.evidence().get(ref)[0]);
        var extra=new HashMap<>(inputs.evidence());extra.put(REF,new byte[]{1});
        assertThrows(IllegalArgumentException.class,()->new SkillPublicationInputs(inputs.snapshot(),inputs.reviewPolicy(),inputs.review(),extra));
    }
    @Test void wrongLoaderOrReviewSubjectCannotBecomeARecoverablePublication() throws Exception {
        var inputs=inputs(snapshot());var old=inputs.review();var sub=old.subject();
        for(var subject:List.of(new SkillReview.Subject(REF,sub.reviewPolicyRef(),sub.loaderArtifactRef(),sub.loaderEntrypoint(),sub.loaderAbi(),REF),
                new SkillReview.Subject(sub.snapshotRef(),sub.reviewPolicyRef(),sub.loaderArtifactRef(),"untrusted.Loader",sub.loaderAbi(),REF),
                new SkillReview.Subject(sub.snapshotRef(),sub.reviewPolicyRef(),sub.loaderArtifactRef(),sub.loaderEntrypoint(),"future-loader",REF))) {
            var changed=new SkillReview(old.reviewId(),subject,old.reviewer(),old.recordedAt(),old.validFrom(),old.validUntil(),old.findings());
            assertThrows(IllegalArgumentException.class,()->new SkillPublicationInputs(inputs.snapshot(),inputs.reviewPolicy(),changed,inputs.evidence()));
        }
        // Structural decode and restoration remain possible after expiry; current authority is a separate boundary.
        assertFalse(inputs.review().contains(Instant.now()));
        try(var restored=RestoredSkillPublication.open(inputs)) { assertNotNull(restored.contributor()); }
    }
}
