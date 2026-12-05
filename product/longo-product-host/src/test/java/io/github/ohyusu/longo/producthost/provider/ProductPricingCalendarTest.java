package io.github.ohyusu.longo.producthost.provider;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductPricingCalendarTest {
    @TempDir
    Path workspace;

    private static final ProductProviderUsage ONE_MILLION_UNCACHED =
            new ProductProviderUsage(1_000_000, 0, 0, 0, 0, true, true, true, true, true);

    @Test
    void publicCatalogQuotesOfficialHolidaysAtOffPeakRates() {
        for (String model : List.of("deepseek-flash", "deepseek-v4-pro")) {
            ProductModelPricingProfile profile = pricing(model);
            String expected = model.equals("deepseek-flash") ? "0.15" : "0.66";
            for (String timestamp : List.of("2026-10-01T02:00:00Z", "2026-02-18T07:00:00Z",
                    "2027-01-01T02:00:00Z", "2027-02-08T07:00:00Z")) {
                ProductCostQuote quote = profile.quote(ONE_MILLION_UNCACHED, Instant.parse(timestamp));
                assertThat(quote.complete()).as("%s at %s", model, timestamp).isTrue();
                assertThat(quote.rateBand()).isEqualTo("off_peak");
                assertThat(quote.decimalAmount()).isEqualTo(expected);
                assertThat(quote.ratedAt()).isEqualTo(timestamp);
            }
        }
    }

    @Test
    void anUncoveredCalendarCannotAssertACompletePeakQuote() {
        ProductModelPricingProfile profile = pricing("deepseek-flash");
        for (String timestamp : List.of("2025-11-18T02:00:00Z", "2028-01-03T02:00:00Z")) {
            ProductCostQuote quote = profile.quote(ONE_MILLION_UNCACHED, Instant.parse(timestamp));
            assertThat(quote.complete()).as(timestamp).isFalse();
            assertThat(quote.rateBand()).isEmpty();
            assertThat(quote.decimalAmount()).isEqualTo("0");
        }
        assertThat(profile.inputPerMillion()).isEqualByComparingTo("0.30");
        assertThat(profile.outputPerMillion()).isEqualByComparingTo("1.20");
        assertThat(profile.rateMode()).isEqualTo("SCHEDULED_MAXIMUM");
    }

    @Test
    void retainedTelemetryKeepsTheHolidayQuoteAndItsCatalogIdentity() {
        ProductModelPricingProfile profile = pricing("deepseek-flash");
        Instant occurredAt = Instant.parse("2026-10-01T02:00:00Z");
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry(Optional.of(profile),
                ProductModelCapabilityProfile.unknown(), Clock.fixed(occurredAt, ZoneOffset.UTC));
        ModelRequest request = new ModelRequest(
                List.of(AgentMessage.user(MessageId.of("pricing-user"), "fixture")), List.of(), Map.of());
        telemetry.recordSettled("deepseek-flash", "pricing-run", "pricing-turn", ONE_MILLION_UNCACHED,
                true, 1L, 10, true, telemetry.observeRequest(request, "task"));

        assertThat(telemetry.snapshot().usage()).isEqualTo(ONE_MILLION_UNCACHED);
        assertThat(telemetry.evidenceData())
                .containsEntry("estimatedCost", "0.15")
                .containsEntry("estimatedCostComplete", true)
                .containsEntry("estimatedPricingRateBand", "off_peak")
                .containsEntry("estimatedPricingRatedAt", occurredAt.toString())
                .containsEntry("estimatedPricingCatalogRevision", profile.catalogRevision());
        Map<String, Object> retained = telemetry.evidenceData();
        profile.quote(ONE_MILLION_UNCACHED, Instant.parse("2026-11-18T02:00:00Z"));
        assertThat(telemetry.evidenceData()).isEqualTo(retained);
    }

    @Test
    void ordinaryWeekdaysAndProviderDefinedWeekendsKeepTheirExistingRates() {
        ProductModelPricingProfile profile = pricing("deepseek-flash");
        for (String timestamp : List.of("2026-11-18T02:00:00Z", "2027-11-17T07:00:00Z")) {
            assertThat(profile.quote(ONE_MILLION_UNCACHED, Instant.parse(timestamp)))
                    .satisfies(quote -> {
                        assertThat(quote.complete()).isTrue();
                        assertThat(quote.rateBand()).isEqualTo("peak");
                        assertThat(quote.decimalAmount()).isEqualTo("0.3");
                    });
        }
        // A compensating Saturday workday is still a weekend under the Provider's weekday rule.
        for (String timestamp : List.of("2026-10-10T02:00:00Z", "2028-01-03T10:00:00Z")) {
            assertThat(profile.quote(ONE_MILLION_UNCACHED, Instant.parse(timestamp)))
                    .satisfies(quote -> {
                        assertThat(quote.complete()).isTrue();
                        assertThat(quote.rateBand()).isEqualTo("off_peak");
                        assertThat(quote.decimalAmount()).isEqualTo("0.15");
                    });
        }
    }

    private ProductModelPricingProfile pricing(String model) {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", model,
                "DEEPSEEK_API_KEY", "unused-fixture-key",
                "LONGO_SESSION_DIRECTORY", workspace.resolve("sessions").toString(),
                "LONGO_PRODUCT_STATE_FILE", workspace.resolve("state.json").toString()), workspace);
        return ProductModelFactory.builtInPricingProfile(configuration).orElseThrow();
    }
}
