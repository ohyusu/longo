package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.session.ModelProgressResponse.Preview;
import io.github.ohyusu.longo.durable.progress.DurableModelProgress;
import io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Application-owned display state. It never queries a database or owns execution/admission facts. */
final class ManagedModelProgress implements AutoCloseable {
    static final int MAX_RUNS = 64;
    static final long CLOSED_RETENTION_NANOS = TimeUnit.SECONDS.toNanos(60);
    private final Object lock = new Object();
    private final Map<String, Current> runs = new LinkedHashMap<>();
    // Only this owner's bounded Delivery can call accept. Refused live scopes cannot exceed its 64-stream bound.
    private final Set<String> refusedStreams = new HashSet<>();
    private final LongSupplier nanoTime;
    private final DurableModelProgressDelivery delivery = new DurableModelProgressDelivery(this::accept);
    private boolean closed;

    ManagedModelProgress() { this(System::nanoTime); }

    ManagedModelProgress(LongSupplier nanoTime) {
        this.nanoTime = java.util.Objects.requireNonNull(nanoTime);
    }

    DurableModelProgressDelivery delivery() { return delivery; }

    Optional<Preview> snapshot(String runId) {
        synchronized (lock) {
            if (closed) return Optional.empty();
            expire(nanoTime.getAsLong());
            Current current = runs.get(runId);
            return current == null ? Optional.empty() : Optional.of(new Preview(current.streamId, current.sequence,
                    current.text.toString(), current.truncated, current.closed));
        }
    }

    private void accept(DurableModelProgress batch) {
        synchronized (lock) {
            if (closed) return;
            if (refusedStreams.contains(batch.streamId())) {
                if (batch.observationClosed()) refusedStreams.remove(batch.streamId());
                return;
            }
            long now = nanoTime.getAsLong();
            expire(now);
            String run = batch.runId().value();
            Current current = runs.get(run);
            if (current == null) {
                if (runs.size() >= MAX_RUNS) {
                    var oldestClosed = runs.entrySet().stream().filter(entry -> entry.getValue().closed).findFirst();
                    oldestClosed.ifPresent(entry -> runs.remove(entry.getKey()));
                }
                if (runs.size() >= MAX_RUNS) {
                    // Do not evict an active preview, block a model, or later splice in this stream's missing prefix.
                    if (!batch.observationClosed()) refusedStreams.add(batch.streamId());
                    return;
                }
                current = new Current(batch.streamId());
                runs.put(run, current);
            } else if (!current.streamId.equals(batch.streamId())) {
                current = new Current(batch.streamId());
                runs.put(run, current);
            }
            current.sequence = batch.throughSequence();
            for (var event : batch.events()) {
                if (!(event instanceof ModelStreamEvent.OutputTextDelta delta) || current.truncated) continue;
                int remaining = Preview.MAX_CHARACTERS - current.text.length();
                int length = Math.min(remaining, delta.text().length());
                if (length > 0 && length < delta.text().length()
                        && Character.isHighSurrogate(delta.text().charAt(length - 1))) length--;
                current.text.append(delta.text(), 0, length);
                if (length < delta.text().length()) current.truncated = true;
            }
            current.truncated |= batch.truncated();
            current.closed = batch.observationClosed();
            if (current.closed) current.closedAt = now;
        }
    }

    private void expire(long now) {
        runs.values().removeIf(value -> value.closed && now - value.closedAt >= CLOSED_RETENTION_NANOS);
    }

    @Override public void close() {
        delivery.close();
        synchronized (lock) {
            closed = true;
            runs.clear();
            refusedStreams.clear();
        }
    }

    private static final class Current {
        private final String streamId;
        private final StringBuilder text = new StringBuilder();
        private long sequence;
        private boolean truncated;
        private boolean closed;
        private long closedAt;

        private Current(String streamId) { this.streamId = streamId; }
    }
}
