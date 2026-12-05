package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * Reference to a specific artifact entrypoint and its ABI. Structural validation does not establish current authority.
 * @hidden
 */
public record ImplementationDescriptor(String artifactId, String entrypoint, String abi) {
    public ImplementationDescriptor {
        artifactId = WireScalars.opaqueRef(artifactId, "artifactId");
        entrypoint = MaterialValues.text(entrypoint, 1, 512, "entrypoint");
        abi = WireScalars.opaqueRef(abi, "abi");
    }

    /**
     * Decodes an implementation's artifact, entry point and ABI identifiers.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated implementation metadata without resolving or loading the artifact
     */
    public static ImplementationDescriptor read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ImplementationDescriptor::from);
    }

    /**
     * Decodes an implementation's artifact, entry point and ABI identifiers and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated implementation metadata without resolving or loading the artifact
     */
    public static ImplementationDescriptor read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ImplementationDescriptor::from);
    }

    static ImplementationDescriptor from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("artifactId", "entrypoint", "abi"));
        return new ImplementationDescriptor(MaterialValues.string(f.get("artifactId")), MaterialValues.string(f.get("entrypoint")),
                MaterialValues.string(f.get("abi")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("artifactId", artifactId, "entrypoint", entrypoint, "abi", abi);
    }

    @Override
    public String toString() {
        return "ImplementationDescriptor[redacted]";
    }
}
