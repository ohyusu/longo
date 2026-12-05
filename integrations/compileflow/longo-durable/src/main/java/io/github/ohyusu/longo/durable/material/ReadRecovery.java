package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ReadRecovery(long maxAttempts) {
    public String kind() {
        return "RETRY_READ_OBSERVATION";
    }

    public String replaySemantics() {
        return "NEW_OBSERVATION_RETAIN_ADOPTED_BYTES";
    }

    /**
     * Retains the read-only retry bound; adopted observation bytes remain fixed.
     *
     * @param maxAttempts positive maximum number of read attempts permitted by this declaration
     */
    public ReadRecovery {
        maxAttempts = WireScalars.positiveCount(maxAttempts, "maxAttempts");
    }

    /**
     * Reads canonical read-observation recovery declaration bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the read-observation recovery declaration
     * @return the immutable read-observation recovery declaration after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static ReadRecovery read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ReadRecovery::from);
    }

    /**
     * Reads and optionally checks the digest of canonical read-observation recovery declaration bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the read-observation recovery declaration
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable read-observation recovery declaration after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static ReadRecovery read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ReadRecovery::from);
    }

    static ReadRecovery from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("kind", "maxAttempts", "replaySemantics"));
        MaterialValues.same("RETRY_READ_OBSERVATION", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("NEW_OBSERVATION_RETAIN_ADOPTED_BYTES", MaterialValues.string(f.get("replaySemantics")),
                "replaySemantics");
        return new ReadRecovery(WireScalars.parsePositiveCount(MaterialValues.string(f.get("maxAttempts")),
                "maxAttempts"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "RETRY_READ_OBSERVATION", "maxAttempts", maxAttempts, "replaySemantics",
                "NEW_OBSERVATION_RETAIN_ADOPTED_BYTES");
    }

    @Override
    public String toString() {
        return "ReadRecovery[redacted]";
    }
}
