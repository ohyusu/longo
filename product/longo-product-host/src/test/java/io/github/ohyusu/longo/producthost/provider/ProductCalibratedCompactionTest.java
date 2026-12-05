package io.github.ohyusu.longo.producthost.provider;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProductCalibratedCompactionTest {
    private static final long CONTEXT_WINDOW = 80_000;
    private static final int MAX_OUTPUT = 8_192;
    private static final long TARGET = (CONTEXT_WINDOW - MAX_OUTPUT - 50_000) * 3 / 4;

    @Test
    void prefixProjectionDropsHighCalibrationAndRetainsTheNextReducibleResult() {
        List<AgentMessage> original = transcript(18_000, 18_000, 18_000, 18_000, 18_000);
        ProductProviderTelemetry telemetry = measuredPrefix(original, 40_000);
        List<ToolResultCompactionProjector.ProjectionReceipt> receipts = new ArrayList<>();

        List<AgentMessage> projected = project(original, telemetry, receipts);

        assertThat(projected.get(2).metadata()).containsEntry("context.projected", "true");
        assertThat(projected.get(4).metadata()).containsEntry("context.projected", "true");
        assertThat(projected.get(6)).isSameAs(original.get(6));
        assertThat(projected.get(8)).isSameAs(original.get(8));
        assertThat(projected.get(10)).isSameAs(original.get(10));
        assertFinalEstimate(telemetry, receipts, projected, 2);
    }

    @Test
    void prefixProjectionDropsLowCalibrationAndContinuesUntilTheActualTarget() {
        List<AgentMessage> original = transcript(48_000, 48_000, 48_000, 8_000, 8_000);
        ProductProviderTelemetry telemetry = measuredPrefix(original, 22_000);
        List<ToolResultCompactionProjector.ProjectionReceipt> receipts = new ArrayList<>();

        List<AgentMessage> projected = project(original, telemetry, receipts);

        assertThat(projected.get(2).metadata()).containsEntry("context.projected", "true");
        assertThat(projected.get(4).metadata()).containsEntry("context.projected", "true");
        assertThat(projected.get(6).metadata()).containsEntry("context.projected", "true");
        assertThat(projected.get(8)).isSameAs(original.get(8));
        assertThat(projected.get(10)).isSameAs(original.get(10));
        assertFinalEstimate(telemetry, receipts, projected, 3);
    }

    private static ProductProviderTelemetry measuredPrefix(List<AgentMessage> original, long measuredInputTokens) {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        List<AgentMessage> measured = original.subList(0, original.size() - 2);
        ProductRequestShapeTelemetry.Observation shape = telemetry.observeRequest(
                new ModelRequest(measured, List.of(), Map.of()), ProductProviderTelemetryModel.DEFAULT_PURPOSE);
        telemetry.recordSettled("fixture", "run", "previous-turn",
                new ProductProviderUsage(measuredInputTokens, 0, 0, 1, 0, true, false, false, true, false),
                true, null, 1, true, shape);
        assertThat(telemetry.estimateTaskInputTokens(measured)).isEqualTo(measuredInputTokens);
        return telemetry;
    }

    private static List<AgentMessage> project(List<AgentMessage> original, ProductProviderTelemetry telemetry,
            List<ToolResultCompactionProjector.ProjectionReceipt> receipts) {
        ToolResultCompactionProjector projector = new ToolResultCompactionProjector(CONTEXT_WINDOW, MAX_OUTPUT,
                ToolResultCompactionProjector.Mode.CAPACITY, receipts::add, telemetry::estimateTaskInputTokens);
        HarnessStepContext context = HarnessStepContext.builder(AgentId.of("fixture"), RunId.of("run"),
                TurnId.of("next-turn"), Instant.MAX).conversation(original).build();
        List<AgentMessage> projected = projector.project(original, context).toCompletableFuture().join();
        assertThat(projector.identity().revision()).isEqualTo("capacity-v1/3");
        assertThat(receipts).singleElement().extracting(ToolResultCompactionProjector.ProjectionReceipt::revision)
                .isEqualTo(projector.identity().revision());
        return projected;
    }

    private static void assertFinalEstimate(ProductProviderTelemetry telemetry,
            List<ToolResultCompactionProjector.ProjectionReceipt> receipts, List<AgentMessage> projected,
            int projectedResults) {
        long actual = telemetry.estimateTaskInputTokens(projected);
        assertThat(actual).isEqualTo(ToolResultCompactionProjector.estimatedProviderTokens(projected));
        assertThat(actual).isLessThanOrEqualTo(TARGET);
        assertThat(receipts).singleElement().satisfies(receipt -> {
            assertThat(receipt.projectedToolResults()).isEqualTo(projectedResults);
            assertThat(receipt.outputTokenEstimate()).isEqualTo(actual);
            assertThat(receipt.savedTokenEstimate()).isEqualTo(Math.max(0, receipt.inputTokenEstimate() - actual));
            assertThat(receipt.sourceRefs()).hasSize(projectedResults);
        });
    }

    private static List<AgentMessage> transcript(int... resultSizes) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "fixture instructions"));
        for (int index = 0; index < resultSizes.length; index++) {
            ToolCallId call = ToolCallId.of("call-" + index);
            messages.add(AgentMessage.assistant(MessageId.of("assistant-" + index), "",
                    List.of(new ToolCall(call, "read_file", "{\"path\":\"Main.java\"}"))));
            messages.add(AgentMessage.tool(MessageId.of("result-" + index), call,
                    Character.toString((char) ('a' + index)).repeat(resultSizes[index]),
                    new ToolResultFact("read_file", ToolResult.Outcome.SUCCEEDED,
                            ToolResult.Disposition.CONTINUE, ""), Map.of()));
        }
        return List.copyOf(messages);
    }
}
