package com.alibaba.compileflow.agent.api;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsageAndSchemaContractTest {

    @Test
    void usageAggregationRetainsIncompleteEvidence() {
        ModelUsage usage = ModelUsage.zero()
                .plus(ModelUsage.tokens(12, 3))
                .plus(ModelUsage.unreported());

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
        assertThat(RunBudget.defaults().usageBudgetPolicy())
                .isEqualTo(UsageBudgetPolicy.BEST_EFFORT);
        assertThat(RunBudget.builder()
                .usageBudgetPolicy(UsageBudgetPolicy.REQUIRE_TOKEN_COUNTS)
                .build().usageBudgetPolicy())
                .isEqualTo(UsageBudgetPolicy.REQUIRE_TOKEN_COUNTS);
        assertThat(RunBudget.builder()
                .usageBudgetPolicy(UsageBudgetPolicy.REQUIRE_COMPLETE)
                .build().usageBudgetPolicy())
                .isEqualTo(UsageBudgetPolicy.REQUIRE_COMPLETE);
    }

    @Test
    void toolBuilderDeclaresOneDialectForInputAndOutputContracts() {
        Tool tool = Tool.builder("lookup")
                .description("Lookup an order")
                .outputSchema("{\"type\":\"object\"}")
                .synchronous((invocation, context) ->
                        ToolResult.successJson("{\"status\":\"PAID\"}"))
                .build();

        assertThat(tool.spec().schemaDialect())
                .isEqualTo(JsonSchemaDialect.DRAFT_2020_12);
        assertThat(tool.spec().outputJsonSchema())
                .contains("{\"type\":\"object\"}");
    }

    @Test
    void structuredJsonIsRestrictedToSuccessfulToolMessagesAndResults() {
        ToolResult result = ToolResult.successStructured(
                "Order is paid", "{\"status\":\"PAID\"}");
        AgentMessage message = AgentMessage.toolStructured(
                MessageId.of("message_1"),
                ToolCallId.of("call_1"),
                result.content(),
                result.structuredJson().orElseThrow(),
                Map.of());

        assertThat(message.structuredJson())
                .contains("{\"status\":\"PAID\"}");
        assertThatThrownBy(() -> new ToolResult(
                ToolResult.Status.TERMINAL_FAILURE,
                "failed",
                "FAILED",
                Map.of(),
                Optional.of("{}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AgentMessage(
                MessageId.of("message_2"),
                MessageRole.USER,
                "hello",
                List.of(),
                Optional.empty(),
                Optional.of("{}"),
                Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schemaDialectMustBeAnAbsoluteUri() {
        assertThatThrownBy(() -> JsonSchemaDialect.of("draft-2020-12"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute URI");
    }

    @Test
    void modelRequestRejectsAmbiguousDuplicateToolNames() {
        ModelTool tool = new ModelTool(
                "lookup",
                "Look up an order",
                "{\"type\":\"object\"}",
                Map.of());

        assertThatThrownBy(() -> new ModelRequest(
                List.of(AgentMessage.user(
                        MessageId.of("message_1"), "lookup")),
                List.of(tool, tool),
                Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate model tool name");
    }
}
