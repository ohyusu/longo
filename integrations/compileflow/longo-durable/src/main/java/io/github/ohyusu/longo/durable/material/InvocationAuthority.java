package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record InvocationAuthority(OccurrenceRef occurrenceRef, String leaseTokenFingerprint, long dispatchAttemptNo,
        Instant claimAuthorityTime, Instant leaseUntilAtClaim, Instant observedBeginInvocationAcceptedAt)
        implements Material {
    public static final String SCHEMA = "compileflow-agent.invocation-authority/v1";

    public String schema() {
        return SCHEMA;
    }

    public String operation() {
        return "DISPATCH";
    }

    public String basis() {
        return "CONFIRMED_LEASE_AND_BEGIN_INVOCATION";
    }

    /**
     * Validates the original invocation evidence and requires the claim time to precede its lease expiry.
     *
     * @param occurrenceRef original Run and Effect occurrence
     * @param leaseTokenFingerprint digest identifying the claimed lease token without retaining the token
     * @param dispatchAttemptNo positive dispatch attempt number
     * @param claimAuthorityTime authority time of the original claim at microsecond precision
     * @param leaseUntilAtClaim lease expiry observed at that claim
     * @param observedBeginInvocationAcceptedAt observation time of the accepted begin-invocation operation
     */
    public InvocationAuthority {
        occurrenceRef = Objects.requireNonNull(occurrenceRef, "occurrenceRef");
        leaseTokenFingerprint = WireScalars.digest(leaseTokenFingerprint, "leaseTokenFingerprint");
        dispatchAttemptNo = WireScalars.positiveCount(dispatchAttemptNo, "dispatchAttemptNo");
        claimAuthorityTime = MaterialValues.instant(claimAuthorityTime);
        leaseUntilAtClaim = MaterialValues.instant(leaseUntilAtClaim);
        observedBeginInvocationAcceptedAt = MaterialValues.instant(observedBeginInvocationAcceptedAt);
        if (!claimAuthorityTime.isBefore(leaseUntilAtClaim)) {
            throw MaterialValues.invalid("claim lease");
        }
    }

    /**
     * Decodes a retained lease claim and begin-invocation observation.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated evidence of the original invocation; current authority is not renewed
     */
    public static InvocationAuthority read(byte[] bytes) {
        return MaterialValues.read(bytes, null, InvocationAuthority::from);
    }

    /**
     * Decodes a retained lease claim and begin-invocation observation and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated evidence of the original invocation; current authority is not renewed
     */
    public static InvocationAuthority read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, InvocationAuthority::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static InvocationAuthority from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "occurrenceRef", "operation", "leaseTokenFingerprint", "dispatchAttemptNo",
                        "claimAuthorityTime", "leaseUntilAtClaim", "observedBeginInvocationAcceptedAt", "basis"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")),
                "schema");
        MaterialValues.same("DISPATCH", MaterialValues.string(f.get("operation")), "operation");
        MaterialValues.same("CONFIRMED_LEASE_AND_BEGIN_INVOCATION", MaterialValues.string(f.get("basis")), "basis");
        return new InvocationAuthority(OccurrenceRef.from(f.get("occurrenceRef")),
                MaterialValues.string(f.get("leaseTokenFingerprint")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("dispatchAttemptNo")), "dispatchAttemptNo"),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("claimAuthorityTime"))),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("leaseUntilAtClaim"))),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("observedBeginInvocationAcceptedAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "occurrenceRef",
                occurrenceRef, "operation", "DISPATCH", "leaseTokenFingerprint", leaseTokenFingerprint,
                "dispatchAttemptNo", dispatchAttemptNo, "claimAuthorityTime", claimAuthorityTime, "leaseUntilAtClaim",
                leaseUntilAtClaim, "observedBeginInvocationAcceptedAt", observedBeginInvocationAcceptedAt, "basis",
                "CONFIRMED_LEASE_AND_BEGIN_INVOCATION");
    }

    @Override
    public String toString() {
        return "InvocationAuthority[redacted]";
    }
}
