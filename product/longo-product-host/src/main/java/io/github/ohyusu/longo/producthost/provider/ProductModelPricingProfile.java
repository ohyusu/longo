package io.github.ohyusu.longo.producthost.provider;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Product-owned catalog pricing for one exact Provider/model binding.
 *
 * <p>Rates are expressed per one million tokens in {@link #currency}. They are
 * never Runtime truth and never rewrite Provider-reported usage. A catalog
 * revision is retained with every quote so later price changes cannot alter
 * historical evidence.</p>
 */
public final class ProductModelPricingProfile {
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);
    private final String currency;
    private final BigDecimal inputPerMillion;
    private final BigDecimal cacheReadPerMillion;
    private final BigDecimal cacheWritePerMillion;
    private final BigDecimal outputPerMillion;
    private final String catalogRevision;
    private final URI source;
    private final ProductModelPricingSchedule schedule;

    public ProductModelPricingProfile(String currency, BigDecimal inputPerMillion, BigDecimal cacheReadPerMillion,
            BigDecimal cacheWritePerMillion, BigDecimal outputPerMillion, String catalogRevision, URI source) {
        this(currency, inputPerMillion, cacheReadPerMillion, cacheWritePerMillion, outputPerMillion, catalogRevision,
                source, null);
    }

    ProductModelPricingProfile(String currency, BigDecimal inputPerMillion, BigDecimal cacheReadPerMillion,
            BigDecimal cacheWritePerMillion, BigDecimal outputPerMillion, String catalogRevision, URI source,
            ProductModelPricingSchedule schedule) {
        this.currency = boundedToken(currency, "currency", 8);
        this.inputPerMillion = nonNegative(inputPerMillion, "inputPerMillion");
        this.cacheReadPerMillion = nonNegative(cacheReadPerMillion, "cacheReadPerMillion");
        this.cacheWritePerMillion = nonNegative(cacheWritePerMillion, "cacheWritePerMillion");
        this.outputPerMillion = nonNegative(outputPerMillion, "outputPerMillion");
        this.catalogRevision = boundedToken(catalogRevision, "catalogRevision", 96);
        this.source = Objects.requireNonNull(source, "source");
        this.schedule = schedule;
        if (!"https".equalsIgnoreCase(this.source.getScheme()) || this.source.getHost() == null) {
            throw new IllegalArgumentException("Pricing source must be an absolute HTTPS URI");
        }
        if (schedule != null && !schedule.maximumRates().equals(rates())) {
            throw new IllegalArgumentException("Published scheduled rates must match the maximum rate card");
        }
    }

    /**
     * Quotes one settled usage observation without guessing missing cache facts.
     */
    public ProductCostQuote quote(ProductProviderUsage usage) {
        return quote(usage, Instant.now());
    }

    /**
     * Quotes one observation at its occurrence time for scheduled catalogs.
     */
    public ProductCostQuote quote(ProductProviderUsage usage, Instant occurredAt) {
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Optional<ProductModelPricingSchedule.Selection> selectedRate = schedule == null
                ? Optional.of(new ProductModelPricingSchedule.Selection("", rates())) : schedule.select(occurredAt);
        if (selectedRate.isEmpty()) {
            return ProductCostQuote.unavailable(currency, catalogRevision, source);
        }
        ProductModelPricingSchedule.Selection selection = selectedRate.orElseThrow();
        ProductModelPricingSchedule.Rates selected = selection.rates();
        boolean cacheReadRequired = selected.cacheRead().compareTo(selected.input()) != 0;
        boolean cacheWriteRequired = selected.cacheWrite().compareTo(selected.input()) != 0;
        boolean complete = usage.inputTokensReported() && usage.outputTokensReported()
                && (!cacheReadRequired || usage.cacheReadInputTokensReported())
                && (!cacheWriteRequired || usage.cacheWriteInputTokensReported());
        if (!complete) {
            return ProductCostQuote.unavailable(currency, catalogRevision, source, selection.rateBand(), occurredAt);
        }
        BigDecimal amount =
                priced(usage.inputTokens(), selected.input()).add(priced(usage.outputTokens(), selected.output()));
        if (cacheReadRequired) {
            amount = amount.add(priced(usage.cacheReadInputTokens(), selected.cacheRead().subtract(selected.input())));
        }
        if (cacheWriteRequired) {
            amount = amount.add(priced(usage.cacheWriteInputTokens(), selected.cacheWrite().subtract(selected.input())));
        }
        return ProductCostQuote.complete(amount, currency, catalogRevision, source, selection.rateBand(), occurredAt);
    }

    public String currency() {
        return currency;
    }

    public BigDecimal inputPerMillion() {
        return inputPerMillion;
    }

    public BigDecimal cacheReadPerMillion() {
        return cacheReadPerMillion;
    }

    public BigDecimal cacheWritePerMillion() {
        return cacheWritePerMillion;
    }

    public BigDecimal outputPerMillion() {
        return outputPerMillion;
    }

    public String catalogRevision() {
        return catalogRevision;
    }

    public URI source() {
        return source;
    }

    public String rateMode() {
        return schedule == null ? "FIXED" : "SCHEDULED_MAXIMUM";
    }

    private ProductModelPricingSchedule.Rates rates() {
        return new ProductModelPricingSchedule.Rates(inputPerMillion, cacheReadPerMillion, cacheWritePerMillion,
                outputPerMillion);
    }

    private static BigDecimal priced(long tokens, BigDecimal rate) {
        return BigDecimal.valueOf(tokens).multiply(rate).divide(ONE_MILLION);
    }

    private static BigDecimal nonNegative(BigDecimal value, String name) {
        BigDecimal exact = Objects.requireNonNull(value, name);
        if (exact.signum() < 0) {
            throw new IllegalArgumentException(name + " must be non-negative");
        }
        return exact;
    }

    private static String boundedToken(String value, String name, int maximum) {
        String exact = Objects.requireNonNull(value, name);
        if (exact.isBlank() || exact.length() > maximum || !exact.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException(name + " must be a bounded token");
        }
        return exact;
    }
}
