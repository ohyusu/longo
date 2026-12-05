package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record StepRef(RunRef runRef, String stepId) {
    /**
     * Names one Step within an exact transaction-domain Run.
     *
     * @param runRef native Run reference including its transaction domain
     * @param stepId Step identity interpreted within that Run
     */
    public StepRef {
        runRef = Objects.requireNonNull(runRef, "runRef");
        stepId = WireScalars.opaqueRef(stepId, "stepId");
    }

    /**
     * Reads canonical Run-bound Step reference bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Run-bound Step reference
     * @return the immutable Run-bound Step reference after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static StepRef read(byte[] bytes) {
        return MaterialValues.read(bytes, null, StepRef::from);
    }

    /**
     * Reads and optionally checks the digest of canonical Run-bound Step reference bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Run-bound Step reference
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable Run-bound Step reference after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static StepRef read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, StepRef::from);
    }

    static StepRef from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("runRef", "stepId"));
        return new StepRef(RunRef.from(f.get("runRef")), MaterialValues.string(f.get("stepId")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("runRef", runRef, "stepId", stepId);
    }

    @Override
    public String toString() {
        return "StepRef[redacted]";
    }
}
