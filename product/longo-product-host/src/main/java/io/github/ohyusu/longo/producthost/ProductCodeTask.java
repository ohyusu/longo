package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.producthost.LongoCodeProductHost.DeferredTitleGeneration;
import io.github.ohyusu.longo.producthost.context.ConversationCompactionProjector;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetry;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.runtime.CodeRunEvidenceProjection;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Owns one Product run's admission, terminal publication and safe resource release.
 */
final class ProductCodeTask implements ProductTaskLifecycle {
    // A closing task must outlive its transport and its evicted RunContext.
    // Failed settlement deliberately retains its workspace fence.
    private static final Set<ProductCodeTask> RETAINED_TASK_CLEANUPS = ConcurrentHashMap.newKeySet();
    private static final Executor TASK_LIFECYCLE_EXECUTOR =
            action -> {
        Thread thread = new Thread(action, "longo-product-task-lifecycle");
        thread.setDaemon(false);
        thread.start();
    };
    private final CodeAgentService service;
    private final AgentRunner runner;
    private final CodeWorkspace workspace;
    private final ProductModelHandle model;
    private final WorkspaceRunLeases.RunLease runLease;
    private final ProductSessionStore sessions;
    private final Optional<SessionId> sessionId;
    private final Optional<ProductDeliveryRecoveryStore> recoveryStore;
    private final Optional<ProductRunEvidenceStore> evidenceStore;
    private final ProductProviderTelemetry providerTelemetry;
    private volatile Map<String, Object> runPresentationDetails;
    private final DeferredTitleGeneration titleGeneration;
    private final Optional<ConversationCompactionProjector> conversationCompaction;
    private final Object lifecycle = new Object();
    private final CompletableFuture<Void> cleanup = new CompletableFuture<>();
    private CodeAgentRun active;
    private CodeAgentRun unfinalized;
    private final CompletableFuture<Boolean> eventCompleteness = new CompletableFuture<>();
    private boolean finalizerEntered;
    private boolean finalizerSuspended;
    private boolean closeRequested;
    private volatile Throwable closeRequestFailure;

    ProductCodeTask(CodeAgentService service, AgentRunner runner, CodeWorkspace workspace, ProductModelHandle model,
            WorkspaceRunLeases.RunLease runLease, ProductSessionStore sessions, Optional<SessionId> sessionId,
            CodeRunIntent intent, Optional<ProductDeliveryRecoveryStore> recoveryStore,
            Optional<ProductRunEvidenceStore> evidenceStore, ProductProviderTelemetry providerTelemetry,
            Map<String, Object> runPresentationDetails, DeferredTitleGeneration titleGeneration,
            Optional<ConversationCompactionProjector> conversationCompaction) {
        this.service = Objects.requireNonNull(service, "service");
        this.runner = Objects.requireNonNull(runner, "runner");
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.model = Objects.requireNonNull(model, "model");
        this.runLease = Objects.requireNonNull(runLease, "runLease");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(intent, "intent");
        this.recoveryStore = Objects.requireNonNull(recoveryStore, "recoveryStore");
        this.evidenceStore = Objects.requireNonNull(evidenceStore, "evidenceStore");
        this.providerTelemetry = Objects.requireNonNull(providerTelemetry, "providerTelemetry");
        this.runPresentationDetails = Map.copyOf(runPresentationDetails);
        this.titleGeneration = Objects.requireNonNull(titleGeneration, "titleGeneration");
        this.conversationCompaction = Objects.requireNonNull(conversationCompaction, "conversationCompaction");
    }

    @Override
    public CodeAgentService service() {
        return service;
    }

