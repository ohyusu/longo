package io.github.ohyusu.longo.deepseek;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RetryAfterTest {
    private static final Instant NOW = Instant.parse("1994-11-06T08:49:07Z");

    @Test
    void acceptsMinimumDelayAndAllHttpDateForms() {
        for (String value :
                new String[] {"30", " 30 ", "Sun, 06 Nov 1994 08:49:37 GMT",
                "Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994"}) {
            assertThat(RetryAfter.parse(value, NOW)).as(value).contains(Duration.ofSeconds(30));
        }
    }

    @Test
    void invalidHintsDoNotReplaceTheProductBackoff() {
        for (String value : new String[] {"", "-2", "1.5", "NaN", "untrusted-header", "3".repeat(129)}) {
            assertThat(RetryAfter.parse(value, NOW)).as(value).isEmpty();
        }
        assertThat(RetryAfter.parse(null, NOW)).isEmpty();
        assertThat(RetryAfter.parse("0", NOW)).contains(Duration.ZERO);
        assertThat(RetryAfter.parse("Sun, 06 Nov 1994 08:49:00 GMT", NOW)).contains(Duration.ZERO);
    }

    @Test
    void neverShortensALongOrOverflowingServerWindowToTheLocalBackoffCap() {
        assertThat(RetryAfter.parse("120", NOW)).contains(Duration.ofMinutes(2));
        assertThat(RetryAfter.parse("99999999999999999999999", NOW)).contains(Duration.ofSeconds(Long.MAX_VALUE));
    }
}
