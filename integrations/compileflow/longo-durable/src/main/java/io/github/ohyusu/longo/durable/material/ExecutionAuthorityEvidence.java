package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ExecutionAuthorityEvidence(RunRef runRef, String effectId, String attemptId,
        String invocationAuthorityRef) {
    public String kind() {
        return "CF_VALIDATED_EFFECT_ATTEMPT";
    }

    /**
     * Validates the identifiers retained for one Compileflow Effect attempt.
     *
     * @param runRef original Run and transaction-domain identity
     * @param effectId original Effect identity within the Run
     * @param attemptId exact execution attempt identity
     * @param invocationAuthorityRef digest of the retained invocation authority
     */
    public ExecutionAuthorityEvidence {
        runRef = Objects.requireNonNull(runRef, "runRef");
        effectId = MaterialValues.text(effectId, 1, 512, "effectId");
        attemptId = WireScalars.opaqueRef(attemptId, "attemptId");
        invocationAuthorityRef = WireScalars.digest(invocationAuthorityRef, "invocationAuthorityRef");
    }

    /**
     * Decodes retained Effect-attempt authority evidence.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated Run, Effect and attempt references; no active lease is acquired
     */
    public static ExecutionAuthorityEvidence read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ExecutionAuthorityEvidence::from);
    }

    /**
     * Decodes retained Effect-attempt authority evidence and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated Run, Effect and attempt references; no active lease is acquired
     */
    public static ExecutionAuthorityEvidence read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ExecutionAuthorityEvidence::from);
    }

    static ExecutionAuthorityEvidence from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("kind", "runRef", "effectId", "attemptId", "invocationAuthorityRef"));
        MaterialValues.same("CF_VALIDATED_EFFECT_ATTEMPT", MaterialValues.string(f.get("kind")), "kind");
        return new ExecutionAuthorityEvidence(RunRef.from(f.get("runRef")), MaterialValues.string(f.get("effectId")),
                MaterialValues.string(f.get("attemptId")), MaterialValues.string(f.get("invocationAuthorityRef")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "CF_VALIDATED_EFFECT_ATTEMPT", "runRef", runRef, "effectId", effectId,
                "attemptId", attemptId, "invocationAuthorityRef", invocationAuthorityRef);
    }

    @Override
    public String toString() {
        return "ExecutionAuthorityEvidence[redacted]";
    }
}
