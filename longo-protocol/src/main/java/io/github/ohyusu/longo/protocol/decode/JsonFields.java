package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Closed field checks shared by the selected semantic readers.
 */
final class JsonFields {
    private JsonFields() {
    }

    static void exact(RawJsonValue.ObjectValue object, Set<String> required, Set<String> optional) {
        for (String name : object.members().keySet()) {
            if (!required.contains(name) && !optional.contains(name)) {
                throw invalid();
            }
        }
        if (!object.members().keySet().containsAll(required)) {
            throw invalid();
        }
    }

    static RawJsonValue required(RawJsonValue.ObjectValue object, String name) {
        return object.member(name).orElseThrow(JsonFields::invalid);
    }

    static Optional<RawJsonValue> optional(RawJsonValue.ObjectValue object, String name) {
        return object.member(name);
    }

    static RawJsonValue.ObjectValue object(RawJsonValue value) {
        if (value instanceof RawJsonValue.ObjectValue object) {
            return object;
        }
        throw invalid();
    }

    static RawJsonValue.ArrayValue array(RawJsonValue value) {
        if (value instanceof RawJsonValue.ArrayValue array) {
            return array;
        }
        throw invalid();
    }

    static String string(RawJsonValue value) {
        if (value instanceof RawJsonValue.StringValue string) {
            return string.value();
        }
        throw invalid();
    }

    static <T> T scalar(RawJsonValue value, Function<String, T> validation) {
        String text = string(value);
        // Only the single scalar validator runs inside this catch. In particular,
        // carrier construction and command encoding never use this helper.
        try {
            return validation.apply(text);
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    static long wideUInt(RawJsonValue value) {
        return scalar(value, text -> WireScalars.parseWideUInt(text, "count"));
    }

    static long positiveCount(RawJsonValue value) {
        return scalar(value, text -> WireScalars.parsePositiveCount(text, "count"));
    }

    static Instant microInstant(RawJsonValue value) {
        return scalar(value, WireScalars::parseMicroInstant);
    }

    static CommandReadException invalid() {
        return new CommandReadException(CommandReadException.Reason.INVALID_REQUEST);
    }
}
