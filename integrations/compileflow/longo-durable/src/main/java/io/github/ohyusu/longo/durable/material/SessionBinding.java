package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record SessionBinding(SessionRef sessionRef, String releaseRef, Map<String, ResourceBinding> resourceBindings,
        Map<String, ResolvedModelBinding> modelBindings, String effectiveProfileDigest, SchemaContent resolvedDefaults,
        Instant boundAt) implements Material {
    public static final String SCHEMA = "compileflow-agent.session-binding/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Freezes the Release and resolved handles chosen for a Session without caching current permissions.
     *
     * @param sessionRef exact scoped Session being bound
     * @param releaseRef digest of the selected Release
     * @param resourceBindings zero through 16 resolved target bindings keyed by published resource slot
     * @param modelBindings one through 16 resolved model bindings keyed by published model slot
     * @param effectiveProfileDigest digest of the exact effective profile selected at binding
     * @param resolvedDefaults schema and content reference for the frozen resolved defaults
     * @param boundAt original binding time aligned to microseconds
     */
    public SessionBinding {
        sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        resourceBindings = MaterialValues.map(resourceBindings, 0, 16);
        modelBindings = MaterialValues.map(modelBindings, 1, 16);
        effectiveProfileDigest = WireScalars.digest(effectiveProfileDigest, "effectiveProfileDigest");
        resolvedDefaults = Objects.requireNonNull(resolvedDefaults, "resolvedDefaults");
        boundAt = MaterialValues.instant(boundAt);
    }

    /**
     * Reads canonical frozen Session binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the frozen Session binding
     * @return the immutable frozen Session binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static SessionBinding read(byte[] bytes) {
        return MaterialValues.read(bytes, null, SessionBinding::from);
    }

    /**
     * Reads and optionally checks the digest of canonical frozen Session binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the frozen Session binding
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable frozen Session binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static SessionBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, SessionBinding::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static SessionBinding from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "sessionRef", "releaseRef", "resourceBindings", "modelBindings",
                        "effectiveProfileDigest", "resolvedDefaults", "boundAt"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new SessionBinding(MaterialValues.sessionRef(f.get("sessionRef")),
                MaterialValues.string(f.get("releaseRef")),
                MaterialValues.dictionary(f.get("resourceBindings"), item -> ResourceBinding.from(item)),
                MaterialValues.dictionary(f.get("modelBindings"), item -> ResolvedModelBinding.from(item)),
                MaterialValues.string(f.get("effectiveProfileDigest")), SchemaContent.from(f.get("resolvedDefaults")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("boundAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "sessionRef", sessionRef,
                "releaseRef", releaseRef, "resourceBindings", resourceBindings, "modelBindings", modelBindings,
                "effectiveProfileDigest", effectiveProfileDigest, "resolvedDefaults", resolvedDefaults, "boundAt",
                boundAt);
    }

    @Override
    public String toString() {
        return "SessionBinding[redacted]";
    }
}
