package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RunRef(String transactionDomainRef, String runId) {
    /**
     * Names a native Run within its exact transaction domain without granting access to it.
     *
     * @param transactionDomainRef identity of the authority domain that retains this Run
     * @param runId native Run identity interpreted only within that domain
     */
    public RunRef {
        transactionDomainRef = WireScalars.opaqueRef(transactionDomainRef, "transactionDomainRef");
        runId = WireScalars.opaqueRef(runId, "runId");
    }

    /**
     * Reads canonical transaction-domain Run reference bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the transaction-domain Run reference
     * @return the immutable transaction-domain Run reference after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RunRef read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RunRef::from);
    }

    /**
     * Reads and optionally checks the digest of canonical transaction-domain Run reference bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the transaction-domain Run reference
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable transaction-domain Run reference after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RunRef read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RunRef::from);
    }

    static RunRef from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("transactionDomainRef", "runId"));
        return new RunRef(MaterialValues.string(f.get("transactionDomainRef")), MaterialValues.string(f.get("runId")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("transactionDomainRef", transactionDomainRef, "runId", runId);
    }

    @Override
    public String toString() {
        return "RunRef[redacted]";
    }
}
