package io.github.ohyusu.longo.testkit;

import java.util.Collections;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.EventCode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Flow subscriber that captures a full run event stream for assertions.
 */
public final class EventProbe implements Flow.Subscriber<AgentEvent> {
    private final List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
    private final CompletableFuture<Void> terminal = new CompletableFuture<>();

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        subscription.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(AgentEvent item) {
        events.add(Objects.requireNonNull(item, "item"));
    }

    @Override
    public void onError(Throwable throwable) {
        terminal.completeExceptionally(throwable);
    }

    @Override
    public void onComplete() {
        terminal.complete(null);
    }

    /**
     * Waits for normal or exceptional stream termination.
     *
     * @param timeout maximum wait
     * @return this probe after normal completion
     * @throws AssertionError on timeout, exceptional completion or
     *         interruption; interruption restores the caller's interrupt flag
     */
    public EventProbe await(Duration timeout) {
        try {
            terminal.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            return this;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for event stream completion", interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            throw new AssertionError("Event stream did not complete", failure);
        }
    }

    /**
     * @return immutable snapshot of events observed so far
     */
    public List<AgentEvent> events() {
        synchronized (events) {
            return List.copyOf(events);
        }
    }

    /**
     * @return event codes observed so far in sequence order
     */
    public List<EventCode> codes() {
        return events().stream().map(AgentEvent::code).toList();
    }
}
