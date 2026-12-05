package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record CommandMaterial(CommandRef commandRef, Kind kind, String requestIntentRef, String trustRef,
        String sessionBindingRef, SchemaContent requestContent, Instant acceptedAt, long sourceVisibilityRevision)
        implements Material {
    public static final String SCHEMA = "compileflow-agent.command-material/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Closed set of accepted command material branches.
     */
    public enum Kind {
        /** A command submitting a Turn input. */
        SUBMIT,
        /** A command responding to an existing Interaction. */
        RESPOND
    }

    public String intentVersion() {
        return "cfa.command-intent/1";
    }

    /**
     * Validates the retained command's structural references without establishing acceptance authority.
     *
     * @param commandRef exact accepted command identity
     * @param kind submit or Interaction-response branch
     * @param requestIntentRef digest of the original command intent
     * @param trustRef digest of the command's retained trust evidence
     * @param sessionBindingRef digest of its Session execution binding
     * @param requestContent schema and byte metadata of the original request
     * @param acceptedAt retained acceptance time at microsecond precision
     * @param sourceVisibilityRevision nonnegative visibility revision of the retained source
     */
    public CommandMaterial {
        commandRef = Objects.requireNonNull(commandRef, "commandRef");
        kind = Objects.requireNonNull(kind, "kind");
        requestIntentRef = WireScalars.digest(requestIntentRef, "requestIntentRef");
        trustRef = WireScalars.digest(trustRef, "trustRef");
        sessionBindingRef = WireScalars.digest(sessionBindingRef, "sessionBindingRef");
        requestContent = Objects.requireNonNull(requestContent, "requestContent");
        acceptedAt = MaterialValues.instant(acceptedAt);
        sourceVisibilityRevision = WireScalars.wideUInt(sourceVisibilityRevision, "sourceVisibilityRevision");
    }

    /**
     * Decodes canonical retained command material; noncanonical encodings are rejected.
     *
     * @param bytes exact canonical JSON bytes
     * @return validated command associations; decoding does not accept or execute a command
     */
    public static CommandMaterial read(byte[] bytes) {
        return MaterialValues.read(bytes, null, CommandMaterial::from);
    }

    /**
     * Decodes canonical retained command material and optionally verifies its digest.
     *
     * @param bytes exact canonical JSON bytes
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated command associations; decoding does not accept or execute a command
     */
    public static CommandMaterial read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, CommandMaterial::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static CommandMaterial from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "commandRef", "kind", "requestIntentRef", "intentVersion", "trustRef",
                        "sessionBindingRef", "requestContent", "acceptedAt", "sourceVisibilityRevision"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        MaterialValues.same("cfa.command-intent/1", MaterialValues.string(f.get("intentVersion")), "intentVersion");
        return new CommandMaterial(MaterialValues.commandRef(f.get("commandRef")),
                MaterialValues.enumeration(f.get("kind"), Kind.class), MaterialValues.string(f.get("requestIntentRef")),
                MaterialValues.string(f.get("trustRef")), MaterialValues.string(f.get("sessionBindingRef")),
                SchemaContent.from(f.get("requestContent")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("acceptedAt"))),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("sourceVisibilityRevision")),
                        "sourceVisibilityRevision"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "commandRef", commandRef, "kind",
                kind, "requestIntentRef", requestIntentRef, "intentVersion", "cfa.command-intent/1", "trustRef",
                trustRef, "sessionBindingRef", sessionBindingRef, "requestContent", requestContent, "acceptedAt",
                acceptedAt, "sourceVisibilityRevision", sourceVisibilityRevision);
    }

    @Override
    public String toString() {
        return "CommandMaterial[redacted]";
    }
}
