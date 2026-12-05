package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RuntimeAttestation(String releaseRef, String runtimeDescriptorRef, String compatibilityRef,
        String workerIncarnation, Instant observedAt) implements Material {
    public static final String SCHEMA = "compileflow-agent.runtime-attestation/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Retains the identity references of one observed worker and runtime association.
     *
     * @param releaseRef digest of the Release observed by this worker
     * @param runtimeDescriptorRef digest of the exact observed runtime descriptor
     * @param compatibilityRef digest of the retained qualification decision for that Release and runtime
     * @param workerIncarnation identity of this particular worker incarnation
     * @param observedAt original observation time aligned to microseconds
     */
    public RuntimeAttestation {
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        runtimeDescriptorRef = WireScalars.digest(runtimeDescriptorRef, "runtimeDescriptorRef");
        compatibilityRef = WireScalars.digest(compatibilityRef, "compatibilityRef");
        workerIncarnation = WireScalars.opaqueRef(workerIncarnation, "workerIncarnation");
        observedAt = MaterialValues.instant(observedAt);
    }

    /**
     * Reads canonical worker runtime attestation bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the worker runtime attestation
     * @return the immutable worker runtime attestation after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RuntimeAttestation read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RuntimeAttestation::from);
    }

    /**
     * Reads and optionally checks the digest of canonical worker runtime attestation bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the worker runtime attestation
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable worker runtime attestation after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RuntimeAttestation read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RuntimeAttestation::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static RuntimeAttestation from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "releaseRef", "runtimeDescriptorRef", "compatibilityRef", "workerIncarnation",
                        "observedAt"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new RuntimeAttestation(MaterialValues.string(f.get("releaseRef")),
                MaterialValues.string(f.get("runtimeDescriptorRef")), MaterialValues.string(f.get("compatibilityRef")),
                MaterialValues.string(f.get("workerIncarnation")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("observedAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "releaseRef", releaseRef,
                "runtimeDescriptorRef", runtimeDescriptorRef, "compatibilityRef", compatibilityRef, "workerIncarnation",
                workerIncarnation, "observedAt", observedAt);
    }

    @Override
    public String toString() {
        return "RuntimeAttestation[redacted]";
    }
}
