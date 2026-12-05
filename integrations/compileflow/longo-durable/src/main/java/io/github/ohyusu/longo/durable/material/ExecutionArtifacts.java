package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ExecutionArtifacts(List<ArtifactReference> classpath, ImplementationDescriptor entrypoint, PlatformRequirements platform) {
    public String kind() {
        return "JVM_CLASSPATH_LOCK_V1";
    }

    /**
     * Retains an immutable ordered JVM classpath and its declared entry point and platform.
     *
     * @param classpath nonempty artifact list in execution classpath order
     * @param entrypoint implementation selected as the execution entry point
     * @param platform required Java, operating-system and architecture metadata
     */
    public ExecutionArtifacts {
        classpath = MaterialValues.list(classpath, 1, 512, false, item -> Objects.requireNonNull(item, "item"));
        entrypoint = Objects.requireNonNull(entrypoint, "entrypoint");
        platform = Objects.requireNonNull(platform, "platform");
    }

    /**
     * Decodes a locked JVM classpath description.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated artifact metadata in original classpath order, without loading code
     */
    public static ExecutionArtifacts read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ExecutionArtifacts::from);
    }

    /**
     * Decodes a locked JVM classpath description and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated artifact metadata in original classpath order, without loading code
     */
    public static ExecutionArtifacts read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ExecutionArtifacts::from);
    }

    static ExecutionArtifacts from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("kind", "classpath", "entrypoint", "platform"));
        MaterialValues.same("JVM_CLASSPATH_LOCK_V1", MaterialValues.string(f.get("kind")), "kind");
        return new ExecutionArtifacts(MaterialValues.array(f.get("classpath"), false, item -> ArtifactReference.from(item)),
                ImplementationDescriptor.from(f.get("entrypoint")), PlatformRequirements.from(f.get("platform")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "JVM_CLASSPATH_LOCK_V1", "classpath", classpath, "entrypoint", entrypoint,
                "platform", platform);
    }

    @Override
    public String toString() {
        return "ExecutionArtifacts[redacted]";
    }
}
