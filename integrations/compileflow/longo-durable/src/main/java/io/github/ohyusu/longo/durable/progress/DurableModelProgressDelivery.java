package io.github.ohyusu.longo.durable.progress;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.core.model.ModelAttemptProgress;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Application-owned transient observation delivery, shared across model bindings.
 *
 * <p>One lazily started worker invokes the observer outside the buffer lock. At
 * most 64 streams each retain 64 events and 65,536 payload characters, plus one
 * bounded batch being delivered. Adjacent text fragments coalesce up to the
 * existing ModelStreamEvent bound. A full stream closes with {@code truncated};
 * a saturated owner refuses new observation streams. Neither condition, a slow
 * observer, nor an observer exception changes model execution or its result.</p>
 *
 * <p>Close this resource after the Host. Close discards pending progress and
 * interrupts its worker without waiting for user code. An already selected
 * callback may finish; an uncooperative callback cannot create replacement
 * workers or block the Provider/control thread. No progress is retained for
 * restart, replay, recovery, accounting, or final-result adoption.</p>
 */
public final class DurableModelProgressDelivery implements AutoCloseable {
    private static final int MAX_STREAMS = 64;
    private static final int MAX_TEXT_FRAGMENT = 8_192;
    private static final AtomicLong WORKERS = new AtomicLong();
    private final Object lock = new Object();
    private final Consumer<? super DurableModelProgress> observer;
    private final Set<Stream> streams = new HashSet<>();
    private final LinkedHashSet<Stream> ready = new LinkedHashSet<>();
    private final ThreadPoolExecutor worker;
    private boolean draining;
    private boolean closed;
    private long rejectedStreams;
    private long observerFailures;

    /** @param observer application display/telemetry consumer; never an execution or adoption callback */
    public DurableModelProgressDelivery(Consumer<? super DurableModelProgress> observer) {
        this.observer = Objects.requireNonNull(observer, "observer");
        worker = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), task -> {
            Thread thread = new Thread(task, "longo-model-progress-" + WORKERS.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        worker.allowCoreThreadTimeOut(true);
    }

    /**
     * Opens an observation scope for the original dispatch. The caller closes it
     * on every exit, including await timeout; closing does not cancel the Provider.
     *
     * @param context original logical Model context
     * @param attempt original admitted Effect context
     * @return bounded nonblocking sink, or a no-op sink when observation is unavailable
     */
    public Stream open(ModelCallContext context, DurableEffectContext attempt) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(attempt, "attempt");
        return open(context.runId(), context.turnId(), attempt.effectId());
    }

    private Stream open(RunId runId, TurnId turnId, String effectId) {
        synchronized (lock) {
            if (closed || streams.size() >= MAX_STREAMS) {
                rejectedStreams++;
                return unobserved();
            }
            Stream stream = new Stream(this, runId, turnId, effectId, UUID.randomUUID().toString());
            streams.add(stream);
            return stream;
        }
    }

    /** @return no-op scope for an unconfigured observation consumer */
    public static Stream unobserved() {
        return Stream.UNOBSERVED;
    }

    /** @return observation streams refused by this owner; no model dispatch is refused */
    public long rejectedStreams() {
        synchronized (lock) { return rejectedStreams; }
    }

    /** @return isolated observer exceptions; model outcomes remain authoritative */
    public long observerFailures() {
        synchronized (lock) { return observerFailures; }
    }

    private void offer(Stream stream, ModelStreamEvent event) {
        synchronized (lock) {
            if (closed || stream.closed) return;
            stream.sequence++;
            int size = DurableModelProgress.characters(event);
            int lastIndex = stream.events.size() - 1;
            boolean merge = event instanceof ModelStreamEvent.OutputTextDelta text
                    && lastIndex >= 0 && stream.events.get(lastIndex) instanceof ModelStreamEvent.OutputTextDelta previous
                    && previous.text().length() + text.text().length() <= MAX_TEXT_FRAGMENT;
            if (size > DurableModelProgress.MAX_CHARACTERS - stream.characters
                    || !merge && stream.events.size() >= DurableModelProgress.MAX_EVENTS) {
                // Stop this projection rather than splice deltas across a lost attempt/tool boundary.
                stream.truncated = true;
                stream.closed = true;
            } else {
                if (merge) {
                    var previous = (ModelStreamEvent.OutputTextDelta) stream.events.get(lastIndex);
                    var text = (ModelStreamEvent.OutputTextDelta) event;
                    stream.events.set(lastIndex, new ModelStreamEvent.OutputTextDelta(previous.text() + text.text()));
                } else {
                    stream.events.add(event);
                }
                stream.characters += size;
            }
            ready.add(stream);
            schedule();
        }
    }

    private void finish(Stream stream) {
        synchronized (lock) {
            if (closed || stream.closed) return;
            stream.closed = true;
            ready.add(stream);
            schedule();
        }
    }

    private void schedule() {
        if (!draining) {
            draining = true;
            worker.execute(this::drain);
        }
    }

    private void drain() {
        while (true) {
            DurableModelProgress batch;
            synchronized (lock) {
                if (closed || ready.isEmpty()) {
                    draining = false;
                    return;
                }
                Stream stream = ready.iterator().next();
                ready.remove(stream);
                batch = new DurableModelProgress(stream.runId, stream.turnId, stream.effectId, stream.streamId,
                        stream.sequence, stream.events, stream.truncated, stream.closed);
                stream.events.clear();
                stream.characters = 0;
                if (stream.closed) streams.remove(stream);
            }
            try {
                observer.accept(batch);
            } catch (RuntimeException ignoredObservationFailure) {
                synchronized (lock) { observerFailures++; }
            }
        }
    }

    @Override public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            for (Stream stream : streams) {
                stream.closed = true;
                stream.events.clear();
                stream.characters = 0;
            }
            streams.clear();
            ready.clear();
        }
        worker.shutdownNow();
    }

    /** One dispatch's observation-only scope; all mutable fields belong to its delivery owner's lock. */
    public static final class Stream implements ModelAttemptProgress, AutoCloseable {
        private static final Stream UNOBSERVED = new Stream(null, null, null, null, null);
        private final DurableModelProgressDelivery owner;
        private final RunId runId;
        private final TurnId turnId;
        private final String effectId;
        private final String streamId;
        private final List<ModelStreamEvent> events = new ArrayList<>();
        private long sequence;
        private int characters;
        private boolean closed;
        private boolean truncated;
        private int attempt;
        private Stream active = this;

        private Stream(DurableModelProgressDelivery owner, RunId runId, TurnId turnId, String effectId, String streamId) {
            this.owner = owner;
            this.runId = runId;
            this.turnId = turnId;
            this.effectId = effectId;
            this.streamId = streamId;
        }

        @Override public void accept(ModelStreamEvent event) {
            if (owner != null && event != null) owner.offer(this, event);
        }

        @Override public Consumer<ModelStreamEvent> forAttempt(int number) {
            if (owner == null) return UNOBSERVED;
            synchronized (owner.lock) {
                if (active == null || number <= attempt || owner.closed) return UNOBSERVED;
                if (attempt != 0) {
                    // Seal the old sink before publishing the new one. A delayed
                    // callback still targets its own stream, never the active one.
                    if (active != UNOBSERVED) owner.finish(active);
                    active = owner.open(runId, turnId, effectId);
                }
                attempt = number;
                return active;
            }
        }

        @Override public void close() {
            if (owner == null) return;
            synchronized (owner.lock) {
                if (active != null && active != UNOBSERVED) owner.finish(active);
                active = null;
            }
        }
    }
}
