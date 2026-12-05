package io.github.ohyusu.longo.api.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ModelUsageCostContractTest {
    private static final int MAX_SCALE = 1_048_576;
    static Stream<Arguments> unsupportedScales() {
        return Stream.of(Integer.MIN_VALUE, -2_000_000, -MAX_SCALE - 1, MAX_SCALE + 1, 2_000_000, Integer.MAX_VALUE)
                .flatMap(scale -> Stream.of(BigInteger.ZERO, BigInteger.ONE)
                        .map(coefficient -> Arguments.of(coefficient, scale)));
    }

    @ParameterizedTest
    @MethodSource("unsupportedScales")
    void rejectsRawScalesBeforeZeroOrExponentCanExpand(BigInteger coefficient, int scale) {
        BigDecimal cost = new BigDecimal(coefficient, scale);
        assertThatThrownBy(() -> new ModelUsage(0, 0, cost))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("scale");
    }

    static Stream<BigDecimal> supportedCosts() {
        return Stream.of(new BigDecimal(BigInteger.ZERO, -MAX_SCALE), new BigDecimal(BigInteger.ONE, -MAX_SCALE),
                new BigDecimal(BigInteger.ZERO, MAX_SCALE), new BigDecimal(BigInteger.ONE, MAX_SCALE),
                new BigDecimal("1.0"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("1E-18"), new BigDecimal("1E+18"), new BigDecimal("1E-33"), new BigDecimal("1E64"));
    }

    @ParameterizedTest
    @MethodSource("supportedCosts")
    void preservesAllowedRawScaleAndReportedFacts(BigDecimal cost) {
        ModelUsage usage = new ModelUsage(2, 3, cost, false, true, false);
        assertThat(usage.cost()).isSameAs(cost);
        assertThat(usage.cost().scale()).isEqualTo(cost.scale());
        assertThat(usage.inputTokens()).isEqualTo(2);
        assertThat(usage.outputTokens()).isEqualTo(3);
        assertThat(usage.inputTokensReported()).isFalse();
        assertThat(usage.outputTokensReported()).isTrue();
        assertThat(usage.costReported()).isFalse();
    }

    @Test
    void incompleteTotalsRetainAllKnownAmountsAndExactCostScale() {
        ModelUsage complete = new ModelUsage(7, 9, new BigDecimal("1.2300"));
        ModelUsage partial = complete.asIncomplete();
        assertThat(partial).isEqualTo(new ModelUsage(7, 9, new BigDecimal("1.2300"), false, false, false));
        assertThat(partial.asIncomplete()).isEqualTo(partial);
        assertThat(partial.cost().scale()).isEqualTo(4);
        assertThat(partial.complete()).isFalse();
    }

    @Test
    void additionIsClosedOverNonnegativeCostsAndTheirRawScaleRange() {
        List<BigDecimal> costs = Stream.of(-18, 0, 18)
                .flatMap(scale -> Stream.of(BigInteger.ZERO, BigInteger.ONE)
                        .map(coefficient -> new BigDecimal(coefficient, scale))).toList();
        for (BigDecimal first : costs) {
            for (BigDecimal second : costs) {
                ModelUsage sum = new ModelUsage(0, 0, first).plus(new ModelUsage(0, 0, second));
                assertThat(sum.cost()).isEqualTo(first.add(second));
                assertThat(sum.cost().signum()).isGreaterThanOrEqualTo(0);
                assertThat(sum.cost().scale()).isEqualTo(Math.max(first.scale(), second.scale()));
            }
        }
    }

    @Test
    void additionAtTheScaleExtremesRemainsInTheValueDomain() {
        ModelUsage zero = new ModelUsage(0, 0, new BigDecimal(BigInteger.ZERO, -MAX_SCALE))
                .plus(new ModelUsage(0, 0, new BigDecimal(BigInteger.ZERO, MAX_SCALE)));
        assertThat(zero.cost().signum()).isZero();
        assertThat(zero.cost().scale()).isEqualTo(MAX_SCALE);
        ModelUsage sum = new ModelUsage(0, 0, new BigDecimal(BigInteger.ONE, -MAX_SCALE))
                .plus(new ModelUsage(0, 0, new BigDecimal(BigInteger.ONE, MAX_SCALE)));
        assertThat(sum.cost().scale()).isEqualTo(MAX_SCALE);
        assertThat(sum.cost().precision()).isEqualTo(2 * MAX_SCALE + 1);
        assertThat(sum.cost().unscaledValue().mod(BigInteger.TEN)).isEqualTo(BigInteger.ONE);
        assertThat(sum.complete()).isTrue();
    }

    @Test
    void cumulativePrecisionMayExceedTheSingleAttemptReservationDomain() {
        BigDecimal amount = new BigDecimal("9".repeat(38));
        ModelUsage one = new ModelUsage(0, 0, amount);
        ModelUsage sum = one.plus(one);
        assertThat(sum.cost()).isEqualTo(amount.multiply(BigDecimal.valueOf(2)));
        assertThat(sum.cost().precision()).isEqualTo(39);
        assertThat(sum.cost().scale()).isZero();
        assertThat(sum.complete()).isTrue();
    }
}
