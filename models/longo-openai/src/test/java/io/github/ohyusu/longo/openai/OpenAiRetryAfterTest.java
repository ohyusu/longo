package io.github.ohyusu.longo.openai;

import static org.assertj.core.api.Assertions.assertThat;
import com.openai.core.http.Headers;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class OpenAiRetryAfterTest {
    private static final Instant NOW = Instant.parse("1994-11-06T08:49:07Z");

    @Test
    void retainsTheLargestValidMinimumAcrossBothHeaderFormsAndRepeatedValues() {
        var headers = Headers.builder().put("Retry-After", List.of("0", "30", "invalid"))
                .put("Retry-After-Ms", List.of("500", "40000")).build();
        assertThat(OpenAiRetryAfter.minimumDelay(headers, NOW)).contains(Duration.ofSeconds(40));
    }

    @Test
    void honorsDateFormsAndDoesNotRetryBeforeFractionalMinimum() {
        for (String date : List.of("Sun, 06 Nov 1994 08:49:37 GMT",
                "Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994")) {
            assertThat(OpenAiRetryAfter.minimumDelay(Headers.builder().put("Retry-After", date).build(), NOW))
                    .contains(Duration.ofSeconds(30));
        }
        assertThat(OpenAiRetryAfter.minimumDelay(Headers.builder().put("Retry-After-Ms", "12.5").build(), NOW))
                .contains(Duration.ofNanos(12_500_000));
        assertThat(OpenAiRetryAfter.minimumDelay(Headers.builder().put("Retry-After", "0.0000000001").build(), NOW))
                .contains(Duration.ofNanos(1));
        assertThat(OpenAiRetryAfter.minimumDelay(Headers.builder().put("Retry-After", "Sun, 06 Nov 1994 08:49:00 GMT").build(), NOW))
                .contains(Duration.ZERO);
    }

    @Test
    void invalidOrMissingHintsDoNotInventPermissionAndOverflowNeverBecomesEarlyRetry() {
        for (String value : List.of("-2", "NaN", "Infinity", "2e3", "1.".repeat(100))) {
            assertThat(OpenAiRetryAfter.minimumDelay(Headers.builder().put("Retry-After", value).build(), NOW)).isEmpty();
        }
        assertThat(OpenAiRetryAfter.minimumDelay(Headers.builder().build(), NOW)).isEmpty();
        assertThat(OpenAiRetryAfter.minimumDelay(Headers.builder().put("Retry-After", "999999999999999999999999").build(), NOW))
                .contains(Duration.ofSeconds(Long.MAX_VALUE));
    }
}
