package com.alibaba.compileflow.agent.testkit;

import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.event.EventCode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/** Flow subscriber that captures a full run event stream for assertions. */
public final class EventProbe implements Flow.Subscriber<AgentEvent> {

    private final List<AgentEvent> events =
            java.util.Collections.synchronizedList(new ArrayList<>());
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

    public EventProbe await(Duration timeout) {
        try {
            terminal.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            return this;
        } catch (Exception failure) {
            throw new AssertionError("Event stream did not complete", failure);
        }
    }

    public List<AgentEvent> events() {
        synchronized (events) {
            return List.copyOf(events);
        }
    }

    public List<EventCode> codes() {
        return events().stream().map(AgentEvent::code).toList();
    }
}
