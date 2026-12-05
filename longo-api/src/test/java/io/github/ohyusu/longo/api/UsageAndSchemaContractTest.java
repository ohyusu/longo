package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsageAndSchemaContractTest {
    @Test
    void usageAggregationRetainsIncompleteEvidence() {
        ModelUsage usage = ModelUsage.zero().plus(ModelUsage.tokens(12, 3)).plus(ModelUsage.unreported());

        assertThat(usage.inputTokens()).isEqualTo(12);
        assertThat(usage.outputTokens()).isEqualTo(3);
        assertThat(usage.cost()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(usage.inputTokensReported()).isFalse();
        assertThat(usage.outputTokensReported()).isFalse();
        assertThat(usage.costReported()).isFalse();
        assertThat(usage.complete()).isFalse();
    }

    @Test
    void strictUsageBudgetIsAnExplicitOptIn() {
        assertThat(RunLimits.defaults().usageEvidencePolicy()).isEqualTo(UsageEvidencePolicy.BEST_EFFORT);
        assertThat(RunLimits
            .builder()
            .usageEvidencePolicy(UsageEvidencePolicy.REQUIRE_TOKEN_COUNTS)
            .build()
            .usageEvidencePolicy())
            .isEqualTo(UsageEvidencePolicy.REQUIRE_TOKEN_COUNTS);
        assertThat(RunLimits
            .builder()
            .usageEvidencePolicy(UsageEvidencePolicy.REQUIRE_COMPLETE)
            .build()
            .usageEvidencePolicy())
            .isEqualTo(UsageEvidencePolicy.REQUIRE_COMPLETE);
    }

    @Test
    void toolBuilderDeclaresOneDialectForInputAndOutputContracts() {
        Tool tool = Tool
            .builder("lookup")
            .description("Lookup an order")
            .outputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.successJson("{\"status\":\"PAID\"}"))
            .build();

        assertThat(tool.spec().outputSchemaDialect()).isEqualTo(JsonSchemaDialect.DRAFT_2020_12);
        assertThat(tool.spec().outputJsonSchema()).contains("{\"type\":\"object\"}");
    }

    @Test
    void structuredJsonIsRestrictedToSuccessfulToolMessagesAndResults() {
        ToolResult result = ToolResult.successStructured("Order is paid", "{\"status\":\"PAID\"}");
        AgentMessage message = AgentMessage.toolStructured(MessageId.of("message_1"), ToolCallId.of("call_1"),
                result.requireTextOnly(), result.structuredJson().orElseThrow(), ToolResultFact.from("lookup", result),
                Map.of());

        assertThat(message.toolResultPayload().orElseThrow().structuredJson()).contains("{\"status\":\"PAID\"}");
        assertThatThrownBy(() -> new ToolResult(ToolResult.Outcome.KNOWN_FAILURE, ToolResult.Disposition.STOP, "failed",
                "FAILED", Map.of(), Optional.of("{}")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentMessage
            .builder(MessageId.of("message_2"), MessageRole.USER)
            .text("hello")
            .toolResultPayload(ToolResultPayload.structured("hello", "{}"))
            .build())
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void providerContinuationIsPrivateAndRestrictedToAssistantMessages() {
        ProviderContinuation continuation = new ProviderContinuation("deepseek", Optional.of("deepseek-v4-pro"),
                "deepseek-chat-thinking/1", "private-provider-reasoning");
        AgentMessage message = AgentMessage.assistantWithContinuation(MessageId.of("message_private"), "",
                List.of(
                        new ToolCall(ToolCallId.of("call_private"), "lookup",
                                "{}")), continuation);

        assertThat(message.providerContinuation()).contains(continuation);
        assertThat(message.toString()).doesNotContain("private-provider-reasoning").contains("continuation=true");
        assertThat(AgentMessage
            .assistantWithContinuation(MessageId.of("message_final_private"), "done", List.of(), continuation)
            .providerContinuation())
            .contains(continuation);
        assertThatThrownBy(() -> AgentMessage
            .builder(MessageId.of("message_user_private"), MessageRole.USER)
            .text("hello")
            .providerContinuation(continuation)
            .build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("ASSISTANT");
    }

    @Test
    void schemaDialectMustBeAnAbsoluteUri() {
        assertThatThrownBy(() -> JsonSchemaDialect.of("draft-2020-12"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("absolute URI");
    }

    @Test
    void modelRequestRejectsAmbiguousDuplicateToolNames() {
        ModelTool tool = new ModelTool("lookup", "Look up an order", "{\"type\":\"object\"}");

        assertThatThrownBy(() -> new ModelRequest(List.of(AgentMessage.user(MessageId.of("message_1"), "lookup")),
                List.of(tool, tool), Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Duplicate model tool name");
    }

    @Test
    void canonicalNumbersUseJsonNumericMeaningNotJavaRepresentation() {
        String integer = AgentDefinitionDigests.canonical(Map.of("value", 1));

        assertThat(AgentDefinitionDigests.canonical(Map.of("value", 1L))).isEqualTo(integer);
        assertThat(AgentDefinitionDigests.canonical(Map.of("value", BigInteger.ONE))).isEqualTo(integer);
        assertThat(AgentDefinitionDigests.canonical(Map.of("value", new BigDecimal("1.00")))).isEqualTo(integer);
        assertThat(AgentDefinitionDigests.canonical(Map.of("value", 1.0d))).isEqualTo(integer);
    }
}
