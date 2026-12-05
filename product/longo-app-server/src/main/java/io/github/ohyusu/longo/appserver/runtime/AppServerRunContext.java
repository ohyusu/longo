package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.code.CodeAgentRun;
import java.util.Objects;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live protocol context whose resource cleanup may outlast its event retention.
 */
final class AppServerRunContext implements AutoCloseable {
    private final String sessionId;
    private final CodeRunIntent intent;
    private final CodeTask task;
    private final ApprovalBroker approvals;
    private final QuestionBroker questions;
    private final CodeAgentRun run;
    private final RunEventProjector projection;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CompletableFuture<Void> cleanup = new CompletableFuture<>();
    private volatile boolean terminal;

    AppServerRunContext(String sessionId, CodeRunIntent intent, CodeTask task, ApprovalBroker approvals,
            QuestionBroker questions, CodeAgentRun run, RunEventProjector projection) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.intent = Objects.requireNonNull(intent, "intent");
        this.task = Objects.requireNonNull(task, "task");
        this.approvals = Objects.requireNonNull(approvals, "approvals");
        this.questions = Objects.requireNonNull(questions, "questions");
        this.run = Objects.requireNonNull(run, "run");
        this.projection = Objects.requireNonNull(projection, "projection");
    }

    String sessionId() {
        return sessionId;
    }

    CodeRunIntent intent() {
        return intent;
    }

    String runId() {
        return run.id().value();
    }

    CodeTask task() {
        return task;
    }

    ApprovalBroker approvals() {
        return approvals;
    }

    QuestionBroker questions() {
        return questions;
    }

    CodeAgentRun run() {
        return run;
    }

    RunEventProjector projection() {
        return projection;
    }

    boolean terminal() {
        // Runtime terminal can precede command settlement and Product
        // projection. Such a task still owns admission and cannot be evicted.
        return terminal || run.outcome().toCompletableFuture().isDone();
    }

    void markTerminal() {
        terminal = true;
    }

    void cancel(String reason) {
        if (!terminal()) {
            run.cancel(reason);
        }
        approvals.close();
        questions.close();
    }

    void disconnected(String reason) {
        if (task.survivesTransportClose()) {
            task.detached();
        } else {
            cancel(reason);
        }
    }

    @Override
    public void close() {
        closeAsync();
    }

    CompletionStage<Void> cleanupCompletion() {
        return cleanup.minimalCompletionStage();
    }

    CompletionStage<Void> closeAsync() {
        if (closed.compareAndSet(false, true)) {
            closeResources(task, approvals, questions, cleanup);
        }
        return cleanup.minimalCompletionStage();
    }

    CompletionStage<Void> retire(String reason) {
        Throwable first = null;
        try {
            disconnected(reason);
        } catch (Throwable failure) {
            first = failure;
        }
        Throwable disconnectFailure = first;
        CompletableFuture<Void> retired = new CompletableFuture<>();
        try {
            closeAsync().whenComplete((ignored, failure) -> completeCleanup(retired, disconnectFailure, failure));
        } catch (Throwable failure) {
            completeCleanup(retired, disconnectFailure, failure);
        }
        return retired.minimalCompletionStage();
    }

    static CompletionStage<Void> closeUnattachedTask(CodeTask task, ApprovalBroker approvals,
            QuestionBroker questions) {
        CompletableFuture<Void> cleanup = new CompletableFuture<>();
        closeResources(task, approvals, questions, cleanup);
        return cleanup.minimalCompletionStage();
    }

    private static void closeResources(CodeTask task, ApprovalBroker approvals, QuestionBroker questions,
            CompletableFuture<Void> cleanup) {
        Throwable first = null;
        for (Runnable close : List.<Runnable>of(task::detached, approvals::close, questions::close)) {
            try {
                close.run();
            } catch (Throwable failure) {
                if (first == null) {
                    first = failure;
                } else if (first != failure) {
                    first.addSuppressed(failure);
                }
            }
        }
        Throwable initialFailure = first;
        try {
            task
                .closeAsync()
                .whenComplete((ignored, failure) -> completeCleanup(cleanup, initialFailure, failure));
        } catch (Throwable failure) {
            completeCleanup(cleanup, initialFailure, failure);
        }
    }

    private static void completeCleanup(CompletableFuture<Void> cleanup, Throwable first, Throwable last) {
        if (first != null && last != null && first != last) {
            first.addSuppressed(last);
        }
        Throwable failure = first == null ? last : first;
        if (failure == null) {
            cleanup.complete(null);
        } else {
            cleanup.completeExceptionally(failure);
        }
    }
}
