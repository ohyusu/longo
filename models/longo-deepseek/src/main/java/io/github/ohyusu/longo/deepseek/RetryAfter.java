package io.github.ohyusu.longo.deepseek;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;

/**
 * HTTP wire parsing only; eligibility and waiting belong to the Product retry owner.
 */
final class RetryAfter {
    private RetryAfter() {
    }

    static Optional<Duration> parse(String value, Instant receivedAt) {
        if (value == null || value.length() > 128) {
            return Optional.empty();
        }
        String text = value.trim();
        if (text.matches("[0-9]+")) {
            try {
                return Optional.of(Duration.ofSeconds(Long.parseLong(text)));
            } catch (NumberFormatException overflow) {
                // A valid but enormous window must not turn into an early retry.
                return Optional.of(Duration.ofSeconds(Long.MAX_VALUE));
            }
        }
        Instant date;
        try {
            date = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException modern) {
            try {
                // RFC 9110 requires recipients to accept the two historic HTTP-date forms.
                String withoutWeekday = text.substring(text.indexOf(',') + 1).trim();
                var parsed =
                        LocalDateTime.parse(withoutWeekday,
                                DateTimeFormatter.ofPattern("dd-MMM-yy HH:mm:ss 'GMT'", Locale.US));
                if (parsed.isAfter(receivedAt.atOffset(ZoneOffset.UTC).toLocalDateTime().plusYears(50))) {
                    parsed = parsed.minusYears(100);
                }
                date = parsed.toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException legacy) {
                try {
                    date = LocalDateTime
                        .parse(text.replaceAll(" +", " "),
                                DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.US))
                        .toInstant(ZoneOffset.UTC);
                } catch (DateTimeParseException invalid) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of(date.isAfter(receivedAt) ? Duration.between(receivedAt, date) : Duration.ZERO);
    }
}
