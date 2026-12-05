package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record OccurrenceRef(RunRef runRef, String effectId) {
    /**
     * Validates the exact Run and Effect identity without normalizing its text.
     *
     * @param runRef original Run and transaction-domain identity
     * @param effectId exact Effect identity within that Run
     */
    public OccurrenceRef {
        runRef = Objects.requireNonNull(runRef, "runRef");
        effectId = MaterialValues.text(effectId, 1, 512, "effectId");
    }

    /**
     * Decodes an exact Run and Effect occurrence reference.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated occurrence identity without acquiring execution authority
     */
    public static OccurrenceRef read(byte[] bytes) {
        return MaterialValues.read(bytes, null, OccurrenceRef::from);
    }

    /**
     * Decodes an exact Run and Effect occurrence reference and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated occurrence identity without acquiring execution authority
     */
    public static OccurrenceRef read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, OccurrenceRef::from);
    }

    static OccurrenceRef from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("runRef", "effectId"));
        return new OccurrenceRef(RunRef.from(f.get("runRef")), MaterialValues.string(f.get("effectId")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("runRef", runRef, "effectId", effectId);
    }

    @Override
    public String toString() {
        return "OccurrenceRef[redacted]";
    }
}
