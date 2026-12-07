package io.github.ohyusu.longo.openai;

import com.openai.core.http.Headers;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/** Wire-level delay evidence only; retry eligibility and scheduling belong to Longo. */
final class OpenAiRetryAfter {
    private static final Duration TOO_LONG = Duration.ofSeconds(Long.MAX_VALUE);
    private static final BigDecimal MAX_SECONDS = BigDecimal.valueOf(Long.MAX_VALUE);

    private OpenAiRetryAfter() {}

    static Optional<Duration> minimumDelay(Headers headers, Instant receivedAt) {
        // Compatible endpoints may supply both header forms or repeat one.
        // Never choose a shorter valid minimum merely because it appeared first.
        return Stream.concat(headers.values("Retry-After").stream()
                        .map(value -> secondsOrDate(value, receivedAt)),
                headers.values("Retry-After-Ms").stream().map(value -> numeric(value, true)))
                .flatMap(Optional::stream).max(Duration::compareTo);
    }

    private static Optional<Duration> secondsOrDate(String value, Instant receivedAt) {
        Optional<Duration> numeric = numeric(value, false);
        if (numeric.isPresent() || value.length() > 128) return numeric;
        String text = value.trim();
        Instant date;
        try {
            date = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException modern) {
            try {
                String withoutWeekday = text.substring(text.indexOf(',') + 1).trim();
                var parsed = LocalDateTime.parse(withoutWeekday,
                        DateTimeFormatter.ofPattern("dd-MMM-yy HH:mm:ss 'GMT'", Locale.US));
                if (parsed.isAfter(receivedAt.atOffset(ZoneOffset.UTC).toLocalDateTime().plusYears(50))) {
                    parsed = parsed.minusYears(100);
                }
                date = parsed.toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException legacy) {
                try {
                    date = LocalDateTime.parse(text.replaceAll(" +", " "),
                            DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.US))
                            .toInstant(ZoneOffset.UTC);
                } catch (DateTimeParseException invalid) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of(date.isAfter(receivedAt) ? Duration.between(receivedAt, date) : Duration.ZERO);
    }

    private static Optional<Duration> numeric(String value, boolean milliseconds) {
        if (value.length() > 128) return Optional.empty();
        String text = value.trim();
        // The SDK accepts fractional seconds and milliseconds. Preserve exact decimal
        // values, rounding upwards only when they are below nanosecond precision.
        if (!text.matches("[0-9]+(?:\\.[0-9]+)?")) return Optional.empty();
        BigDecimal seconds = new BigDecimal(text);
        if (milliseconds) seconds = seconds.movePointLeft(3);
        if (seconds.compareTo(MAX_SECONDS) >= 0) return Optional.of(TOO_LONG);
        BigDecimal rounded = seconds.setScale(9, RoundingMode.CEILING);
        long whole = rounded.longValue();
        long nanos = rounded.subtract(BigDecimal.valueOf(whole)).movePointRight(9).longValueExact();
        return Optional.of(Duration.ofSeconds(whole, nanos));
    }
}
