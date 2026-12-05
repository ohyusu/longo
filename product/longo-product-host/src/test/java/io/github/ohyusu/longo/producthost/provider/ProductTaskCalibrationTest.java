package io.github.ohyusu.longo.producthost.provider;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ProductTaskCalibrationTest {
    @Test
    void completedTaskWithoutInputUsageCannotPairAnOldMeasurementWithItsNewShape() {
        History history = new History();
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        ScriptedModel raw = new ScriptedModel("calibration-fixture")
                .enqueue(response(history.firstAnswer, reported(7_000)))
                .enqueue(response(history.secondAnswer, ModelUsage.unreported()));
        ProductProviderTelemetryModel model = observed(raw, telemetry);

        call(model, history.first, "first");
        assertThat(telemetry.estimateTaskInputTokens(history.first)).isEqualTo(7_000);
        ModelResponse missing = call(model, history.second, "second");

        assertThat(missing.status()).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(missing.usage().inputTokensReported()).isFalse();
        long localSecond = local(history.second);
        assertThat(localSecond).isNotEqualTo(7_000);
        assertThat(telemetry.estimateTaskInputTokens(history.second)).isEqualTo(localSecond);
        assertThat(telemetry.estimateTaskInputTokens(history.third)).isEqualTo(local(history.third));
        assertThat(raw.requests()).hasSize(2);
        assertThat(telemetry.snapshot()).satisfies(snapshot -> {
            assertThat(snapshot.settledCalls()).isEqualTo(2);
            assertThat(snapshot.unsettledCalls()).isZero();
            assertThat(snapshot.latestCallSettled()).isTrue();
            assertThat(snapshot.latestCallUsage().inputTokensReported()).isFalse();
            assertThat(snapshot.usage().inputTokens()).isEqualTo(7_000);
            assertThat(snapshot.usage().inputTokensReported()).isFalse();
        });
    }

    @Test
    void unreportedAuxiliaryCallKeepsTheValidTaskCalibration() {
        History history = new History();
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        ScriptedModel raw = new ScriptedModel("calibration-fixture")
                .enqueue(response(history.firstAnswer, reported(7_000)))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("title-answer"), "Fixture title", List.of())));
        ProductProviderTelemetryModel model = observed(raw, telemetry);
        call(model, history.first, "first");
        long beforeAuxiliary = telemetry.estimateTaskInputTokens(history.second);

        ModelRequest auxiliary = new ModelRequest(List.of(AgentMessage.user(
                MessageId.of("title-request"), "Generate a title")), List.of(),
                Map.of(ProductProviderTelemetryModel.PURPOSE_OPTION, "session-title"));
        ModelResponse missing = model.generate(auxiliary, context("title"), ignored -> {})
                .toCompletableFuture().join();

        assertThat(missing.usage().inputTokensReported()).isFalse();
        assertThat(beforeAuxiliary).isEqualTo(7_000 + local(history.second) - local(history.first));
        assertThat(telemetry.estimateTaskInputTokens(history.second)).isEqualTo(beforeAuxiliary);
        assertThat(telemetry.snapshot().latestCallUsage().inputTokensReported()).isFalse();
        assertThat(raw.requests()).hasSize(2);
    }

    @Test
    void laterReportedTaskRestoresItsOwnCalibrationWithoutErasingTheEarlierUsageGap() {
        History history = new History();
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        ScriptedModel raw = new ScriptedModel("calibration-fixture")
                .enqueue(response(history.firstAnswer, reported(7_000)))
                .enqueue(response(history.secondAnswer, ModelUsage.unreported()))
                .enqueue(response(history.thirdAnswer, reported(23_000)));
        ProductProviderTelemetryModel model = observed(raw, telemetry);

        call(model, history.first, "first");
        call(model, history.second, "second");
        call(model, history.third, "third");

        assertThat(local(history.third)).isNotEqualTo(23_000);
        assertThat(telemetry.estimateTaskInputTokens(history.third)).isEqualTo(23_000);
        assertThat(telemetry.estimateTaskInputTokens(history.fourth))
                .isEqualTo(23_000 + local(history.fourth) - local(history.third));
        assertThat(telemetry.snapshot().usage().inputTokens()).isEqualTo(30_000);
        assertThat(telemetry.snapshot().usage().inputTokensReported()).isFalse();
        assertThat(raw.requests()).hasSize(3);
    }

    private static ProductProviderTelemetryModel observed(ScriptedModel raw, ProductProviderTelemetry telemetry) {
        return new ProductProviderTelemetryModel(raw, ProductProviderUsageNormalizer.totalsOnly(), telemetry);
    }

    private static ModelResponse call(ProductProviderTelemetryModel model, List<AgentMessage> messages, String turn) {
        return model.generate(new ModelRequest(messages, List.of(), Map.of()), context(turn), ignored -> {})
                .toCompletableFuture().join();
    }

    private static ModelCallContext context(String turn) {
        return new ModelCallContext(RunId.of("calibration-run"), TurnId.of(turn), Instant.MAX, () -> false);
    }

    private static ModelResponse response(AgentMessage message, ModelUsage usage) {
        return new ModelResponse(message, Optional.empty(), ModelResponseStatus.COMPLETE, "tool_calls", usage, Map.of());
    }

    private static ModelUsage reported(long input) {
        return new ModelUsage(input, 2, BigDecimal.ZERO, true, true, true);
    }

    private static long local(List<AgentMessage> messages) {
        return ToolResultCompactionProjector.estimatedProviderTokens(messages);
    }

    private static List<AgentMessage> append(List<AgentMessage> before, AgentMessage answer, int index) {
        List<AgentMessage> next = new ArrayList<>(before);
        next.add(answer);
        next.add(AgentMessage.tool(MessageId.of("result-" + index), ToolCallId.of("read-" + index),
                ("source-" + index).repeat(500), new ToolResultFact("read_file", ToolResult.Outcome.SUCCEEDED,
                        ToolResult.Disposition.CONTINUE, ""), Map.of()));
        return List.copyOf(next);
    }

    private static AgentMessage answer(int index) {
        return AgentMessage.assistant(MessageId.of("answer-" + index), "",
                List.of(new ToolCall(ToolCallId.of("read-" + index), "read_file", "{\"path\":\"Main.java\"}")));
    }

    private static final class History {
        private final AgentMessage firstAnswer = answer(1);
        private final AgentMessage secondAnswer = answer(2);
        private final AgentMessage thirdAnswer = answer(3);
        private final List<AgentMessage> first = List.of(AgentMessage.user(MessageId.of("user"), "goal".repeat(1_000)));
        private final List<AgentMessage> second = append(first, firstAnswer, 1);
        private final List<AgentMessage> third = append(second, secondAnswer, 2);
        private final List<AgentMessage> fourth = append(third, thirdAnswer, 3);
    }
}
