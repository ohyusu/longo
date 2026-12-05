package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolCall;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Projects tool proposals into event metadata without retaining raw arguments. */
final class ToolCallEventFacts {
    private ToolCallEventFacts() {}

    static Map<String, String> project(ToolCall call) {
        String arguments = call.input().raw();
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("toolName", call.toolName());
        facts.put("inputKind",
                call.input() instanceof ToolInput.Json ? "JSON" : "FREE_FORM");
        facts.put("argumentsCharacters", Integer.toString(arguments.length()));
        facts.put("argumentsSha256", sha256(arguments));
        return Map.copyOf(facts);
    }

    private static String sha256(String value) {
        try {
            return HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }
}
