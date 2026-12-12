package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolProgress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CommandProgressTest {
    @Test
    void closingAnIncompleteCaptureDoesNotInventEofOrPublishLateOutput() {
        var clock = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        List<ToolProgress> updates = new ArrayList<>();
        var progress = new CommandProgress(UnaryOperator.identity(),
                new ToolExecutionContext(Instant.MAX, () -> false, updates::add), clock.get(), clock::get);
        byte[] partial = {'a', (byte) 0xe7, (byte) 0x95};
        progress.started();
        progress.output("stdout", partial, 0, partial.length);
        progress.output("stderr", partial, 0, partial.length);
        progress.endOfStream("stderr");
        progress.settling();
        assertThat(updates.get(1).attributes()).containsEntry("stdoutTail", "a").containsEntry("stderrTail", "a�");
        progress.endOfStream("stdout");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        progress.heartbeat();
        assertThat(updates).hasSize(2);
    }

    @Test
    void boundedRunningReportsAlwaysLeaveOneFinalObservation() {
        var clock = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        List<ToolProgress> updates = new ArrayList<>();
        var progress = new CommandProgress(UnaryOperator.identity(),
                new ToolExecutionContext(Instant.MAX, () -> false, updates::add), clock.get(), clock::get);
        progress.started();
        for (int index = 0; index < 200; index++) {
            clock.addAndGet(TimeUnit.SECONDS.toNanos(31));
            progress.output("stdout", new byte[] {'x'}, 0, 1);
        }
        assertThat(updates).hasSize(127);
        progress.settling();
        assertThat(updates).hasSize(128);
        assertThat(updates.get(127).attributes()).containsEntry("phase", "settling").containsEntry("stdoutBytes", "200");
        progress.settling();
        assertThat(updates).hasSize(128);
    }

    @Test
    void lateReadersAndHeartbeatsCannotReopenTheFinalObservation() {
        var clock = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        List<ToolProgress> updates = new ArrayList<>();
        var context = new ToolExecutionContext(Instant.MAX, () -> false, updates::add);
        var progress = new CommandProgress(UnaryOperator.identity(), context, clock.get(), clock::get);
        byte[] original = "original".getBytes(StandardCharsets.UTF_8);
        byte[] late = "late".getBytes(StandardCharsets.UTF_8);
        progress.started();
        progress.output("stdout", original, 0, original.length);
        progress.settling();
        assertThat(updates).hasSize(2);
        assertThat(updates.get(1).attributes()).containsEntry("phase", "settling")
                .containsEntry("stdoutTail", "original").containsEntry("stdoutBytes", "8");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        progress.output("stdout", late, 0, late.length);
        progress.heartbeat();
        progress.started();
        progress.settling();
        assertThat(updates).hasSize(2);
        assertThat(updates.get(1).attributes()).containsEntry("stdoutTail", "original");
    }
}
