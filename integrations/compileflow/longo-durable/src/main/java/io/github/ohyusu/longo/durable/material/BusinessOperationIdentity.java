package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * Identity of a business operation and the digest of its original intent. Structural validation does not establish current authority.
 * @hidden
 */
public record BusinessOperationIdentity(BusinessKey identity, String intentRef) {
    /**
     * Associates a target business key with the exact intended operation digest.
     *
     * @param identity target authority, tenant, application, namespace and business key
     * @param intentRef digest of the original operation intent
     */
    public BusinessOperationIdentity {
        identity = Objects.requireNonNull(identity, "identity");
        intentRef = WireScalars.digest(intentRef, "intentRef");
    }

    /**
     * Decodes a target business-key identity and intent digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated operation identity without performing or authorizing the operation
     */
    public static BusinessOperationIdentity read(byte[] bytes) {
        return MaterialValues.read(bytes, null, BusinessOperationIdentity::from);
    }

    /**
     * Decodes a target business-key identity and intent digest and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated operation identity without performing or authorizing the operation
     */
    public static BusinessOperationIdentity read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, BusinessOperationIdentity::from);
    }

    static BusinessOperationIdentity from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("identity", "intentRef"));
        return new BusinessOperationIdentity(BusinessKey.from(f.get("identity")), MaterialValues.string(f.get("intentRef")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("identity", identity, "intentRef", intentRef);
    }

    @Override
    public String toString() {
        return "BusinessOperationIdentity[redacted]";
    }
}
