package io.github.ohyusu.longo.api.model;

import java.math.BigDecimal;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelAttemptCostContractTest {
    @Test
    void rejectsScaleWhoseAbsoluteValueWouldOverflow() {
        BigDecimal amount = new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE);

        assertThatThrownBy(() -> new ModelAttemptCost(amount, true))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preservesBothNormalizedScaleBoundariesAndRejectsTheirNeighbors() {
        for (int scale : new int[] {-18, 18}) {
            BigDecimal amount = new BigDecimal(BigInteger.TEN, scale + 1);
            ModelAttemptCost cost = new ModelAttemptCost(amount, true);

            assertThat(cost.amount()).isEqualByComparingTo(amount);
            assertThat(cost.amount().scale()).isEqualTo(scale);
            assertThat(cost.trustedUpperBound()).isTrue();
        }
        for (int scale : new int[] {-19, 19}) {
            BigDecimal amount = new BigDecimal(BigInteger.ONE, scale);

            assertThatThrownBy(() -> new ModelAttemptCost(amount, true))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
