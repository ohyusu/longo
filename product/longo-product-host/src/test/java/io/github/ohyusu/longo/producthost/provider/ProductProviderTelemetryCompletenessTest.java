package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ProductProviderTelemetryCompletenessTest {
    @Test
    void calibratesTaskContextPressureFromProviderUsageWithoutLettingAuxiliaryCallsReplaceIt() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        List<AgentMessage> first = List.of(AgentMessage.user(MessageId.of("user"), "a".repeat(4_000)));
        long firstLocal = ToolResultCompactionProjector.estimatedProviderTokens(
                first);
        assertThat(telemetry.estimateTaskInputTokens(first)).isEqualTo(firstLocal);

        ProductRequestShapeTelemetry.Observation taskShape = telemetry.observeRequest(new ModelRequest(first, List.of(),
                        Map.of()), ProductProviderTelemetryModel.DEFAULT_PURPOSE);
        telemetry.recordSettled("model", "run", "turn",
                new ProductProviderUsage(700, 600, 0, 20, 10, true, true, false, true, true), true, 1L, 10, true,
                taskShape);

        assertThat(telemetry.estimateTaskInputTokens(first)).isEqualTo(700);
        List<AgentMessage> appended =
                List.of(first.get(0), AgentMessage.assistant(MessageId.of("assistant"), "b".repeat(800), List.of()));
        long appendedLocal = ToolResultCompactionProjector.estimatedProviderTokens(
                appended);
        assertThat(telemetry.estimateTaskInputTokens(appended)).isEqualTo(700 + appendedLocal - firstLocal);

        ProductRequestShapeTelemetry.Observation auxiliaryShape = telemetry.observeRequest(new ModelRequest(List.of(AgentMessage.user(MessageId.of(
                                        "title"), "generate title")), List.of(), Map.of()), "session-title");
        telemetry.recordSettled("title-model", "title-run", "title-turn",
                new ProductProviderUsage(10_000, 0, 0, 4, 0, true, false, false, true, false), true, null, 12, true,
                auxiliaryShape);

        assertThat(telemetry.estimateTaskInputTokens(appended)).isEqualTo(700 + appendedLocal - firstLocal);
    }

    @Test
    void missingProviderInputUsageNeverCalibratesTheContextEstimateToZero() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        List<AgentMessage> messages = List.of(AgentMessage.user(MessageId.of("user"), "context".repeat(200)));
        long local = ToolResultCompactionProjector.estimatedProviderTokens(
                messages);
        ProductRequestShapeTelemetry.Observation shape = telemetry.observeRequest(new ModelRequest(messages, List.of(),
                        Map.of()), ProductProviderTelemetryModel.DEFAULT_PURPOSE);

        telemetry.recordSettled("model", "run", "turn", ProductProviderUsage.unreported(), false, null, 10, false, shape);

        assertThat(telemetry.estimateTaskInputTokens(messages)).isEqualTo(local).isPositive();
    }

    @Test
    void rejectsProviderCalibrationWhenContextProjectionRewritesTheMeasuredPrefix() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        List<AgentMessage> measured = List.of(AgentMessage.user(MessageId.of("user"), "source".repeat(400)));
        ProductRequestShapeTelemetry.Observation shape = telemetry.observeRequest(new ModelRequest(measured, List.of(),
                        Map.of()), ProductProviderTelemetryModel.DEFAULT_PURPOSE);
        telemetry.recordSettled("model", "run", "turn",
                new ProductProviderUsage(9_000, 0, 0, 10, 0, true, false, false, true, false), true, null, 10, true,
                shape);

        List<AgentMessage> rewritten = List.of(AgentMessage.user(MessageId.of("user"), "projected summary"));
        long rewrittenLocal = ToolResultCompactionProjector.estimatedProviderTokens(
                rewritten);

        assertThat(telemetry.estimateTaskInputTokens(rewritten)).isEqualTo(rewrittenLocal).isNotEqualTo(9_000);
    }

    @Test
    void unsettledTaskCallClearsThePriorProviderCalibration() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        List<AgentMessage> measured = List.of(AgentMessage.user(MessageId.of("user"), "measured".repeat(300)));
        ProductRequestShapeTelemetry.Observation settledShape = telemetry.observeRequest(new ModelRequest(measured,
                        List.of(), Map.of()), ProductProviderTelemetryModel.DEFAULT_PURPOSE);
        telemetry.recordSettled("model", "run", "turn-1",
                new ProductProviderUsage(8_000, 0, 0, 10, 0, true, false, false, true, false), true, null, 10, true,
                settledShape);

        List<AgentMessage> unsettled =
                List.of(measured.get(0), AgentMessage.assistant(MessageId.of("assistant"), "pending", List.of()));
        ProductRequestShapeTelemetry.Observation unsettledShape = telemetry.observeRequest(new ModelRequest(unsettled,
                        List.of(), Map.of()), ProductProviderTelemetryModel.DEFAULT_PURPOSE);
        telemetry.recordUnsettled("model", "run", "turn-2", ProductProviderUsage.unreported(),
                "MODEL_OUTCOME_UNKNOWN", "UNKNOWN", true, false, null, 20,
                unsettledShape);

        List<AgentMessage> next =
                List.of(unsettled.get(0), unsettled.get(1), AgentMessage.user(MessageId.of("follow-up"), "continue"));
        long nextLocal = ToolResultCompactionProjector.estimatedProviderTokens(
                next);

        assertThat(telemetry.estimateTaskInputTokens(next)).isEqualTo(nextLocal).isNotEqualTo(8_000);
    }

    @Test
    void ratesScheduledProviderUsageAtTheObservedOccurrenceTime() {
        ProductModelPricingSchedule.Rates peak = new ProductModelPricingSchedule.Rates(new BigDecimal("0.44"),
                new BigDecimal("0.014"), new BigDecimal("0.44"), new BigDecimal("1.32"));
        ProductModelPricingSchedule schedule = new ProductModelPricingSchedule(ZoneOffset.UTC,
                EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
                List.of(new ProductModelPricingSchedule.Window(LocalTime.of(1, 0), LocalTime.of(4, 0))), peak,
                new ProductModelPricingSchedule.Rates(new BigDecimal("0.22"), new BigDecimal("0.007"),
                        new BigDecimal("0.22"), new BigDecimal("0.66")), Optional.empty());
        ProductModelPricingProfile pricing = new ProductModelPricingProfile("USD", peak.input(), peak.cacheRead(),
                peak.cacheWrite(), peak.output(), "scheduled-v1", URI.create("https://example.com/pricing"), schedule);
        Instant occurredAt = Instant.parse("2026-09-07T00:59:59Z");
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry(Optional.of(pricing),
                ProductModelCapabilityProfile.unknown(), Clock.fixed(occurredAt, ZoneOffset.UTC));
        ModelRequest request =
                new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "fixture")), List.of(), Map.of());

        telemetry.recordSettled("model", "run", "turn",
                new ProductProviderUsage(1_000_000, 0, 0, 0, 0, true, true, true, true, true), true, null, 10, false,
                telemetry.observeRequest(request, "agent"));

        assertThat(telemetry.snapshot().estimatedCost())
            .get()
            .satisfies(quote -> {
                assertThat(quote.decimalAmount()).isEqualTo("0.22");
                assertThat(quote.rateBand()).isEqualTo("off_peak");
                assertThat(quote.ratedAt()).isEqualTo(occurredAt.toString());
            });
        assertThat(telemetry.evidenceData())
            .containsEntry("estimatedPricingRateBand", "off_peak")
            .containsEntry("estimatedPricingRatedAt", occurredAt.toString());
    }

    @Test
    void unsettledCallsNeverBecomeFreeWhenSuccessfulCallsAreAggregated() {
        for (int failedCall = 0; failedCall < 3; failedCall++) {
            var pricing = new ProductModelPricingProfile("USD", BigDecimal.ONE, new BigDecimal("0.1"), BigDecimal.ONE,
                    new BigDecimal("2"), "fixture", URI.create("https://example.com/pricing"));
            var telemetry = new ProductProviderTelemetry(Optional.of(pricing));
            var request =
                    new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "fixture")), List.of(), Map.of());
            for (int call = 0; call < 3; call++) {
                var shape = telemetry.observeRequest(request, "agent");
                if (call == failedCall) {
                    telemetry.recordUnsettled("model", "run", "turn-" + call, ProductProviderUsage.unreported(),
                            "MODEL_OUTCOME_UNKNOWN", "UNKNOWN", true, false, 1L, 10, shape);
                } else {
                    telemetry.recordSettled("model", "run", "turn-" + call,
                            new ProductProviderUsage(100, 75, 0, 20, 10, true, true, true, true, true), true, 1L, 10,
                            true, shape);
                }
            }
            var snapshot = telemetry.snapshot();
            assertThat(snapshot.calls()).isEqualTo(3);
            assertThat(snapshot.settledCalls()).isEqualTo(2);
            assertThat(snapshot.unsettledCalls()).isEqualTo(1);
            assertThat(snapshot.usage())
                .isEqualTo(new ProductProviderUsage(200, 150, 0, 40, 20, false, false, false, false, false));
            assertThat(snapshot.estimatedCost())
                .get()
                .satisfies(quote -> {
                    assertThat(quote.decimalAmount()).isEqualTo("0.000145");
                    assertThat(quote.complete()).isFalse();
                });
            assertThat(snapshot.latestCallSettled()).isEqualTo(failedCall != 2);
            assertThat(snapshot.latestCallUsage().inputTokensReported()).isEqualTo(failedCall != 2);
            assertThat(telemetry.evidenceData())
                .containsEntry("estimatedCostComplete", false)
                .containsEntry("cacheReadInputTokensReported", false)
                .containsEntry("cacheWriteInputTokensReported", false)
                .containsEntry("reasoningOutputTokensReported", false);
        }
    }
}
