package io.github.ohyusu.longo.producthost.provider;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;

/**
 * Immutable occurrence-time Product catalog estimate, distinct from Provider-reported cost.
 */
public record ProductCostQuote(BigDecimal amount, String currency, boolean complete, String catalogRevision, URI source,
        String rateBand, String ratedAt) {
    public ProductCostQuote(BigDecimal amount, String currency, boolean complete, String catalogRevision, URI source) {
        this(amount, currency, complete, catalogRevision, source, "", "");
    }

    public ProductCostQuote {
        amount = Objects.requireNonNull(amount, "amount");
        currency = Objects.requireNonNull(currency, "currency");
        catalogRevision = Objects.requireNonNull(catalogRevision, "catalogRevision");
        source = Objects.requireNonNull(source, "source");
        rateBand = boundedOptionalToken(rateBand, "rateBand", 32);
        ratedAt = Objects.requireNonNull(ratedAt, "ratedAt");
        if (!rateBand.isEmpty() && !"peak".equals(rateBand) && !"off_peak".equals(rateBand) && !"mixed"
            .equals(rateBand)) {
            throw new IllegalArgumentException("rateBand must be fixed, peak, off_peak, or mixed");
        }
        boolean occurrenceRate = "peak".equals(rateBand) || "off_peak".equals(rateBand);
        if (occurrenceRate != !ratedAt.isEmpty() || ("mixed".equals(rateBand) && !ratedAt.isEmpty())) {
            throw new IllegalArgumentException("rateBand and ratedAt must describe one consistent occurrence");
        }
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("Quoted cost must be non-negative");
        }
        if (!ratedAt.isEmpty()) {
            try {
                Instant.parse(ratedAt);
            } catch (DateTimeParseException invalidTimestamp) {
                throw new IllegalArgumentException("ratedAt must be an RFC 3339 instant", invalidTimestamp);
            }
        }
    }

    static ProductCostQuote complete(BigDecimal amount, String currency, String catalogRevision, URI source) {
        return new ProductCostQuote(canonical(amount), currency, true, catalogRevision, source);
    }

    static ProductCostQuote complete(BigDecimal amount, String currency, String catalogRevision, URI source,
            String rateBand, Instant ratedAt) {
        return new ProductCostQuote(canonical(amount), currency, true, catalogRevision, source, rateBand,
                rateBand.isEmpty() ? "" : ratedAt.toString());
    }

    static ProductCostQuote unavailable(String currency, String catalogRevision, URI source) {
        return new ProductCostQuote(BigDecimal.ZERO, currency, false, catalogRevision, source);
    }

    static ProductCostQuote unavailable(String currency, String catalogRevision, URI source, String rateBand,
            Instant ratedAt) {
        return new ProductCostQuote(BigDecimal.ZERO, currency, false, catalogRevision, source, rateBand,
                rateBand.isEmpty() ? "" : ratedAt.toString());
    }

    public ProductCostQuote plus(ProductCostQuote other) {
        Objects.requireNonNull(other, "other");
        if (!currency.equals(other.currency) || !catalogRevision.equals(other.catalogRevision)
                || !source.equals(other.source)) {
            throw new IllegalArgumentException("Cannot combine quotes from different pricing catalogs");
        }
        String combinedBand = rateBand.equals(other.rateBand) ? rateBand : "mixed";
        String combinedRatedAt =
                ("peak".equals(combinedBand) || "off_peak".equals(combinedBand)) ? latest(ratedAt, other.ratedAt) : "";
        return new ProductCostQuote(canonical(amount.add(other.amount)), currency, complete && other.complete,
                catalogRevision, source, combinedBand, combinedRatedAt);
    }

    public String decimalAmount() {
        return canonical(amount).toPlainString();
    }

    private static BigDecimal canonical(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    private static String latest(String left, String right) {
        return Instant.parse(left).isAfter(Instant.parse(right)) ? left : right;
    }

    private static String boundedOptionalToken(String value, String name, int maximum) {
        String exact = Objects.requireNonNull(value, name);
        if (exact.length() > maximum || (!exact.isEmpty() && !exact.matches("[a-z][a-z0-9_]*"))) {
            throw new IllegalArgumentException(name + " must be an optional bounded token");
        }
        return exact;
    }
}
