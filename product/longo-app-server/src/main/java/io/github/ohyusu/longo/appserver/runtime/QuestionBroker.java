package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Exact-identity Product question bridge released only after wire acknowledgement.
 */
final class QuestionBroker implements CodeQuestionProvider, AutoCloseable {
    private static final int MAX_PENDING = 32;
    private final boolean enabled;
    private final Clock clock;
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final List<Notice> unpublished = new ArrayList<>();
    private Consumer<Notice> listener;
    private boolean closed;

    QuestionBroker(boolean enabled, Clock clock) {
        this.enabled = enabled;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public boolean available() {
        return enabled;
    }

    @Override
    public CompletionStage<Answer> ask(Request request) {
        Objects.requireNonNull(request, "request");
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        synchronized (this) {
            if (closed) {
                answer.completeExceptionally(new IllegalStateException("Question bridge is closed"));
            } else if (!enabled) {
                answer.completeExceptionally(new IllegalStateException("Client did not negotiate question requests"));
            } else if (pending.size() >= MAX_PENDING) {
                answer.completeExceptionally(new IllegalStateException("Question capacity is exhausted"));
            } else if (pending.containsKey(request.interactionId())) {
                answer.completeExceptionally(new IllegalStateException("Duplicate question identity"));
            } else if (!request.expiresAt().isAfter(clock.instant())) {
                answer.completeExceptionally(new IllegalStateException("Question already expired"));
            } else {
                Pending value = new Pending(request, answer);
                pending.put(request.interactionId(), value);
                answer.whenComplete((ignored, failure) -> {
                    synchronized (QuestionBroker.this) {
                        pending.remove(request.interactionId(), value);
                    }
                });
                unpublished.add(new Notice(request));
            }
        }
        publish();
        return answer;
    }

    void attach(Consumer<Notice> value) {
        synchronized (this) {
            if (listener != null) {
                throw new IllegalStateException("Question listener is already attached");
            }
            listener = Objects.requireNonNull(value, "value");
        }
        publish();
    }

    synchronized boolean isPending(String interactionId) {
        Pending value = pending.get(interactionId);
        return value != null && !value.claimed();
    }

    Decision claim(AppProtocol.QuestionAnswerParams response) {
        Objects.requireNonNull(response, "response");
        Pending value;
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("Question bridge is closed");
            }
            value = pending.get(response.interactionId());
            if (value == null || value.claimed()) {
                throw new IllegalArgumentException("Question identity is not pending");
            }
            if (!value.request().allowFreeText() && !value.request().options().contains(response.answer())) {
                throw new IllegalArgumentException("Answer must match one offered option");
            }
            if (!value.request().expiresAt().isAfter(clock.instant())) {
                pending.remove(response.interactionId());
                value.future().completeExceptionally(new IllegalStateException("Question expired before answer"));
                throw new IllegalArgumentException("Question identity has expired");
            }
            value.claimed(true);
        }
        Answer answer = new Answer(response.answer(), clock.instant());
        return new Decision(value.request(), answer, () -> {
            synchronized (QuestionBroker.this) {
                if (closed || pending.get(response.interactionId()) != value) {
                    return;
                }
                pending.remove(response.interactionId(), value);
            }
            value.future().complete(answer);
        });
    }

    private void publish() {
        Consumer<Notice> current;
        List<Notice> notices;
        synchronized (this) {
            current = listener;
            if (current == null || unpublished.isEmpty()) {
                return;
            }
            notices = List.copyOf(unpublished);
            unpublished.clear();
        }
        notices.forEach(current);
    }

    @Override
    public void close() {
        List<CompletableFuture<Answer>> unresolved;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            unresolved = pending.values().stream().map(Pending::future).toList();
            pending.clear();
            unpublished.clear();
        }
        unresolved.forEach(future -> future.completeExceptionally(
                new IllegalStateException("Question bridge closed before answer")));
    }

    record Notice(Request request) {}

    record Decision(Request request, Answer answer, Runnable release) {
        Decision {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(answer, "answer");
            Objects.requireNonNull(release, "release");
        }
    }

    private static final class Pending {
        private final Request request;
        private final CompletableFuture<Answer> future;
        private boolean claimed;

        Pending(Request request, CompletableFuture<Answer> future) {
            this.request = request;
            this.future = future;
        }

        Request request() {
            return request;
        }

        CompletableFuture<Answer> future() {
            return future;
        }

        boolean claimed() {
            return claimed;
        }

        void claimed(boolean value) {
            claimed = value;
        }
    }
}
