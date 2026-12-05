package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.RunLimits;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class DurableAgentCommandTest {
    @Test
    void retainedCommandPreservesOriginalIdentityBudgetAndAbsoluteDeadline() {
        var command = command(Map.of("z", "last", "a", "first"));
        var metadata = new LinkedHashMap<String, String>();
        metadata.put("a", "first");
        metadata.put("z", "last");
        assertThat(command.encode()).isEqualTo(command(metadata).encode());
        var restored = DurableAgentCommand.decode(command.encode());
        assertThat(restored.encode()).isEqualTo(command.encode());
        assertThat(restored.request().messages()).isEqualTo(command.request().messages());
        assertThat(restored.request().metadata()).isEqualTo(metadata);
        assertThat(restored.request().limits().maxProviderTurns()).isEqualTo(3);
        assertThat(restored.request().limits().maxDuration()).isEqualTo(Duration.ofMinutes(3));
        assertThat(restored.deadline()).isEqualTo(Instant.parse("2026-10-22T00:03:00.123456Z"));
    }

    @Test
    void retainedDecodeCannotTruncateHistoryPositionOrDiscardUnknownFields() {
        String canonical = new String(command(Map.of()).encode(), StandardCharsets.UTF_8);
        assertThat(canonical).contains("\"historyHead\":0");
        assertThatThrownBy(() -> DurableAgentCommand.decode(canonical
            .replace("\"historyHead\":0", "\"historyHead\":0.5")
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("original intent");
        assertThatThrownBy(() -> DurableAgentCommand.decode(canonical
            .replace("\"historyHead\":0", "\"unknownHistoryHead\":0")
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("original intent");
    }

    private static DurableAgentCommand command(Map<String, String> metadata) {
        return new DurableAgentCommand("request", "a".repeat(64),
                new AgentRequest(List.of(AgentMessage.user(MessageId.of("message"), "Continue")), metadata,
                        RunLimits.builder().maxProviderTurns(3).maxDuration(Duration.ofMinutes(3)).build()), "session",
                0L, Instant.parse("2026-10-22T00:03:00.123456789Z"));
    }
}
