package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ActorRef(String issuerId, String subjectId, Kind kind) {
    /**
     * Declared actor category within the issuer's identity namespace.
     */
    public enum Kind {
        /** Human subject declared by the issuer. */
        HUMAN,
        /** Service subject declared by the issuer. */
        SERVICE
    }

    /**
     * Validates an actor reference without authenticating its asserted identity.
     *
     * @param issuerId opaque identity of the issuing authority
     * @param subjectId opaque subject identity within that issuer
     * @param kind declared human or service category
     */
    public ActorRef {
        issuerId = WireScalars.opaqueRef(issuerId, "issuerId");
        subjectId = WireScalars.opaqueRef(subjectId, "subjectId");
        kind = Objects.requireNonNull(kind, "kind");
    }

    /**
     * Decodes canonical actor identity fields and validates their local invariants.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated actor identity fields, without establishing current authority
     */
    public static ActorRef read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ActorRef::from);
    }

    /**
     * Decodes canonical actor identity fields and optionally verifies the retained digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit digest comparison
     * @return validated actor identity fields matching the supplied digest when present
     */
    public static ActorRef read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ActorRef::from);
    }

    static ActorRef from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("issuerId", "subjectId", "kind"));
        return new ActorRef(MaterialValues.string(f.get("issuerId")), MaterialValues.string(f.get("subjectId")),
                MaterialValues.enumeration(f.get("kind"), Kind.class));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("issuerId", issuerId, "subjectId", subjectId, "kind", kind);
    }

    @Override
    public String toString() {
        return "ActorRef[redacted]";
    }
}
