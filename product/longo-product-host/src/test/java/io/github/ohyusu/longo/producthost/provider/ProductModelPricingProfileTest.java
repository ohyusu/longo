package io.github.ohyusu.longo.producthost.provider;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductModelPricingProfileTest {
    private static final URI SOURCE = URI.create("https://example.com/pricing");

    @Test
    void quotesNormalizedUsageOnceWithoutDoubleChargingCachedInput() {
        ProductModelPricingProfile profile = new ProductModelPricingProfile("USD", new BigDecimal("1.00"),
                new BigDecimal("0.10"), new BigDecimal("1.25"), new BigDecimal("2.00"), "catalog-v1", SOURCE);
        ProductProviderUsage usage =
                new ProductProviderUsage(1_000_000, 600_000, 100_000, 250_000, 50_000, true, true, true, true, true);

        ProductCostQuote quote = profile.quote(usage);

        assertThat(quote.complete()).isTrue();
        assertThat(quote.decimalAmount()).isEqualTo("0.985");
        assertThat(quote.currency()).isEqualTo("USD");
        assertThat(quote.catalogRevision()).isEqualTo("catalog-v1");
    }

    @Test
    void refusesToGuessARequiredCacheSplit() {
        ProductModelPricingProfile profile = new ProductModelPricingProfile("USD", BigDecimal.ONE, new BigDecimal("0.1"),
                BigDecimal.ONE, new BigDecimal("2"), "catalog-v1", SOURCE);
        ProductProviderUsage usage = new ProductProviderUsage(100, 0, 0, 20, 0, true, false, false, true, false);

        assertThat(profile.quote(usage)).satisfies(quote -> {
            assertThat(quote.complete()).isFalse();
            assertThat(quote.decimalAmount()).isEqualTo("0");
        });
    }

    @Test
    void refusesToGuessMissingCacheWriteWhenCacheReadIsKnown() {
        ProductModelPricingProfile profile = new ProductModelPricingProfile("USD", BigDecimal.ONE, new BigDecimal("0.1"),
                new BigDecimal("0.2"), new BigDecimal("2"), "catalog-v1", SOURCE);
        ProductProviderUsage usage = new ProductProviderUsage(100, 75, 0, 20, 0, true, true, false, true, false);

        assertThat(profile.quote(usage)).satisfies(quote -> {
            assertThat(quote.complete()).isFalse();
            assertThat(quote.decimalAmount()).isEqualTo("0");
        });
    }

    @Test
    void doesNotRequireAUsageSplitWhenItsRateEqualsOrdinaryInput() {
        ProductModelPricingProfile profile = new ProductModelPricingProfile("USD", BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, new BigDecimal("2"), "catalog-v1", SOURCE);
        ProductProviderUsage usage = new ProductProviderUsage(100, 0, 0, 20, 0, true, false, false, true, false);

        assertThat(profile.quote(usage).complete()).isTrue();
    }

    @Test
    void aggregateQuotePreservesUnknownInsteadOfPresentingItAsZero() {
        ProductCostQuote first = ProductCostQuote.complete(new BigDecimal("0.1"), "USD", "catalog-v1", SOURCE);
        ProductCostQuote second = ProductCostQuote.unavailable("USD", "catalog-v1", SOURCE);

        assertThat(first.plus(second)).satisfies(quote -> {
            assertThat(quote.decimalAmount()).isEqualTo("0.1");
            assertThat(quote.complete()).isFalse();
        });
    }

    @Test
    void aggregateQuotePreservesMixedScheduledRateBandsWithoutInventingOneTimestamp() {
        ProductCostQuote peak = ProductCostQuote.complete(new BigDecimal("0.2"), "USD", "catalog-v1", SOURCE, "peak",
                Instant.parse("2026-09-07T01:00:00Z"));
        ProductCostQuote offPeak = ProductCostQuote.complete(new BigDecimal("0.1"), "USD", "catalog-v1", SOURCE,
                "off_peak", Instant.parse("2026-09-07T04:00:00Z"));

        assertThat(peak.plus(offPeak)).satisfies(quote -> {
            assertThat(quote.decimalAmount()).isEqualTo("0.3");
            assertThat(quote.rateBand()).isEqualTo("mixed");
            assertThat(quote.ratedAt()).isEmpty();
        });
    }

    @Test
    void sameBandAggregateRetainsTheLatestOccurrenceTime() {
        ProductCostQuote first = ProductCostQuote.complete(new BigDecimal("0.2"), "USD", "catalog-v1", SOURCE, "peak",
                Instant.parse("2026-09-07T01:00:00Z"));
        ProductCostQuote second = ProductCostQuote.complete(new BigDecimal("0.1"), "USD", "catalog-v1", SOURCE, "peak",
                Instant.parse("2026-09-07T02:00:00Z"));

        assertThat(first.plus(second).ratedAt()).isEqualTo("2026-09-07T02:00:00Z");
        assertThat(second.plus(first).ratedAt()).isEqualTo("2026-09-07T02:00:00Z");
    }

    @Test
    void rejectsPricingBandsWithoutAConsistentOccurrenceTime() {
        assertThatThrownBy(() -> new ProductCostQuote(BigDecimal.ZERO, "USD", true, "catalog-v1", SOURCE, "peak", ""))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProductCostQuote(BigDecimal.ZERO, "USD", true, "catalog-v1", SOURCE, "mixed",
                "2026-09-07T02:00:00Z"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
