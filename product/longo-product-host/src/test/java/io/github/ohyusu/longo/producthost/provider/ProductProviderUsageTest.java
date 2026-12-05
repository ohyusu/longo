package io.github.ohyusu.longo.producthost.provider;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductProviderUsageTest {
    @Test
    void rejectsCacheWriteAboveReportedInputEvenWhenCacheReadIsUnknown() {
        assertThatThrownBy(() -> new ProductProviderUsage(100, 0, 101, 10, 0, true, false, true, true, false))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void permitsCacheWriteEqualToInputAndPreservesMissingCacheRead() {
        var usage = new ProductProviderUsage(100, 0, 100, 10, 0, true, false, true, true, false);
        assertThat(usage.cacheWriteInputTokens()).isEqualTo(100);
        assertThat(usage.cacheReadInputTokensReported()).isFalse();
    }

    @Test
    void doesNotTreatIncompleteInputAsACompleteSubsetBound() {
        var usage = new ProductProviderUsage(100, 0, 101, 10, 0, false, false, true, true, false);
        assertThat(usage.inputTokensReported()).isFalse();
        assertThat(usage.cacheWriteInputTokensReported()).isTrue();
    }
}
