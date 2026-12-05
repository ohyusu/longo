package io.github.ohyusu.longo.api.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ToolExecutionContextTest {
    @Test
    void observersDoNotChangeTheOriginalLogicalValue() {
        CancellationToken token = () -> false;
        ToolExecutionContext original = new ToolExecutionContext(Instant.MAX, token);
        AtomicReference<ToolProgress> observed = new AtomicReference<>();
        ToolExecutionContext observing = new ToolExecutionContext(Instant.MAX, token, observed::set);
        Map<ToolExecutionContext, String> values = new HashMap<>();
        values.put(original, "same logical deadline and cancellation");

        ToolProgress progress = new ToolProgress("command.output", Map.of("phase", "running"));
        observing.reportProgress(progress);
        original.reportProgress(progress);

        assertThat(observed).hasValue(progress);
        assertThat(observing).isEqualTo(original);
        assertThat(original).isEqualTo(observing);
        assertThat(observing.hashCode()).isEqualTo(31 * Instant.MAX.hashCode() + token.hashCode());
        assertThat(values.get(observing)).isEqualTo("same logical deadline and cancellation");
        assertThat(observing.toString())
            .isEqualTo("ToolExecutionContext[deadline=" + Instant.MAX + ", cancellationToken=" + token + "]");
        assertThat(original).isNotEqualTo(new ToolExecutionContext(Instant.MIN, token));
        assertThat(original).isNotEqualTo(new ToolExecutionContext(Instant.MAX, () -> true));
        assertThat(original).isNotEqualTo(null).isNotEqualTo(Instant.MAX);
    }

    @Test
    void observationalProgressFailureCannotChangeToolExecution() {
        ToolExecutionContext context = new ToolExecutionContext(Instant.MAX, () -> false, ignored -> {
            throw new IllegalStateException("observer unavailable");
        });

        assertThatCode(() -> context.reportProgress(new ToolProgress("command.output", Map.of("phase", "running"))))
            .doesNotThrowAnyException();
    }
}
