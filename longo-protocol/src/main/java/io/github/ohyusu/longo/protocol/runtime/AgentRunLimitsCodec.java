package io.github.ohyusu.longo.protocol.runtime;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.UsageEvidencePolicy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Portable representation of immutable invocation limits.
 *
 * @hidden Process-internal serialization infrastructure
 */
public final class AgentRunLimitsCodec {
    private static final Set<String> FIELDS = Set.of("maxProviderTurns", "maxToolCalls", "maxInputTokens",
            "maxOutputTokens", "maxOutputCharacters", "maxDuration", "maxCost", "maxInputMessages", "maxInputCharacters",
            "usageEvidencePolicy");

    private AgentRunLimitsCodec() {
    }

    public static Map<String, Object> encode(RunLimits limits) {
        RunLimits value = Objects.requireNonNull(limits, "limits");
        Map<String, Object> encoded = new LinkedHashMap<>();
        encoded.put("maxProviderTurns", value.maxProviderTurns());
        encoded.put("maxToolCalls", value.maxToolCalls());
        encoded.put("maxInputTokens", value.maxInputTokens());
        encoded.put("maxOutputTokens", value.maxOutputTokens());
        encoded.put("maxOutputCharacters", value.maxOutputCharacters());
        encoded.put("maxDuration", value.maxDuration().toString());
        encoded.put("maxCost", value.maxCost().toPlainString());
        encoded.put("maxInputMessages", value.maxInputMessages());
        encoded.put("maxInputCharacters", value.maxInputCharacters());
        encoded.put("usageEvidencePolicy", value.usageEvidencePolicy().name());
        return Map.copyOf(encoded);
    }

    public static RunLimits decode(Map<String, Object> encoded) {
        Map<String, Object> value =
                AgentObservationCodec.exactMap(Objects.requireNonNull(encoded, "encoded"), FIELDS, "runLimits");
        try {
            return RunLimits
                .builder()
                .maxProviderTurns(integer(value, "maxProviderTurns"))
                .maxToolCalls(integer(value, "maxToolCalls"))
                .maxInputTokens(longValue(value, "maxInputTokens"))
                .maxOutputTokens(longValue(value, "maxOutputTokens"))
                .maxOutputCharacters(longValue(value, "maxOutputCharacters"))
                .maxDuration(Duration.parse(text(value, "maxDuration")))
                .maxCost(new BigDecimal(text(value, "maxCost")))
                .maxInputMessages(integer(value, "maxInputMessages"))
                .maxInputCharacters(longValue(value, "maxInputCharacters"))
                .usageEvidencePolicy(UsageEvidencePolicy.valueOf(text(value, "usageEvidencePolicy")))
                .build();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid persisted Durable Agent run limits", invalid);
        }
    }

    private static int integer(Map<String, Object> values, String name) {
        return AgentObservationCodec.intValue(values.get(name), name);
    }

    private static long longValue(Map<String, Object> values, String name) {
        return AgentObservationCodec.longValue(values.get(name), name);
    }

    private static String text(Map<String, Object> values, String name) {
        Object value = values.get(name);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException(name + " must be text");
        }
        return text;
    }
}
