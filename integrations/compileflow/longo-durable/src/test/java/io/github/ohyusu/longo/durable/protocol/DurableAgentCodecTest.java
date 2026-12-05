package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DurableAgentCodecTest {
    @Test
    void roundTripsProductionContentWithoutInventingRemoteByteIdentity() {
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/input.pdf"), "application/pdf",
                Optional.of(Instant.parse("2026-08-24T12:00:00Z")), Optional.of("input.pdf"));
        AgentMessage message = AgentMessage.user(MessageId.of("message_resource"),
                List.of(MessageContent.text("before"), MessageContent.resource(reference), MessageContent.text("after")));

        List<Map<String, Object>> encoded = AgentObservationCodec.encodeMessages(List.of(message));

        assertThat(AgentObservationCodec.decodeMessages(encoded)).containsExactly(message);
        assertThat(encoded.toString()).doesNotContain("sha256", "sizeBytes");
    }

    @Test
    void rejectsRetiredMessageShape() {
        Map<String, Object> retired =
                Map.of("id", "message_1", "role", "USER", "text", "hello", "toolCalls", List.of(), "metadata", Map.of());

        assertThatThrownBy(() -> AgentObservationCodec.decodeMessage(retired))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("message contains unsupported fields");
    }

    @Test
    void rejectsUnknownMessageContentPartFields() {
        Map<String, Object> message = Map.of("id", "message_1", "role", "USER", "content",
                List.of(Map.of("kind", "TEXT", "text", "hello", "unexpected", true)), "toolCalls", List.of(), "metadata",
                Map.of());

        assertThatThrownBy(() -> AgentObservationCodec.decodeMessage(message))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("content part contains unsupported fields");
    }

    @Test
    void rejectsRetiredToolCallShape() {
        Map<String, Object> retired =
                Map.of("id", "call_1", "toolName", "lookup", "argumentsJson", "{}", "metadata", Map.of());

        assertThatThrownBy(() -> AgentObservationCodec.decodeToolCall(retired))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("toolCall contains unsupported fields");
    }

    @Test
    void rejectsUnknownToolInputKindInsteadOfCoercingIt() {
        Map<String, Object> unknown =
                Map.of("id", "call_1", "toolName", "lookup", "inputKind", "YAML", "input", "{}", "metadata", Map.of());

        assertThatThrownBy(() -> AgentObservationCodec.decodeToolCall(unknown))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported Tool input kind");
    }

    @Test
    void rejectsRetiredToolResultShape() {
        Map<String, Object> retired = Map.of("outcome", "SUCCEEDED", "admission", "ACCEPTED", "disposition", "CONTINUE",
                "content", "done", "errorCode", "", "admissionCode", "", "metadata", Map.of());

        assertThatThrownBy(() -> AgentObservationCodec.decodeToolResult(retired))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("toolResult contains unsupported fields");
    }

    @Test
    void rejectsUnknownToolResultPartFields() {
        Map<String, Object> result = Map.of("outcome", "SUCCEEDED", "admission", "ACCEPTED", "disposition", "CONTINUE",
                "payload", Map.of("parts", List.of(Map.of("kind", "TEXT", "text", "done", "unexpected", true))),
                "errorCode", "", "admissionCode", "", "metadata", Map.of());

        assertThatThrownBy(() -> AgentObservationCodec.decodeToolResult(result))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("tool result part contains unsupported fields");
    }
}
