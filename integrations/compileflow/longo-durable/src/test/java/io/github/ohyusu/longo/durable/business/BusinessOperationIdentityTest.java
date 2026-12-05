package io.github.ohyusu.longo.durable.business;

import static org.junit.jupiter.api.Assertions.assertEquals;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BusinessOperationIdentityTest {
    @Test
    void businessIntentAndResultDigestsSeparateExactFreeFormUnits() {
        var values = List.of("\ud800", "\ud801", "\udc00", "?", "\ufffd", "\\ud800", "\ud83d\ude00\ud800");
        var intents = new HashSet<String>();
        var results = new HashSet<String>();
        for (String value : values) {
            intents.add(operation(value).intentDigest());
            results.add(BusinessOperation.digest(value));
        }
        assertEquals(values.size(), intents.size());
        assertEquals(values.size(), results.size());
    }

    @Test
    void ordinaryUnicodeRetainsHistoricalBusinessIntentDigest() throws Exception {
        for (String value : List.of("", "text", "业务", "text-\ud83d\ude00")) {
            var canonical = new StringBuilder();
            for (String field : List.of("scope", "resource", "business", "tool", "FreeForm", value)) {
                canonical.append(field.length()).append(':').append(field);
            }
            var expected = HexFormat
                .of()
                .formatHex(MessageDigest
                    .getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
            assertEquals(expected, operation(value).intentDigest());
        }
    }

    private static BusinessOperation operation(String input) {
        var invocation = new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), "tool",
                ToolInput.freeForm(input), Map.of());
        return BusinessOperation.of("scope", "resource", "business", invocation);
    }
}
