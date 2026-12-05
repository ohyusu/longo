package io.github.ohyusu.longo.deepseek;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Exact UTC clocks distinguish the RFC850 timestamp boundary from a year-only comparison. */
class RetryAfterBoundaryTest {
    @Test
    void rfc850DatesStrictlyBeyondFiftyYearsRollBackToThePast() {
        Instant receivedAt = Instant.parse("2026-10-28T00:00:00Z");

        // These weekdays identify the dates after the required rollback to 1976.
        assertAll(
                () -> assertThat(RetryAfter.parse("Friday, 29-Oct-76 00:00:00 GMT", receivedAt))
                        .as("one day beyond fifty years")
                        .contains(Duration.ZERO),
                () -> assertThat(RetryAfter.parse("Thursday, 28-Oct-76 00:00:01 GMT", receivedAt))
                        .as("one second beyond fifty years")
                        .contains(Duration.ZERO));
    }

    @Test
    void rfc850DatesAtOrJustInsideFiftyYearsRetainTheirFutureDelay() {
        Instant receivedAt = Instant.parse("2026-10-28T00:00:00Z");
        Duration fiftyYears = Duration.between(receivedAt, Instant.parse("2076-10-28T00:00:00Z"));

        // The boundary is strict: these weekdays identify the retained dates in 2076.
        assertAll(
                () -> assertThat(RetryAfter.parse("Wednesday, 28-Oct-76 00:00:00 GMT", receivedAt))
                        .as("exactly fifty years")
                        .contains(fiftyYears),
                () -> assertThat(RetryAfter.parse("Tuesday, 27-Oct-76 23:59:59 GMT", receivedAt))
                        .as("one second inside fifty years")
                        .contains(fiftyYears.minusSeconds(1)));
    }

    @Test
    void rfc850CenturyChoiceIncludesMonthDayAndTimeWithinTheBoundaryYear() {
        assertAll(
                () -> assertThat(RetryAfter.parse("Sunday, 01-Feb-76 00:00:00 GMT",
                        Instant.parse("2026-01-31T23:59:59Z")))
                        .as("crossing a month within the fiftieth year")
                        .contains(Duration.ZERO),
                () -> assertThat(RetryAfter.parse("Friday, 31-Dec-76 00:00:00 GMT",
                        Instant.parse("2026-12-30T23:59:59Z")))
                        .as("the last day within the fiftieth year")
                        .contains(Duration.ZERO));
    }
}
