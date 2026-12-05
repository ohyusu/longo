package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.UsageEvidencePolicy;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.UpdateSessionRequest;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/** Closed configuration reader. No defaults, latest pointers, authority lookup or effects. @hidden */
public final class SessionConfigurationReader {
    private static final Set<String> LIMITS = Set.of("maxProviderTurns", "maxToolCalls", "maxInputTokens",
            "maxOutputTokens", "maxOutputCharacters", "maxDuration", "maxCost", "maxInputMessages",
            "maxInputCharacters", "usageEvidencePolicy");
    private SessionConfigurationReader() {}

    /**
     * Verifies a bounded canonical configuration snapshot against its expected digest.
     * This checks the snapshot's local invariants; it does not validate retained history or authorize a change.
     *
     * @param bytes complete original configuration bytes
     * @param expectedDigest required canonical SHA-256 digest identifying this snapshot
     * @return parsed configuration whose canonical bytes equal the supplied bytes
     */
    public static SessionConfiguration read(byte[] bytes, String expectedDigest) {
        var value = configuration(StrictJsonReader.read(bytes, SessionConfigurationCodec.MAX_BYTES).root(), expectedDigest);
        if (!Arrays.equals(value.bytes(), bytes)) throw new IllegalArgumentException("Configuration material is not canonical");
        return value;
    }

    /**
     * Reads the closed configuration-update request without applying defaults or changing a Session.
     *
     * @param body strictly parsed object containing the expected revision and explicit field changes
     * @return request retaining explicit updates and unique reset fields
     */
    public static UpdateSessionRequest request(RawJsonValue.ObjectValue body) {
        JsonFields.exact(body, Set.of("expectedRevision"), Set.of("maxProviderTurns", "maxToolCalls",
                "maxOutputCharacters", "maxInputMessages", "resetFields"));
        Set<UpdateSessionRequest.Field> reset = new HashSet<>();
        JsonFields.optional(body, "resetFields").ifPresent(value -> {
            var fields = JsonFields.array(value).elements();
            if (fields.size() > UpdateSessionRequest.Field.values().length) throw JsonFields.invalid();
            for (RawJsonValue item : fields) {
                UpdateSessionRequest.Field field = UpdateSessionRequest.Field.fromWireName(JsonFields.string(item));
                if (!reset.add(field)) throw JsonFields.invalid();
            }
        });
        return new UpdateSessionRequest(wide(body, "expectedRevision"), optionalCount(body, "maxProviderTurns"),
                optionalCount(body, "maxToolCalls"), optionalCount(body, "maxOutputCharacters"), optionalCount(body, "maxInputMessages"), reset);
    }

    /**
     * Reads a configuration object and verifies its locally reconstructed canonical digest.
     * The enclosing reader is responsible for the original byte bound and framing.
     *
     * @param object strictly parsed configuration object from a bounded document
     * @param expectedDigest required digest of the reconstructed canonical configuration
     * @return locally valid snapshot with matching content identity, without ancestry or authority proof
     */
    public static SessionConfiguration configuration(RawJsonValue.ObjectValue object, String expectedDigest) {
        JsonFields.exact(object, Set.of("schema", "sessionRef", "revision", "effectiveAfterCommandRevision", "runLimits", "ceiling"),
                Set.of("commandRef", "previousRef"));
        if (!text(object, "schema").equals(SessionConfiguration.SCHEMA)) throw JsonFields.invalid();
        var session = obj(object, "sessionRef");
        JsonFields.exact(session, Set.of("scope", "sessionId"), Set.of());
        Optional<CommandRef> command = JsonFields.optional(object, "commandRef").map(value -> {
            var ref = JsonFields.object(value);
            JsonFields.exact(ref, Set.of("scope", "commandId"), Set.of());
            return CommandRef.of(text(ref, "scope"), text(ref, "commandId"));
        });
        var result = SessionConfiguration.of(SessionRef.of(text(session, "scope"), text(session, "sessionId")),
                wide(object, "revision"), command, JsonFields.optional(object, "previousRef").map(JsonFields::string),
                wide(object, "effectiveAfterCommandRevision"), limits(obj(object, "runLimits")), limits(obj(object, "ceiling")));
        if (!result.digest().equals(WireScalars.digest(expectedDigest, "configurationRef")))
            throw new IllegalArgumentException("Configuration digest mismatch");
        return result;
    }

    private static RunLimits limits(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, LIMITS, Set.of());
        try {
            return RunLimits.builder().maxProviderTurns(Math.toIntExact(wide(value, "maxProviderTurns")))
                    .maxToolCalls(Math.toIntExact(wide(value, "maxToolCalls")))
                    .maxInputTokens(wide(value, "maxInputTokens")).maxOutputTokens(wide(value, "maxOutputTokens"))
                    .maxOutputCharacters(wide(value, "maxOutputCharacters"))
                    .maxDuration(Duration.parse(text(value, "maxDuration"))).maxCost(new BigDecimal(text(value, "maxCost")))
                    .maxInputMessages(Math.toIntExact(wide(value, "maxInputMessages")))
                    .maxInputCharacters(wide(value, "maxInputCharacters"))
                    .usageEvidencePolicy(UsageEvidencePolicy.valueOf(text(value, "usageEvidencePolicy"))).build();
        } catch (ArithmeticException | DateTimeParseException invalid) {
            throw JsonFields.invalid();
        }
    }
    private static OptionalLong optionalCount(RawJsonValue.ObjectValue value, String name) {
        return JsonFields.optional(value, name).map(v -> OptionalLong.of(JsonFields.wideUInt(v))).orElseGet(OptionalLong::empty);
    }
    private static long wide(RawJsonValue.ObjectValue value, String name) { return JsonFields.wideUInt(JsonFields.required(value, name)); }
    private static String text(RawJsonValue.ObjectValue value, String name) { return JsonFields.string(JsonFields.required(value, name)); }
    private static RawJsonValue.ObjectValue obj(RawJsonValue.ObjectValue value, String name) { return JsonFields.object(JsonFields.required(value, name)); }
}
