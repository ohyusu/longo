package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.*;

/** Explicit ordinary-byte closure for a reviewed Skill snapshot; it grants no qualification. @hidden */
public record SkillMaterials(List<Blob> chunks, SchemaContent reviewPolicy, SchemaContent review, List<Blob> evidence) {
    public static final String SNAPSHOT_SCHEMA = "cfa.skill-snapshot/1";
    public static final String REVIEW_POLICY_SCHEMA = "cfa.skill-review-policy/1";
    public static final String REVIEW_SCHEMA = "cfa.skill-review/1";

    public SkillMaterials {
        chunks = bounded(chunks, 1, 515, 16L * 1_048_576, 64L * 1_048_576, true);
        reviewPolicy = metadata(reviewPolicy, REVIEW_POLICY_SCHEMA);
        review = metadata(review, REVIEW_SCHEMA);
        evidence = bounded(evidence, 0, 64, 1_048_576, 4L * 1_048_576, false);
    }

    static SchemaContent metadata(SchemaContent content, String schema) {
        Objects.requireNonNull(content);
        if (!content.schemaId().equals(schema) || content.schemaRevision() != 1
                || content.content().byteLength() < 1 || content.content().byteLength() > 262_144
                || !content.content().mediaType().equals("application/json")) {
            throw MaterialValues.invalid("Skill metadata declaration");
        }
        return content;
    }

    private static List<Blob> bounded(List<Blob> supplied, int min, int max, long each, long total, boolean raw) {
        Objects.requireNonNull(supplied);
        if (supplied.size() < min || supplied.size() > max) throw MaterialValues.invalid("Skill closure count");
        var byDigest = new TreeMap<String, Blob>();
        long bytes = 0;
        for (Blob blob : supplied) {
            Objects.requireNonNull(blob);
            bytes = Math.addExact(bytes, blob.byteLength());
            if (blob.byteLength() < 1 || blob.byteLength() > each || bytes > total
                    || raw && !blob.mediaType().equals("application/octet-stream")
                    || byDigest.putIfAbsent(blob.digest(), blob) != null) {
                throw MaterialValues.invalid("Skill closure bounds or duplicate");
            }
            if (byDigest.size() > max) throw MaterialValues.invalid("Skill closure count");
        }
        if (byDigest.size() < min) throw MaterialValues.invalid("Skill closure count");
        return List.copyOf(byDigest.values());
    }

    public static SkillMaterials read(byte[] bytes) { return MaterialValues.read(bytes, null, SkillMaterials::from); }

    static SkillMaterials from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("chunks", "reviewPolicy", "review", "evidence"));
        return new SkillMaterials(MaterialValues.array(f.get("chunks"), false, Blob::from),
                SchemaContent.from(f.get("reviewPolicy")), SchemaContent.from(f.get("review")),
                MaterialValues.array(f.get("evidence"), false, Blob::from));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("chunks", chunks, "reviewPolicy", reviewPolicy, "review", review, "evidence", evidence);
    }

    @Override public String toString() { return "SkillMaterials[redacted]"; }
}
