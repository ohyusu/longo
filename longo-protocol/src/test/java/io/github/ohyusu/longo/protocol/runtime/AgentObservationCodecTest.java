package io.github.ohyusu.longo.protocol.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentObservationCodecTest {
    @ParameterizedTest
    @ValueSource(strings = {"1E-2000000", "1E+2000000", "0E-2000000", "0E+2000000"})
    void rejectsCompactCostExpansionAtTheSharedValueBoundary(String cost) {
        Map<String, Object> encoded = new LinkedHashMap<>(AgentObservationCodec.encodeUsage(ModelUsage.zero()));
        encoded.put("cost", cost);
        assertThatThrownBy(() -> AgentObservationCodec.decodeUsage(encoded))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("scale");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.00", "1.0", "1.00", "1E-18", "1E+18", "1E-33", "1E64"})
    void portableUsageKeepsCostValueAndIndependentReportedFlags(String literal) {
        BigDecimal cost = new BigDecimal(literal);
        ModelUsage usage = new ModelUsage(2, 3, cost, false, true, false);
        Map<String, Object> encoded = AgentObservationCodec.encodeUsage(usage);
        assertThat(encoded.get("cost")).isEqualTo(cost.toPlainString());
        ModelUsage restored = AgentObservationCodec.decodeUsage(encoded);
        assertThat(restored.cost()).isEqualByComparingTo(cost);
        assertThat(restored.inputTokens()).isEqualTo(2);
        assertThat(restored.outputTokens()).isEqualTo(3);
        assertThat(restored.inputTokensReported()).isFalse();
        assertThat(restored.outputTokensReported()).isTrue();
        assertThat(restored.costReported()).isFalse();
    }

    @Test
    void continuationRouteSurvivesObservationCodecAndCannotBeDropped() {
        var continuation = new io.github.ohyusu.longo.api.message.ProviderContinuation("provider",
                java.util.Optional.of("model"), "protocol", "private", java.util.Optional.of("a".repeat(64)));
        var message = io.github.ohyusu.longo.api.message.AgentMessage.assistantWithContinuation(
                io.github.ohyusu.longo.api.identity.MessageId.of("assistant"), "visible", java.util.List.of(), continuation);
        assertThat(AgentObservationCodec.decodeMessage(AgentObservationCodec.encodeMessage(message))).isEqualTo(message);
    }

    @Test
    void largePrecisionHasAnAlreadyLargeCoefficientAndIsNotRoundedOrTruncated() {
        String coefficient = "9".repeat(4096);
        ModelUsage usage = new ModelUsage(0, 0, new BigDecimal(coefficient));
        assertThat(usage.cost().precision()).isEqualTo(coefficient.length());
        Map<String, Object> encoded = AgentObservationCodec.encodeUsage(usage);
        assertThat(encoded.get("cost")).isEqualTo(coefficient);
        assertThat(AgentObservationCodec.decodeUsage(encoded).cost()).isEqualTo(usage.cost());
    }
}
