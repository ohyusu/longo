package io.github.ohyusu.longo.producthost.provider;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;

/**
 * Product-owned occurrence-time rate schedule for Providers whose public PAYG price
 * changes by occurrence time. The schedule is endpoint metadata, never inferred
 * from a model name received from an arbitrary compatible gateway.
 */
final class ProductModelPricingSchedule {
    private final ZoneId zone;
    private final Set<DayOfWeek> premiumDays;
    private final List<Window> premiumWindows;
    private final Rates premiumRates;
    private final Rates standardRates;
    private final Optional<HolidayCalendar> holidayCalendar;

    ProductModelPricingSchedule(ZoneId zone, Set<DayOfWeek> premiumDays, List<Window> premiumWindows, Rates premiumRates,
            Rates standardRates, Optional<HolidayCalendar> holidayCalendar) {
        this.zone = Objects.requireNonNull(zone, "zone");
        this.premiumDays = Set.copyOf(premiumDays);
        this.premiumWindows = premiumWindows.stream().sorted(Comparator.comparing(Window::startInclusive)).toList();
        this.premiumRates = Objects.requireNonNull(premiumRates, "premiumRates");
        this.standardRates = Objects.requireNonNull(standardRates, "standardRates");
        this.holidayCalendar = Objects.requireNonNull(holidayCalendar, "holidayCalendar");
        if (this.premiumDays.isEmpty() || this.premiumWindows.isEmpty()) {
            throw new IllegalArgumentException("Scheduled pricing requires days and windows");
        }
        for (int index = 1; index < this.premiumWindows.size(); index++) {
            if (this.premiumWindows
                .get(index - 1)
                .endExclusive()
                .isAfter(this.premiumWindows.get(index).startInclusive())) {
                throw new IllegalArgumentException("Scheduled pricing windows must not overlap");
            }
        }
        if (!premiumRates.atLeast(standardRates)) {
            throw new IllegalArgumentException("Published scheduled rates must be the maximum rate card");
        }
    }

    Optional<Selection> select(Instant occurredAt) {
        ZonedDateTime local = Objects.requireNonNull(occurredAt, "occurredAt").atZone(zone);
        boolean premium = premiumDays.contains(local.getDayOfWeek())
                && premiumWindows.stream().anyMatch(window -> window.contains(local.toLocalTime()));
        if (!premium) {
            return Optional.of(new Selection("off_peak", standardRates));
        }
        if (holidayCalendar.isPresent()) {
            HolidayCalendar calendar = holidayCalendar.orElseThrow();
            if (!calendar.covers(local.toLocalDate())) {
                return Optional.empty();
            }
            if (calendar.holidays().contains(local.toLocalDate())) {
                return Optional.of(new Selection("off_peak", standardRates));
            }
        }
        return Optional.of(new Selection("peak", premiumRates));
    }

    Rates maximumRates() {
        return premiumRates;
    }

    /** Complete published holiday dates for whole calendar years in the schedule's zone. */
    record HolidayCalendar(int firstYear, int lastYear, Set<LocalDate> holidays) {
        HolidayCalendar {
            holidays = Set.copyOf(holidays);
            if (firstYear > lastYear || holidays.stream()
                .anyMatch(date -> date.getYear() < firstYear || date.getYear() > lastYear)) {
                throw new IllegalArgumentException("Holiday dates must belong to the covered calendar years");
            }
        }

        boolean covers(LocalDate date) {
            return date.getYear() >= firstYear && date.getYear() <= lastYear;
        }
    }

    record Window(LocalTime startInclusive, LocalTime endExclusive) {
        Window {
            Objects.requireNonNull(startInclusive, "startInclusive");
            Objects.requireNonNull(endExclusive, "endExclusive");
            if (!startInclusive.isBefore(endExclusive)) {
                throw new IllegalArgumentException("Scheduled pricing windows cannot cross midnight");
            }
        }

        boolean contains(LocalTime time) {
            return !time.isBefore(startInclusive) && time.isBefore(endExclusive);
        }
    }

    record Rates(BigDecimal input, BigDecimal cacheRead, BigDecimal cacheWrite, BigDecimal output) {
        Rates {
            input = nonNegative(input, "input");
            cacheRead = nonNegative(cacheRead, "cacheRead");
            cacheWrite = nonNegative(cacheWrite, "cacheWrite");
            output = nonNegative(output, "output");
        }

        boolean atLeast(Rates other) {
            return input.compareTo(other.input) >= 0 && cacheRead.compareTo(other.cacheRead) >= 0
                    && cacheWrite.compareTo(other.cacheWrite) >= 0 && output.compareTo(other.output) >= 0;
        }

        private static BigDecimal nonNegative(BigDecimal value, String name) {
            BigDecimal exact = Objects.requireNonNull(value, name);
            if (exact.signum() < 0) {
                throw new IllegalArgumentException(name + " must be non-negative");
            }
            return exact;
        }
    }

    record Selection(String rateBand, Rates rates) {}
}
