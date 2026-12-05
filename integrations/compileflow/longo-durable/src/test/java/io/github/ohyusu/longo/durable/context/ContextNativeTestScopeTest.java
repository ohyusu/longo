package io.github.ohyusu.longo.durable.context;

import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ContextNativeTestScopeTest {
    @Test
    void publicWorkerAdmitsOriginalClaimAndClearsScope() {
        AtomicInteger entered = new AtomicInteger();
        String result = ContextNativeTestScope.run(DurableContextProcessActionsTest.RUN,
                DurableContextProcessActionsTest.LOAD, () -> {
                    var authority = EffectInvocation.current().orElseThrow();
                    assertThat(authority.runId()).isEqualTo(DurableContextProcessActionsTest.RUN);
                    assertThat(authority.effectId()).isEqualTo(DurableContextProcessActionsTest.LOAD);
                    entered.incrementAndGet();
                    return "native";
                });
        assertThat(result).isEqualTo("native");
        assertThat(entered.get()).isEqualTo(1);
        assertThat(EffectInvocation.current()).isEmpty();
    }

    @Test
    void rejectedNativeAdmissionDoesNotEnterCallback() {
        AtomicInteger entered = new AtomicInteger();
        assertThatThrownBy(() -> ContextNativeTestScope.run(DurableContextProcessActionsTest.RUN,
                DurableContextProcessActionsTest.LOAD, false, entered::incrementAndGet))
                .hasMessage("Native test invocation was not admitted");
        assertThat(entered.get()).isZero();
        assertThat(EffectInvocation.current()).isEmpty();
    }

    @Test
    void failingCallbackRetainsOriginalFailureAndClearsScope() {
        RuntimeException failure = new IllegalStateException("original action failure");
        Throwable actual = catchThrowable(() -> ContextNativeTestScope.run(DurableContextProcessActionsTest.RUN,
                DurableContextProcessActionsTest.LOAD, () -> { throw failure; }));
        assertThat(actual).isSameAs(failure);
        assertThat(EffectInvocation.current()).isEmpty();
    }
}
