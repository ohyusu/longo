package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Exact preparation source join at the runtime boundary; it never selects the business refund key.
 * @hidden
 */
public final class PreparedCallSource {
    private PreparedCallSource() {
    }

    /**
     * Checks the original JSON Tool-call identity and exact UTF-8 argument bytes against preparation.
     *
     * @param prepared retained preparation containing the original call identity and input content metadata
     * @param original actual original Tool call whose raw JSON input is compared without rewriting
     * @throws IllegalArgumentException if the call identity, JSON input, byte bound or retained content differs
     */
    public static void verify(PreparedOperation prepared, ToolCall original) {
        Objects.requireNonNull(prepared, "prepared");
        Objects.requireNonNull(original, "original");
        if (!(original.input() instanceof ToolInput.Json)) {
            throw MaterialValues.invalid("prepared source requires JSON");
        }
        int limit = prepared instanceof PreparedCall ? 4096 : 1_048_576;
        MaterialValues.same(prepared.source().sourceToolCallId(), original.id().value(), "original Tool call");
        String raw = WireScalars.unicode(original.input().raw(), "sourceInput", limit);
        byte[] exact = raw.getBytes(StandardCharsets.UTF_8);
        if (exact.length > limit) {
            throw MaterialValues.invalid("sourceInput byte limit");
        }
        MaterialJoins.verifyBlob(prepared.source().sourceInput().content(), exact);
    }
}
