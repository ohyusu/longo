package io.github.ohyusu.longo.core.causal;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AgentModelBudgetEvidenceTest {
    @Test
    void largerToolFailureEvidenceCannotBypassTheInputLimit() {
        ModelRequest bounded = toolRequest("E");
        ModelRequest expanded = toolRequest("E".repeat(128));

        assertAdditionalEvidenceExceedsLimit(bounded, expanded);
    }

    @Test
    void resourceAuthorityExpiryCountsTowardTheInputLimit() {
        ModelRequest withoutExpiry = resourceRequest(Optional.empty());
        ModelRequest withExpiry = resourceRequest(Optional.of(Instant.parse("2026-12-01T00:00:00Z")));

        assertAdditionalEvidenceExceedsLimit(withoutExpiry, withExpiry);
    }

    private static void assertAdditionalEvidenceExceedsLimit(ModelRequest bounded, ModelRequest expanded) {
        long allowedCharacters = bounded.messages().stream().mapToLong(AgentModelBudget::messageCharacters).sum();
        RunLimits limits = RunLimits.builder().maxInputCharacters(allowedCharacters).build();

        assertThatCode(() -> AgentModelBudget.enforceInput(bounded, limits)).doesNotThrowAnyException();
        assertThatThrownBy(() -> AgentModelBudget.enforceInput(expanded, limits))
            .isInstanceOf(AgentLoopState.Failure.class)
            .extracting(failure -> ((AgentLoopState.Failure) failure).reasonCode())
            .isEqualTo("budget.input-characters");
    }

    private static ModelRequest toolRequest(String errorCode) {
        ToolCall call = new ToolCall(ToolCallId.of("call"), "lookup", "{}");
        ToolResult result = ToolResult.terminalFailure(errorCode, "unavailable");
        return new ModelRequest(List.of(
                AgentMessage.system(MessageId.of("system"), "Answer"),
                AgentMessage.user(MessageId.of("user"), "Inspect"),
                AgentMessage.assistant(MessageId.of("assistant"), "", List.of(call)),
                AgentMessage.tool(MessageId.of("tool"), call.id(), result.payload(),
                        ToolResultFact.from(call.toolName(), result), Map.of())), List.of(), Map.of());
    }

    private static ModelRequest resourceRequest(Optional<Instant> expiresAt) {
        var reference = new ResourceDescriptor.Reference(URI.create("https://example.com/document.txt"),
                "text/plain", expiresAt, Optional.empty());
        AgentMessage input = AgentMessage.builder(MessageId.of("user"), MessageRole.USER)
            .content(List.of(new MessageContent.Resource(reference)))
            .build();
        return new ModelRequest(List.of(AgentMessage.system(MessageId.of("system"), "Inspect"), input),
                List.of(), Map.of());
    }
}