    @Override
    public CodeAgentRun start(AgentRequest request) {
        synchronized (lifecycle) {
            if (closeRequested) {
                throw new IllegalStateException("Product task is closed");
            }
            if (active != null) {
                throw new IllegalStateException("Product task admits exactly one coding run");
            }
            long taskBriefRevision = taskBriefRevision(request);
            request
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.USER)
                .findFirst()
                .ifPresent(titleGeneration::prepare);
            CodeAgentRun started = service.start(request);
            Map<String, Object> admittedDetails = new LinkedHashMap<>(runPresentationDetails);
            // These are the limits of the admitted request, not Host defaults or
            // an adapter's estimate. Decimal strings preserve Long.MAX_VALUE in JSON.
            admittedDetails.put("runLimits", runLimitsEvidence(request.limits()));
            runPresentationDetails = Map.copyOf(admittedDetails);
            unfinalized = started;
            if (evidenceStore.isPresent()) {
                started.events().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                    private boolean complete;
                    @Override public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }
                    @Override public void onNext(io.github.ohyusu.longo.api.event.AgentEvent event) {
                        if (event.attributes().containsKey("eventProjectionComplete")) {
                            complete = Boolean.parseBoolean(event.attributes().get("eventProjectionComplete"));
                        }
                    }
                    @Override public void onError(Throwable failure) { eventCompleteness.complete(false); }
                    @Override public void onComplete() { eventCompleteness.complete(complete); }
                });
            }
            active = started.finalizeOutcome((outcome, failure) -> finalizeProductOutcome(outcome, failure,
                            taskBriefRevision), TASK_LIFECYCLE_EXECUTOR);
            return active;
        }
    }

    private CodeRunOutcome finalizeProductOutcome(CodeRunOutcome outcome, Throwable failure, long taskBriefRevision) {
        synchronized (lifecycle) {
            if (finalizerSuspended) {
                throw new IllegalStateException(
                        "Product terminal projection was suspended; retained admission requires recovery");
            }
            finalizerEntered = true;
        }
        workspace.stopMutationAdmission();
        // Includes exceptional Runtime/assessment completion. Neither an
        // exception nor a cancellation acknowledgement is settlement.
        awaitSettlement();
        try {
            conversationCompaction.ifPresent(ConversationCompactionProjector::close);
            if (failure != null) {
                throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
            }
            CodeRunOutcome published = finalizeOutcome(outcome, taskBriefRevision);
            if (runner instanceof ProductRetainedExecution retained) {
                retained.published(published);
            }
            return published;
        } finally {
            releaseLease();
        }
    }

    @Override
    public Map<String, Object> providerUsageDetails() {
        return providerUsageEvidence();
    }

    private Map<String, Object> providerUsageEvidence() {
        Map<String, Object> details = new LinkedHashMap<>(providerTelemetry.evidenceData());
        titleGeneration
            .usageDetails()
            .ifPresent(usage -> details.put("auxiliaryProviderUsage", List.of(usage)));
        return Map.copyOf(details);
    }

    @Override
    public Map<String, Object> runPresentationDetails() {
        return runPresentationDetails;
    }

    private CodeRunOutcome finalizeOutcome(CodeRunOutcome outcome, long taskBriefRevision) {
        conversationCompaction.ifPresent(ConversationCompactionProjector::close);
        if (sessionId.isEmpty()) {
            return outcome;
        }
        CodeRunOutcome finalized = finalizeDeliveryRecovery(outcome);
        if (evidenceStore.isEmpty()) {
            return finalized;
        }
        try {
            SessionId exactSession = sessionId.orElseThrow();
            long sessionVersion = sessions.head(exactSession).toCompletableFuture().join().version();
            CodeSessionRunEvidence captured = CodeRunEvidenceProjection.capture(exactSession, sessionVersion, finalized,
                    service.workspaceDiff(), eventCompleteness.completeOnTimeout(false, 5,
                            java.util.concurrent.TimeUnit.SECONDS).join(), providerUsageEvidence(), runPresentationDetails);
            Map<String, Object> data = new LinkedHashMap<>(captured.data());
            data.put("taskBriefRevision", taskBriefRevision);
            workspace.evidence().trustedVerifierSpec(finalized.verification().commandDigest())
                .ifPresent(spec -> evidenceStore.orElseThrow().writeTrustedVerifierSpec(exactSession, captured.runId(), spec));
            evidenceStore
                .orElseThrow()
                .write(new CodeSessionRunEvidence(captured.sessionId(), captured.sessionVersion(), captured.runId(),
                                captured.occurredAt(), captured.terminalType(), data, captured.diffEntries()),
                        service::readArtifact);
            return finalized;
        } catch (RuntimeException failure) {
            return evidenceFailure(finalized);
        }
    }

    private static Map<String, String> runLimitsEvidence(RunLimits limits) {
        return Map.of(
                "maxProviderTurns", Integer.toString(limits.maxProviderTurns()),
                "maxToolCalls", Integer.toString(limits.maxToolCalls()),
                "maxInputTokens", Long.toString(limits.maxInputTokens()),
                "maxOutputTokens", Long.toString(limits.maxOutputTokens()),
                "maxOutputCharacters", Long.toString(limits.maxOutputCharacters()),
                "maxDuration", limits.maxDuration().toString(),
                "maxCost", limits.maxCost().toPlainString(),
                "maxInputMessages", Integer.toString(limits.maxInputMessages()),
                "maxInputCharacters", Long.toString(limits.maxInputCharacters()),
                "usageEvidencePolicy", limits.usageEvidencePolicy().name());
    }

    private static long taskBriefRevision(AgentRequest request) {
        return request
            .messages()
            .stream()
            .filter(message -> message.role() == MessageRole.USER)
            .findFirst()
            .map(message -> taskBriefRevision(message.metadata()))
            .orElse(0L);
    }

    static long taskBriefRevision(Map<String, String> metadata) {
        return ProductTaskMetadata.taskBriefRevision(metadata);
    }

    private CodeRunOutcome finalizeDeliveryRecovery(CodeRunOutcome outcome) {
        if (outcome.status() == CodeRunOutcome.Status.UNKNOWN) {
            return outcome;
        }
        try {
            SessionId exactSession = sessionId.orElseThrow();
            Optional<CodeDeliveryRecoveryState> outstanding = service.deliveryRecoveryState();
            if (outstanding.isPresent()) {
                ProductDeliveryRecoveryStore exactStore = recoveryStore.orElseThrow(() -> new IllegalStateException(
                        "Owner-private delivery-recovery state is unavailable"));
                exactStore.write(exactSession, outstanding.orElseThrow());
            } else if (outcome.status() == CodeRunOutcome.Status.COMPLETED
                    || outcome.status() == CodeRunOutcome.Status.ANSWERED) {
                recoveryStore.ifPresent(value -> value.clear(exactSession));
            }
            return outcome;
        } catch (RuntimeException failure) {
            return new CodeRunOutcome(outcome.status() == CodeRunOutcome.Status.COMPLETED
                    || outcome.status() == CodeRunOutcome.Status.ANSWERED
                    ? CodeRunOutcome.Status.UNKNOWN
                    : CodeRunOutcome.Status.PARTIAL, "code.delivery-recovery-state-failed",
                    "The coding result exists, but its partial-delivery recovery state could not be published atomically",
                    outcome.runtimeResult(), outcome.changes(), outcome.verification(), outcome.execution(),
                    outcome.artifacts());
        }
    }

    private static CodeRunOutcome evidenceFailure(CodeRunOutcome outcome) {
        return new CodeRunOutcome(outcome.status() == CodeRunOutcome.Status.UNKNOWN
                ? CodeRunOutcome.Status.UNKNOWN
                : CodeRunOutcome.Status.PARTIAL, "code.run-evidence-publication-failed",
                "Restart-safe Product evidence could not be published atomically",
                outcome.runtimeResult(), outcome.changes(), outcome.verification(), outcome.execution(),
                outcome.artifacts());
    }

    @Override
    public void close() {
        closeAsync();
    }

    @Override
    public boolean survivesTransportClose() {
        return runner instanceof ProductRetainedExecution;
    }

    @Override
    public void detached() {
        if (runner instanceof ProductRetainedExecution retained) {
            retained.detached();
        }
    }

    @Override
    public CompletionStage<Void> closeAsync() {
        if (runner instanceof ProductRetainedExecution retained) {
            retained.detached();
            return CompletableFuture.completedFuture(null);
        }
        return closeOwnedResources(true);
    }

    public CompletionStage<Void> suspendRetainedExecution() {
        return closeOwnedResources(false);
    }

    private CompletionStage<Void> closeOwnedResources(boolean cancel) {
        CodeAgentRun closing;
        boolean awaitFinalizer;
        synchronized (lifecycle) {
            if (closeRequested) {
                return cleanup.minimalCompletionStage();
            }
            closeRequested = true;
            RETAINED_TASK_CLEANUPS.add(this);
            Optional<CodeAgentRun> admitted = service.stopAdmission();
            workspace.stopMutationAdmission();
            closing = active == null ? admitted.orElse(null) : active;
            awaitFinalizer = !cancel && active != null
                    && (finalizerEntered || unfinalized.outcome().toCompletableFuture().isDone()
                    || runner instanceof AgentRunHandle handle && handle.result().toCompletableFuture().isDone());
            if (!cancel && !awaitFinalizer) {
                // The Host has drained workers and observers. A WAITING Run
                // need not finish, but no late completion may publish using
                // resources that suspension is about to close.
                finalizerSuspended = true;
            }
        }
        if (awaitFinalizer) {
            closing
                .outcome()
                .whenComplete((ignored, failure) -> TASK_LIFECYCLE_EXECUTOR.execute(this::cleanupResources));
        } else if (closing == null || !cancel) {
            // Nothing was admitted, or the Durable Host has drained its worker;
            // the retained admission survives resource release in either case.
            cleanupResources();
        } else if (closing == active && closing.outcome().toCompletableFuture().isDone()) {
            TASK_LIFECYCLE_EXECUTOR.execute(this::cleanupResources);
        } else {
            // Keep Runner executors, workspace and provider resources alive
            // while the admitted operations and Product finalizer settle.
            try {
                closing.cancel("Product task was closed");
            } catch (Throwable failure) {
                closeRequestFailure = failure;
            } finally {
                closing
                    .outcome()
                    .whenComplete((ignored, failure) -> TASK_LIFECYCLE_EXECUTOR.execute(this::cleanupResources));
            }
        }
        return cleanup.minimalCompletionStage();
    }

    private void cleanupResources() {
        try {
            awaitSettlement();
        } catch (Throwable failure) {
            cleanup.completeExceptionally(failure);
            return;
        }
        Throwable failure = closeRequestFailure;
        for (Runnable close :
                List.<Runnable>of(() -> conversationCompaction.ifPresent(ConversationCompactionProjector::close),
                        titleGeneration::close, runner::close, workspace::close, model::close, this::releaseLease)) {
            try {
                close.run();
            } catch (Throwable closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else if (failure != closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
        Throwable resourceFailure = failure;
        // Title work is independent of workspace ownership and the coding outcome,
        // but task closure still owns the handle opened by that background worker.
        // Release all settled main-task resources before observing its cleanup.
        titleGeneration.closeAsync().whenComplete((ignored, titleFailure) -> {
            Throwable combined = resourceFailure;
            Throwable exactTitleFailure = titleFailure;
            while (exactTitleFailure instanceof CompletionException completion && completion.getCause() != null) {
                exactTitleFailure = completion.getCause();
            }
            if (exactTitleFailure != null) {
                if (combined == null) {
                    combined = exactTitleFailure;
                } else if (combined != exactTitleFailure) {
                    combined.addSuppressed(exactTitleFailure);
                }
            }
            if (runLease.isReleased()) {
                RETAINED_TASK_CLEANUPS.remove(this);
            }
            if (combined == null) {
                cleanup.complete(null);
            } else {
                cleanup.completeExceptionally(combined);
            }
        });
    }

    private void awaitSettlement() {
        try {
            workspace.awaitMutationSettlement();
        } catch (RuntimeException | Error failure) {
            // Includes finalization before close was requested. Keep ownership
            // strongly reachable when the underlying command cannot be proved stopped.
            RETAINED_TASK_CLEANUPS.add(this);
            throw failure;
        }
    }

    private void releaseLease() {
        try {
            runLease.releaseSettledOciExecution();
            runLease.close();
        } catch (RuntimeException | Error failure) {
            if (!runLease.isReleased()) {
                RETAINED_TASK_CLEANUPS.add(this);
            }
            throw failure;
        }
    }
}
