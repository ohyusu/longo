package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.model.ModelUsage;
import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.tool.ToolExecutionException;
import io.github.ohyusu.longo.api.tool.ToolFailureKind;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ExceptionSerializationTest {
    @Test
    void modelFailureRoundTripsItsStableEvidence() throws Exception {
        ModelExecutionException restored = roundTrip(
                new ModelExecutionException(ModelFailureKind.UNKNOWN, "provider.response-unknown",
                        "Provider outcome is unknown", null, Optional.of("response_1"),
                        Optional.of(Duration.ofSeconds(30)),
                        new ModelUsage(7, 3, new BigDecimal("0.15"),
                                true, true, false)));

        assertThat(restored.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
        assertThat(restored.errorCode()).isEqualTo("provider.response-unknown");
        assertThat(restored.getMessage()).isEqualTo("Provider outcome is unknown");
        assertThat(restored.providerResponseId()).contains("response_1");
        assertThat(restored.retryAfter()).contains(Duration.ofSeconds(30));
        assertThat(restored.usage())
            .isEqualTo(
                    new ModelUsage(7, 3, new BigDecimal("0.15"), true,
                            true, false));
    }

    @Test
    void toolFailureAndCancellationRemainSerializable() throws Exception {
        ToolExecutionException tool = roundTrip(
                new ToolExecutionException(ToolFailureKind.UNKNOWN, "tool.outcome-unknown", "Tool outcome is unknown"));
        AgentCancellationException cancellation = roundTrip(new AgentCancellationException("cancelled"));

        assertThat(tool.kind()).isEqualTo(ToolFailureKind.UNKNOWN);
        assertThat(tool.errorCode()).isEqualTo("tool.outcome-unknown");
        assertThat(cancellation.getMessage()).isEqualTo("cancelled");
    }

    @SuppressWarnings("unchecked")
    private static <T> T roundTrip(T value) throws IOException, ClassNotFoundException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(value);
        }
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return (T) input.readObject();
        }
    }
}
