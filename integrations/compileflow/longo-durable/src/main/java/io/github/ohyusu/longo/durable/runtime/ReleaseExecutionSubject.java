package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.Arrays;
import java.util.Set;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Exact immutable reviewed subject derived by the trusted Host from retained publication material.
 * Structural construction is not qualification. @hidden */
public record ReleaseExecutionSubject(String releaseRef, String skillsConfigurationRef, String reviewRef,
        String reviewPolicyRef, String runtimeDescriptorRef, Instant validFrom, Instant validUntil) {
    public static final String SCHEMA = "cfa.release-execution-subject/1";
    public ReleaseExecutionSubject {
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        skillsConfigurationRef = WireScalars.digest(skillsConfigurationRef, "skillsConfigurationRef");
        reviewRef = WireScalars.digest(reviewRef, "reviewRef");
        reviewPolicyRef = WireScalars.digest(reviewPolicyRef, "reviewPolicyRef");
        runtimeDescriptorRef = WireScalars.digest(runtimeDescriptorRef, "runtimeDescriptorRef");
        Objects.requireNonNull(validFrom); Objects.requireNonNull(validUntil);
        WireScalars.microInstant(validFrom); WireScalars.microInstant(validUntil);
        if (!validFrom.isBefore(validUntil)) throw new IllegalArgumentException("Empty review interval");
    }
    public CanonicalMaterial material() {
        return InternalMaterialCodec.encode(Map.of("schema", SCHEMA, "releaseRef", releaseRef,
                "skillsConfigurationRef", skillsConfigurationRef, "reviewRef", reviewRef,
                "reviewPolicyRef", reviewPolicyRef, "runtimeDescriptorRef", runtimeDescriptorRef,
                "validFrom", WireScalars.microInstant(validFrom), "validUntil", WireScalars.microInstant(validUntil),
                "sourceKind", "INDEPENDENT_AUTHORED"), 4096);
    }
    public static ReleaseExecutionSubject read(byte[] bytes) {
        byte[] exact=Objects.requireNonNull(bytes).clone();
        var f=StrictJsonReader.read(exact,4096).root().members();
        if(!f.keySet().equals(Set.of("schema","releaseRef","skillsConfigurationRef","reviewRef",
                "reviewPolicyRef","runtimeDescriptorRef","validFrom","validUntil","sourceKind"))
                ||!SCHEMA.equals(text(f.get("schema")))||!"INDEPENDENT_AUTHORED".equals(text(f.get("sourceKind"))))
            throw new IllegalArgumentException("Invalid execution subject");
        var value=new ReleaseExecutionSubject(text(f.get("releaseRef")),text(f.get("skillsConfigurationRef")),
                text(f.get("reviewRef")),text(f.get("reviewPolicyRef")),text(f.get("runtimeDescriptorRef")),
                WireScalars.parseMicroInstant(text(f.get("validFrom"))),WireScalars.parseMicroInstant(text(f.get("validUntil"))));
        if(!Arrays.equals(exact,value.material().bytes()))throw new IllegalArgumentException("Noncanonical execution subject");
        return value;
    }
    private static String text(RawJsonValue value) {
        if(!(value instanceof RawJsonValue.StringValue s))
            throw new IllegalArgumentException("Expected execution subject string");
        return s.value();
    }
    public String digest() { return material().digest(); }
    public boolean validAt(Instant now) { return !now.isBefore(validFrom) && now.isBefore(validUntil); }
    @Override public String toString() { return "ReleaseExecutionSubject[redacted]"; }
}
