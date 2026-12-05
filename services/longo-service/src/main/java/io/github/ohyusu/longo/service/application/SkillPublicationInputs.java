package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.skill.*;
import java.util.*;

/** Exact declarative Skill bytes and review inputs. Construction validates identity, not qualification. */
public final class SkillPublicationInputs {
    /** Fixed first-party loader ABI used by this author. */
    public static final String LOADER_ABI = "cfa.skill-loader.v1";
    private final SkillSnapshot snapshot;
    private final SkillReview.Policy policy;
    private final SkillReview review;
    private final Map<String, byte[]> evidence;

    /**
     * Captures exact reviewed materials without granting execution or current authority.
     * @param snapshot independently authored package snapshot
     * @param policy exact review policy
     * @param review fixed review satisfying that policy
     * @param evidence exact union of all review evidence bytes
     */
    public SkillPublicationInputs(SkillSnapshot snapshot, SkillReview.Policy policy, SkillReview review,
            Map<String, byte[]> evidence) {
        this.snapshot = Objects.requireNonNull(snapshot);
        this.policy = Objects.requireNonNull(policy);
        this.review = Objects.requireNonNull(review);
        if (snapshot.origin().kind() != SkillSnapshot.Origin.Kind.INDEPENDENT_AUTHORED
                || !review.subject().snapshotRef().equals(snapshot.manifest().digest())
                || !review.subject().reviewPolicyRef().equals(SkillReviewCodec.policy(policy).digest())
                || !review.subject().loaderEntrypoint().equals(SkillLoader.class.getName())
                || !review.subject().loaderAbi().equals(LOADER_ABI) || !review.satisfies(policy)) throw invalid();
        Map<String, SkillReview.EvidenceRef> required = new TreeMap<>();
        review.findings().forEach(f -> f.evidence().forEach(ref -> {
            SkillReview.EvidenceRef old = required.putIfAbsent(ref.digest(), ref);
            if (old != null && !old.equals(ref)) throw invalid();
        }));
        if (!required.keySet().equals(Objects.requireNonNull(evidence).keySet())) throw invalid();
        Map<String, byte[]> copy = new TreeMap<>();
        long total = 0;
        for (var e : required.entrySet()) {
            byte[] owned = Objects.requireNonNull(evidence.get(e.getKey())).clone();
            total = Math.addExact(total, owned.length);
            if (owned.length != e.getValue().byteLength() || total > 4_194_304L
                    || !e.getKey().equals(digest(owned))) throw invalid();
            copy.put(e.getKey(), owned);
        }
        this.evidence = Collections.unmodifiableMap(copy);
    }
    /** @return fixed snapshot */
    public SkillSnapshot snapshot() { return snapshot; }
    /** @return fixed review policy */
    public SkillReview.Policy reviewPolicy() { return policy; }
    /** @return original review */
    public SkillReview review() { return review; }
    /** @return defensive copies of original evidence */
    public Map<String, byte[]> evidence() {
        Map<String, byte[]> copy = new TreeMap<>(); evidence.forEach((k,v) -> copy.put(k,v.clone())); return Map.copyOf(copy);
    }
    /**
     * Reads only the explicitly declared Skill attachment closure of an exact Release.
     * @param release original typed Release
     * @param closure original retained content
     * @return validated materials; no current qualification is implied
     */
    public static SkillPublicationInputs read(ReleaseManifest release, Map<String, byte[]> closure) {
        SkillMaterials m = release.policies().skillMaterials().orElseThrow(SkillPublicationInputs::invalid);
        PolicyBinding loader = release.policies().skills().orElseThrow(SkillPublicationInputs::invalid);
        Map<String, byte[]> chunks = new TreeMap<>();
        for (Blob b : m.chunks()) chunks.put(b.digest(), readBlob(b,closure));
        SkillSnapshot snapshot = SkillSnapshotCodec.read(readBlob(loader.configuration().content(),closure), chunks);
        SkillReview.Policy policy = SkillReviewCodec.readPolicy(readBlob(m.reviewPolicy().content(),closure));
        SkillReview review = SkillReviewCodec.readReview(readBlob(m.review().content(),closure));
        Map<String, byte[]> evidence = new TreeMap<>();
        for (Blob b : m.evidence()) evidence.put(b.digest(),readBlob(b,closure));
        SkillPublicationInputs result = new SkillPublicationInputs(snapshot,policy,review,evidence);
        ArtifactReference artifact = release.executionArtifacts().classpath().stream()
                .filter(a -> a.artifactId().equals(loader.implementation().artifactId())).findFirst().orElseThrow(SkillPublicationInputs::invalid);
        if (!loader.implementation().entrypoint().equals(SkillLoader.class.getName())
                || !loader.implementation().abi().equals(LOADER_ABI)
                || !review.subject().loaderArtifactRef().equals(artifact.content().digest())) throw invalid();
        Map<String,SkillReview.EvidenceRef> refs = new TreeMap<>();
        review.findings().forEach(f -> f.evidence().forEach(e -> refs.put(e.digest(),e)));
        for (Blob b : m.evidence()) {
            var ref=refs.get(b.digest());
            if(ref==null || ref.byteLength()!=b.byteLength() || !ref.mediaType().equals(b.mediaType())) throw invalid();
        }
        return result;
    }
    private static byte[] readBlob(Blob blob,Map<String,byte[]> closure) {
        byte[] source=closure.get(blob.digest()); if(source==null) throw invalid(); byte[] owned=source.clone();
        if(owned.length!=blob.byteLength() || !digest(owned).equals(blob.digest())) throw invalid(); return owned;
    }
    private static String digest(byte[] b) { return "sha256:"+EvidenceDigests.sha256(b); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Exact reviewed Skill materials are unavailable or inconsistent"); }
    @Override public String toString() { return "SkillPublicationInputs[redacted]"; }
}
