package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolProgress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/**
 * Coalesces command output into small replaceable snapshots. Full bytes
 * continue to flow only to ArtifactStore; these tails are UX hints and
 * never participate in command settlement.
 */
final class CommandProgress {
    private static final int LIVE_TAIL_BYTES = 1_536;
    private static final int LIVE_TAIL_CHARACTERS = 1_400;
    private static final int MAX_REPORTS = 128;
    private final UnaryOperator<String> redact;
    private final LongSupplier nanoTime;
    private final ToolExecutionContext context;
    private final long startedAtNanos;
    private final CommandProgressTail stdout = new CommandProgressTail(LIVE_TAIL_BYTES);
    private final CommandProgressTail stderr = new CommandProgressTail(LIVE_TAIL_BYTES);
    private long lastReportNanos;
    private int reports;
    private boolean closed;

    CommandProgress(UnaryOperator<String> redact, ToolExecutionContext context, long startedAtNanos, LongSupplier nanoTime) {
        this.redact = redact;
        this.context = context;
        this.startedAtNanos = startedAtNanos;
        this.nanoTime = nanoTime;
    }

    synchronized void started() {
        report("running", true, false);
    }

    synchronized void output(String stream, byte[] value, int offset, int length) {
        if (closed) return;
        tail(stream).append(value, offset, length);
        report("running", false, false);
    }

    synchronized void endOfStream(String stream) {
        if (!closed) tail(stream).finish();
    }

    private CommandProgressTail tail(String stream) {
        return stream.equals("stdout") ? stdout : stderr;
    }

    synchronized void heartbeat() {
        report("running", false, false);
    }

    synchronized void settling() {
        if (closed) return;
        // A timed-out capture may still have a pipe worker. Its late bytes cannot reopen this view.
        closed = true;
        report("settling", true, true);
    }

    private void report(String phase, boolean force, boolean terminal) {
        int limit = terminal ? MAX_REPORTS : MAX_REPORTS - 1;
        if ((closed && !terminal) || reports >= limit) {
            return;
        }
        long now = nanoTime.getAsLong();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, now - startedAtNanos));
        long intervalMillis = elapsedMillis < 5_000L
                ? 250L
                : elapsedMillis < 30_000L ? 1_000L : elapsedMillis < 300_000L ? 5_000L : 30_000L;
        if (!force && lastReportNanos != 0L && now - lastReportNanos < TimeUnit.MILLISECONDS.toNanos(intervalMillis)) {
            return;
        }
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("phase", phase);
        facts.put("elapsedMillis", Long.toString(elapsedMillis));
        facts.put("stdoutBytes", Long.toString(stdout.totalBytes()));
        facts.put("stderrBytes", Long.toString(stderr.totalBytes()));
        String stdoutText = redact.apply(stdout.render());
        String stderrText = redact.apply(stderr.render());
        facts.put("stdoutTail", liveText(stdoutText));
        facts.put("stderrTail", liveText(stderrText));
        facts.put("stdoutTruncated", Boolean.toString(stdout.truncated() || stdoutText.length() > LIVE_TAIL_CHARACTERS));
        facts.put("stderrTruncated", Boolean.toString(stderr.truncated() || stderrText.length() > LIVE_TAIL_CHARACTERS));
        lastReportNanos = now;
        reports++;
        context.reportProgress(new ToolProgress("command.output", Map.copyOf(facts)));
    }

    private static String liveText(String redacted) {
        if (redacted.length() <= LIVE_TAIL_CHARACTERS) {
            return redacted;
        }
        int start = redacted.length() - LIVE_TAIL_CHARACTERS;
        if (Character.isLowSurrogate(redacted.charAt(start))) {
            start++;
        }
        return redacted.substring(start);
    }

}
