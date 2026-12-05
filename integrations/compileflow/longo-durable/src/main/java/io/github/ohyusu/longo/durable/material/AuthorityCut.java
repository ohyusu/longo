package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * Authority observation cut. It carries no user disclosure view or invented commit timestamp.
 * @hidden
 */
public record AuthorityCut(String scope, long revision, Instant observedAt) {
    public AuthorityCut {
        scope = WireScalars.opaqueRef(scope, "scope");
        revision = WireScalars.wideUInt(revision, "revision");
        observedAt = MaterialValues.instant(observedAt);
    }

    /**
     * Decodes canonical authority observation fields and validates their local invariants.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated authority observation fields, without establishing current authority
     */
    public static AuthorityCut read(byte[] bytes) {
        return MaterialValues.read(bytes, null, AuthorityCut::from);
    }

    /**
     * Decodes canonical authority observation fields and optionally verifies the retained digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param digest expected canonical digest reference, or null to omit digest comparison
     * @return validated authority observation fields matching the supplied digest when present
     */
    public static AuthorityCut read(byte[] bytes, String digest) {
        return MaterialValues.read(bytes, digest, AuthorityCut::from);
    }

    static AuthorityCut from(RawJsonValue value) {
        var f = MaterialValues.object(value, Set.of("scope", "revision", "observedAt"));
        return new AuthorityCut(MaterialValues.string(f.get("scope")),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("revision")), "revision"),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("observedAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("scope", scope, "revision", revision, "observedAt", observedAt);
    }

    @Override
    public String toString() {
        return "AuthorityCut[redacted]";
    }
}
