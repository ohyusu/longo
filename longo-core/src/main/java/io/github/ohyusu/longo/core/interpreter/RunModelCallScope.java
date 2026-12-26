package io.github.ohyusu.longo.core.interpreter;

import java.math.BigDecimal;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import io.github.ohyusu.longo.core.model.ModelRequestIdentity;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import io.github.ohyusu.longo.core.model.ModelAttemptUsage;
import java.util.ArrayList;
import java.util.List;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Original Run-owned logical model-call admission and usage projection. This
 * capability owns no executor, retry policy, cost reservation, or Session facts.
 * Token and output limits use retained observed usage before model dispatch
 * and adoption; this is not a pre-dispatch token reservation. @hidden
 */
public final class RunModelCallScope {
    private final RunId runId;
    private final RunLimits limits;
    private final Instant deadline;
    private final Clock clock;
    private final BoundaryInvoker boundaries;
    private final CancellationToken cancellation;
    private final Map<TurnId, Call> calls = new LinkedHashMap<>();
    private final CompletableFuture<Void> settled = new CompletableFuture<>();
    private enum Interruption { CANCEL, DEADLINE, HOST }

    private boolean admissionClosed;
    private boolean settlementObserved;
    private boolean revoked;
    private Snapshot frozen;
    private List<CallUsage> frozenCalls;
    private long usageRevision;
    private final ThreadLocal<Boolean> readingEvidence = ThreadLocal.withInitial(() -> false);

    RunModelCallScope(RunId runId, RunLimits limits, Instant deadline, Clock clock,
            BoundaryInvoker boundaries, CancellationToken cancellation) {
        this.runId = Objects.requireNonNull(runId, "runId");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.deadline = Objects.requireNonNull(deadline, "deadline");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.boundaries = Objects.requireNonNull(boundaries, "boundaries");
        this.cancellation = Objects.requireNonNull(cancellation, "cancellation");
    }

    /**
     * Returns the sole original Run identity used by every admitted call.
     * @return the original Run identity
     */
    public RunId runId() { return runId; }
    /**
     * Returns the original absolute deadline; side calls never reset it.
     * @return the original absolute deadline
     */
    public Instant deadline() { return deadline; }
    /**
     * Returns the original immutable invocation limits.
     * @return the original immutable invocation limits
     */
    public RunLimits limits() { return limits; }

    /**
     * Reserves one logical-call slot and dispatches through the original boundary
     * executor. Exact identity replay returns the same Call even after admission
     * closes. The original owner must authorize each access to this capability.
     *
     * @param callId original stable logical Provider-call identity
     * @param model original model binding, including its accounting wrapper
     * @param request exact original model request
     * @param promptCacheScope original optional cache routing scope
     * @param authority source authority checked at dispatch and after observation
     * @param sink observation sink for this call
     * @return original call and its detached completion observation
     */
    public Call submit(TurnId callId, AgentModel model, ModelRequest request, Optional<String> promptCacheScope,
            RunStepAuthority authority, Consumer<ModelStreamEvent> sink) {
        return submit(callId, model, request, promptCacheScope, authority, sink, true);
    }

    Call submitMain(TurnId callId, AgentModel model, ModelRequest request, Optional<String> promptCacheScope,
            RunStepAuthority authority, Consumer<ModelStreamEvent> sink) {
        return submit(callId, model, request, promptCacheScope, authority, sink, false);
    }

    private Call submit(TurnId callId, AgentModel model, ModelRequest request, Optional<String> promptCacheScope,
            RunStepAuthority authority, Consumer<ModelStreamEvent> sink, boolean checkAdoption) {
        Objects.requireNonNull(callId, "callId");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(promptCacheScope, "promptCacheScope");
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(sink, "sink");
        String binding = ModelRequestIdentity.digest(model.id(), model.executionScope(), "run-model-call-v1", request);
        Call call;
        // Exact replay performs no new external read and keeps its original result.
        synchronized (this) {
            Call previous = previous(callId, model, binding, promptCacheScope);
            if (previous != null) return previous;
        }
        while (true) {
            long refreshed = refreshPhysicalUsage();
            synchronized (this) {
                Call previous = previous(callId, model, binding, promptCacheScope);
                if (previous != null) return previous;
                if (refreshed != usageRevision) continue;
                requireDispatchable();
                if (admissionClosed) throw stopped("model.run-admission-closed", "Original Run model admission is closed");
                if (calls.size() >= limits.maxProviderTurns()) {
                    throw new RunStop(RunTermination.LIMIT_REACHED, "budget.provider-turns", "Provider turn budget was exhausted");
                }
                AgentModelBudget.enforceInput(request, limits);
                enforceObservedBudget();
                call = new Call(callId, binding, model, request,
                        new ModelCallContext(runId, callId, deadline, () -> cancellation.isCancellationRequested() || revoked() || cancelled(callId),
                                promptCacheScope, limits));
                calls.put(callId, call);
                usageRevision++;
                break;
            }
        }
        try {
            BoundaryInvoker.Invocation<ModelResponse> invocation = boundaries.invoke(() -> {
                beginProvider(call, authority);
                CompletionStage<ModelResponse> raw = model.generate(request, call.context, sink);
                if (raw == null) {
                    throw new RunStop(RunTermination.MODEL_OUTCOME_UNKNOWN, "model.invalid-generation",
                            "Model adapter returned no completion stage after dispatch; provider outcome is unknown");
                }
                CompletableFuture<ModelResponse> original = raw.toCompletableFuture();
                CompletableFuture<ModelResponse> checked = new CompletableFuture<>();
                checked.whenComplete((ignored, failure) -> {
                    if (checked.isCancelled()) original.cancel(true);
                });
                raw.whenComplete((response, failure) -> {
                    if (failure != null) {
                        recordFailure(call, unwrap(failure));
                        checked.completeExceptionally(unwrap(failure));
                        return;
                    }
                    try {
                        if (response == null) {
                            throw new RunStop(RunTermination.MODEL_OUTCOME_UNKNOWN, "model.invalid-response",
                                    "Model adapter completed without a response; provider outcome is unknown");
                        }
                        recordResponse(call, response);
                        call.requireResponseSelection();
                        if (checkAdoption) {
                            AgentLoopState.validateProviderResponse(response);
                            AgentLoopRunner.requireStepAuthority(() -> authority.observeProvider(response), false);
                            call.requireAdoption();
                        }
                        checked.complete(response);
                    } catch (RuntimeException rejected) {
                        checked.completeExceptionally(rejected);
                    }
                });
                return checked;
            });
            boolean interrupted;
            synchronized (this) {
                call.invocation = invocation;
                interrupted = call.interruptionSelected;
            }
            invocation.stage().whenComplete((response, failure) -> {
                if (failure != null) recordFailure(call, unwrap(failure));
                complete(call, response, failure == null ? null : unwrap(failure));
            });
            // Revocation can win while invoke is still binding its original task.
            if (interrupted) invocation.cancel();
            scheduleDeadline(call);
        } catch (RuntimeException failure) {
            recordFailure(call, failure);
            complete(call, null, failure);
        }
        return call;
    }

    private void beginProvider(Call call, RunStepAuthority authority) {
        boolean admitted = false;
        while (true) {
            // Never consume an owner permit on stale or already exhausted usage.
            long refreshed = refreshPhysicalUsage();
            synchronized (this) {
                if (refreshed != usageRevision) continue;
                requirePendingProvider(call);
                enforceObservedBudget();
            }
            // Admission can adopt context and reserve evidence exactly once.
            // A concurrent settlement requires fresh usage and a read-only
            // source check. Neither Host callback may hold the usage monitor.
            if (admitted) {
                AgentLoopRunner.requireStepAuthority(authority::recheckProvider, true);
            } else {
                AgentLoopRunner.requireStepAuthority(
                        () -> authority.admitProvider(call.request, call.context), true);
                admitted = true;
            }
            synchronized (this) {
                if (refreshed != usageRevision) continue;
                requirePendingProvider(call);
                call.providerStarted = true;
                usageRevision++;
                return;
            }
        }
    }

    private void requirePendingProvider(Call call) {
        requireDispatchable();
        if (call.resultSelected) throw stopped("model.call-cancelled", "Original model call was already settled");
    }

    private void scheduleDeadline(Call call) {
        if (call.result.isDone()) return;
        long delay = Math.max(10, Duration.between(clock.instant(), deadline).toMillis() + 1);
        // The deadline belongs to this pending call. A fire-and-forget delayed
        // task would retain the entire Run and its requests until the deadline,
        // even after the original result has settled.
        CompletableFuture<Void> timer = new CompletableFuture<>();
        CompletableFuture.anyOf(call.result, timer).whenComplete((ignored, failure) -> {
            timer.complete(null);
            if (call.result.isDone()) return;
            // Keep authority selection and consumer/cancellation callbacks off
            // the JDK's shared timeout thread.
            CompletableFuture.runAsync(() -> {
                if (call.result.isDone()) return;
                if (clock.instant().isBefore(deadline)) scheduleDeadline(call);
                else interrupt(call, "Original Run model deadline elapsed", Interruption.DEADLINE);
            });
        });
        timer.completeOnTimeout(null, delay, TimeUnit.MILLISECONDS);
    }

    private synchronized boolean revoked() { return revoked; }
    private synchronized boolean cancelled(TurnId callId) {
        Call call = calls.get(callId);
        return call != null && call.interrupted;
    }

    private void requireDispatchable() {
        if (revoked || cancellation.isCancellationRequested()) {
            throw new RunStop(RunTermination.CANCELLED, "run.cancelled",
                    "Original Run model authority was revoked", Optional.of(ModelUsage.zero()));
        }
        if (!clock.instant().isBefore(deadline)) {
            throw new RunStop(RunTermination.LIMIT_REACHED, "run.deadline", "Original Run deadline elapsed");
        }
    }

    /**
     * Closes new admission and freezes the original terminal usage projection.
     * Previously admitted work may still dispatch and settle until its original
     * deadline. Later observations never mutate this returned snapshot.
     * @return the same immutable terminal snapshot on every call
     */
    public Snapshot freeze() {
        synchronized (this) {
            admissionClosed = true;
            if (frozen != null) return frozen;
        }
        observeSettlement();
        // Read failures become incomplete retained evidence. They cannot strand
        // terminal finalization, and an already frozen result never changes.
        refreshUsage();
        synchronized (this) {
            if (frozen == null) {
                frozenCalls = callUsage(true);
                frozen = projection(frozenCalls);
            }
            return frozen;
        }
    }

    /**
     * Revokes physical admission for explicit cancellation or owner close.
     * Already-started work can still report usage; interruption proves no exit.
     * @param reason bounded diagnostic reason supplied by the original owner
     */
    public void revoke(String reason) {
        Objects.requireNonNull(reason, "reason");
        if (reason.isBlank() || reason.length() > 512) throw new IllegalArgumentException("Invalid revocation reason");
        List<Call> retained;
        synchronized (this) {
            admissionClosed = true;
            revoked = true;
            retained = List.copyOf(calls.values());
        }
        observeSettlement();
        for (Call call : retained) interrupt(call, reason, Interruption.CANCEL);
    }

    // Runner ownership lasts until admission closes and every original logical
    // call completes. This notification does not prove physical Provider exit.
    CompletionStage<Void> settlement() { return settled.minimalCompletionStage(); }

    private void observeSettlement() {
        CompletableFuture<?>[] originals;
        synchronized (this) {
            if (settlementObserved) return;
            settlementObserved = true;
            originals = calls.values().stream().map(call -> call.result).toArray(CompletableFuture<?>[]::new);
        }
        CompletableFuture.allOf(originals).whenComplete((ignored, failure) -> settled.complete(null));
    }

    private void complete(Call call, ModelResponse response, Throwable failure) {
        synchronized (this) {
            if (call.resultSelected) return;
            if (failure instanceof AgentCancellationException) {
                Interruption kind = !cancellation.isCancellationRequested() && !revoked
                        && !clock.instant().isBefore(deadline) ? Interruption.DEADLINE : Interruption.CANCEL;
                failure = interruption(call, kind, failure.getMessage());
            }
            call.resultSelected = true;
        }
        // Selection closes admission under the owner lock; publication invokes
        // consumer callbacks outside it, so Session and scope locks cannot invert.
        if (failure == null) call.result.complete(response);
        else call.result.completeExceptionally(failure);
    }

    private RunStop interruption(Call call, Interruption kind, String reason) {
        if (kind == Interruption.DEADLINE) {
            return ModelCallInterruption.timeout(call.context, call.providerStarted);
        }
        if (kind == Interruption.HOST) {
            return new RunStop(RunTermination.INTERNAL_FAILURE, "runtime.boundary-interrupted",
                    "Host interrupted an active runtime boundary without an accepted cancellation");
        }
        ModelCallInterruption.Decision decision = ModelCallInterruption.cancellation(call.context, true,
                clock.instant(), deadline, call.providerStarted);
        return decision.stop() != null ? decision.stop()
                : new RunStop(RunTermination.CANCELLED, "run.cancelled", reason);
    }

    private boolean interrupt(Call call, String reason, Interruption kind) {
        BoundaryInvoker.Invocation<ModelResponse> invocation;
        RunStop failure;
        synchronized (this) {
            if (call.resultSelected) return false;
            failure = interruption(call, kind, reason);
            call.resultSelected = true;
            call.interruptionSelected = true;
            if (call.providerStarted && !call.observed && !call.interrupted) call.usage = ModelUsage.unreported();
            call.interrupted = true;
            usageRevision++;
            if (!call.providerStarted && !call.observed) {
                call.observed = true;
                call.usage = ModelUsage.zero();
            }
            invocation = call.invocation;
        }
        // The original logical outcome is fixed before best-effort cancellation.
        // Physical exit and later usage remain independent observations.
        try {
            call.result.completeExceptionally(failure);
        } finally {
            if (invocation != null) invocation.cancel();
        }
        return true;
    }

    private synchronized void recordResponse(Call call, ModelResponse response) {
        long characters = AgentModelBudget.outputCharacters(response);
        if (call.observed) {
            if (!call.responseObserved || !call.usage.equals(response.usage()) || call.outputCharacters != characters) {
                throw new IllegalStateException("Conflicting original model-call observation");
            }
            return;
        }
        call.usage = response.usage();
        call.outputCharacters = characters;
        call.responseObserved = true;
        call.observed = true;
        usageRevision++;
    }

    private synchronized void recordFailure(Call call, Throwable failure) {
        if (call.observed) return;
        usageRevision++;
        if (failure instanceof ModelExecutionException model) {
            call.usage = model.usage();
            call.observed = model.kind() == ModelFailureKind.KNOWN_FAILURE;
            call.interrupted |= model.kind() == ModelFailureKind.UNKNOWN;
        } else if (failure instanceof RunStop stop && stop.providerUsage().isPresent()) {
            call.usage = stop.providerUsage().orElseThrow();
            call.observed = true;
        } else if (!call.providerStarted) {
            call.usage = ModelUsage.zero();
            call.observed = true;
        } else {
            if (!call.interrupted) call.usage = ModelUsage.unreported();
            call.interrupted = true;
        }
    }

    private void enforceObservedBudget() {
        if (calls.values().stream().anyMatch(call -> call.evidenceUnavailable)) {
            throw new RunStop(RunTermination.LIMIT_UNVERIFIABLE, "budget.attempt-evidence-unavailable",
                    "Original model-attempt usage evidence is unavailable");
        }
        Snapshot current = projection(false);
        if (current.overflow()) throw new RunStop(RunTermination.LIMIT_REACHED, "budget.usage-overflow", "Cumulative model usage overflowed");
        AgentModelBudget.enforceUsage(limits, current.usage(), current.outputCharacters());
    }

    /**
     * Returns retained live usage without invoking Host evidence readers.
     * @return the current retained usage projection
     */
    public synchronized Snapshot snapshot() { return projection(true); }

    /**
     * Refreshes original physical usage outside this scope's monitor, then returns
     * the live projection. Reading failures preserve known values as incomplete;
     * budget gates reject them. This never changes an already selected result.
     * @return current retained usage, including later physical observations
     */
    public Snapshot refreshUsage() {
        if (readingEvidence.get()) return snapshot();
        while (true) {
            long refreshed = refreshPhysicalUsage();
            synchronized (this) {
                if (refreshed == usageRevision) return projection(true);
            }
        }
    }

    private Call previous(TurnId callId, AgentModel model, String binding, Optional<String> cacheScope) {
        Call previous = calls.get(callId);
        if (previous != null && (previous.model != model || !previous.binding.equals(binding)
                || !previous.context.promptCacheScope().equals(cacheScope))) {
            throw new IllegalStateException("Original model call binding conflict");
        }
        return previous;
    }

    private record EvidenceRead(Call call, ModelAttemptUsage.Projection projection, RuntimeException failure) {}

    private long refreshPhysicalUsage() {
        if (readingEvidence.get()) throw new RunStop(RunTermination.LIMIT_UNVERIFIABLE,
                "budget.attempt-evidence-reentrant", "Model-attempt evidence cannot reenter an admission gate");
        List<Call> retained;
        long captured;
        synchronized (this) {
            retained = calls.values().stream().filter(call -> call.model instanceof ModelAttemptEvidence
                    && !call.evidenceUnsupported).toList();
            captured = usageRevision;
        }
        var reads = new ArrayList<EvidenceRead>(retained.size());
        readingEvidence.set(true);
        try {
            for (Call call : retained) {
                try {
                    var facts = ((ModelAttemptEvidence) call.model).physicalAttempts(call.request, call.context);
                    reads.add(new EvidenceRead(call, ModelAttemptUsage.project(facts), null));
                } catch (RuntimeException unavailable) {
                    reads.add(new EvidenceRead(call, null, unavailable));
                }
            }
        } finally {
            readingEvidence.remove();
        }
        synchronized (this) {
            boolean unchanged = captured == usageRevision;
            for (EvidenceRead read : reads) retainEvidence(read);
            return unchanged ? usageRevision : -1;
        }
    }

    private void retainEvidence(EvidenceRead read) {
        Call call = read.call();
        if (read.failure() != null) {
            if (read.failure() instanceof UnsupportedOperationException && call.physicalUsage == null
                    && !call.evidenceUnavailable) {
                if (!call.evidenceUnsupported) { call.evidenceUnsupported = true; usageRevision++; }
            } else if (!call.evidenceUnavailable) { call.evidenceUnavailable = true; usageRevision++; }
            return;
        }
        var next = read.projection();
        var previous = call.physicalUsage;
        if (previous != null) {
            // Complete original snapshots retain every distinct version. Their
            // attempt/observation count only increases; a slow old read cannot
            // overwrite a newer projection published by another caller.
            int before = previous.attempts() + previous.observations();
            int after = next.attempts() + next.observations();
            if (after < before) return;
            if (after == before && !next.equals(previous)
                    || next.usage().inputTokens() < previous.usage().inputTokens()
                    || next.usage().outputTokens() < previous.usage().outputTokens()
                    || next.usage().cost().compareTo(previous.usage().cost()) < 0) {
                if (!call.evidenceUnavailable) { call.evidenceUnavailable = true; usageRevision++; }
                return;
            }
        }
        if (!next.equals(previous) || call.evidenceUnavailable || call.evidenceUnsupported) {
            call.physicalUsage = next;
            call.evidenceUnavailable = false;
            call.evidenceUnsupported = false;
            usageRevision++;
        }
    }

    private Snapshot projection(boolean includePending) {
        return projection(callUsage(includePending));
    }

    private List<CallUsage> callUsage(boolean includePending) {
        List<CallUsage> observations = new ArrayList<>(calls.size());
        for (Call call : calls.values()) {
            boolean settled = call.observed || call.interrupted;
            boolean physical = call.physicalUsage != null && call.physicalUsage.attempts() != 0;
            ModelUsage observed = !settled && !physical ? ModelUsage.zero()
                    : physical ? call.physicalUsage.usage() : call.usage;
            boolean overflow = physical && call.physicalUsage.overflow();
            boolean reportRequired = includePending || settled;
            boolean unavailable = overflow || includePending && !call.observed
                    || reportRequired && call.evidenceUnavailable;
            ModelUsage usage = unavailable ? observed.asIncomplete()
                    : reportRequired ? observed
                    : new ModelUsage(observed.inputTokens(), observed.outputTokens(), observed.cost());
            observations.add(new CallUsage(call.callId, call.providerStarted, !call.observed, usage,
                    settled || physical ? call.outputCharacters : 0, overflow));
        }
        return List.copyOf(observations);
    }

    private Snapshot projection(List<CallUsage> observations) {
        long input = 0, output = 0, characters = 0;
        BigDecimal cost = BigDecimal.ZERO;
        boolean inputReported = true, outputReported = true, costReported = true, overflow = false;
        int unresolved = 0;
        for (CallUsage call : observations) {
            if (call.unresolved()) unresolved++;
            ModelUsage usage = call.usage();
            overflow |= call.overflow();
            if (usage.inputTokens() > Long.MAX_VALUE - input) { input = Long.MAX_VALUE; overflow = true; }
            else input += usage.inputTokens();
            if (usage.outputTokens() > Long.MAX_VALUE - output) { output = Long.MAX_VALUE; overflow = true; }
            else output += usage.outputTokens();
            if (call.outputCharacters() > Long.MAX_VALUE - characters) { characters = Long.MAX_VALUE; overflow = true; }
            else characters += call.outputCharacters();
            cost = cost.add(usage.cost());
            inputReported &= usage.inputTokensReported();
            outputReported &= usage.outputTokensReported();
            costReported &= usage.costReported();
        }
        if (overflow) inputReported = outputReported = costReported = false;
        ModelUsage usage = new ModelUsage(input, output, cost, inputReported, outputReported, costReported);
        return new Snapshot(runId, observations.size(), unresolved, usage, characters, admissionClosed, revoked, overflow);
    }

    /** Original per-call facts captured with the immutable terminal aggregate. */
    synchronized List<CallUsage> frozenCallUsage() {
        if (frozen == null) throw new IllegalStateException("Original Run usage has not been frozen");
        return frozenCalls;
    }

    record CallUsage(TurnId callId, boolean providerStarted, boolean unresolved, ModelUsage usage,
            long outputCharacters, boolean overflow) {}

    /** Immutable observation; cost is reported usage, never a reservation authority. */
    public record Snapshot(RunId runId, int admittedCalls, int unresolvedCalls, ModelUsage usage,
            long outputCharacters, boolean admissionClosed, boolean revoked, boolean overflow) {}

    /** Original logical call; cancelling its detached result does not cancel execution. */
    public final class Call {
        private final TurnId callId;
        private final String binding;
        private final AgentModel model;
        private final ModelRequest request;
        private final ModelCallContext context;
        private final CompletableFuture<ModelResponse> result = new CompletableFuture<>();
        private final CompletionStage<ModelResponse> view = result.minimalCompletionStage();
        private BoundaryInvoker.Invocation<ModelResponse> invocation;
        private ModelUsage usage = ModelUsage.zero();
        private long outputCharacters;
        private boolean providerStarted;
        private boolean resultSelected;
        private boolean interruptionSelected;
        private boolean observed;
        private boolean responseObserved;
        private boolean interrupted;
        private ModelAttemptUsage.Projection physicalUsage;
        private boolean evidenceUnsupported;
        private boolean evidenceUnavailable;

        private Call(TurnId callId, String binding, AgentModel model, ModelRequest request, ModelCallContext context) {
            this.callId = callId; this.binding = binding; this.model = model; this.request = request; this.context = context;
        }
        /**
         * Returns the original logical Provider-call identity.
         * @return the original logical Provider-call identity
         */
        public TurnId callId() { return callId; }
        /**
         * Returns the exact original Run, deadline, limits and cancellation context.
         * @return the original model-call context
         */
        public ModelCallContext context() { return context; }
        /**
         * Returns a detached observation of this call's immutable completion.
         * @return the detached completion stage
         */
        public CompletionStage<ModelResponse> result() { return view; }
        /**
         * Cancels only this original call; the Run and other calls retain their authority.
         * @param reason bounded original-owner reason
         * @return whether this cancellation selected the call's terminal outcome
         */
        public boolean cancel(String reason) {
            Objects.requireNonNull(reason, "reason");
            if (reason.isBlank() || reason.length() > 512) throw new IllegalArgumentException("Invalid cancellation reason");
            return interrupt(this, reason, Interruption.CANCEL);
        }
        /**
         * Returns whether the original Provider entry gate was won.
         * @return whether this call won its Provider entry gate
         */
        public boolean possiblyStarted() { synchronized (RunModelCallScope.this) { return providerStarted; } }
        /**
         * Returns retained call usage; this method performs no external read.
         * @return retained physical usage when available, otherwise retained logical usage
         */
        public ModelUsage usage() {
            synchronized (RunModelCallScope.this) {
                return physicalUsage != null && physicalUsage.attempts() != 0 ? physicalUsage.usage() : usage;
            }
        }
        private void requireResponseSelection() {
            synchronized (RunModelCallScope.this) {
                if (revoked || cancellation.isCancellationRequested()) {
                    throw interruption(this, Interruption.CANCEL, "Original Run model authority was revoked");
                }
                if (interrupted || !responseObserved || result.isCompletedExceptionally()) {
                    throw stopped("model.call-not-adoptable", "Original model call has no adoptable response");
                }
                // A previously selected successful result remains authoritative;
                // a delayed timer cannot authorize the first selection after deadline.
                if (!resultSelected && !clock.instant().isBefore(deadline)) {
                    interrupted = true;
                    throw new RunStop(RunTermination.LIMIT_REACHED, "budget.duration", "Original Run response deadline elapsed");
                }
            }
        }
        /** Checks the shared observed budget before original-owner candidate adoption. */
        public void requireAdoption() {
            while (true) {
                long refreshed = refreshPhysicalUsage();
                synchronized (RunModelCallScope.this) {
                    if (refreshed != usageRevision) continue;
                    requireResponseSelection();
                    enforceObservedBudget();
                    return;
                }
            }
        }
        ModelResponse await(CompletionStage<?> cancellationSignal) {
            try {
                try {
                    return BoundaryAwaiter.await(view, deadline, clock, cancellationSignal);
                } catch (TimeoutException timeout) {
                    interrupt(this, "Original Run model deadline elapsed", Interruption.DEADLINE);
                } catch (AgentCancellationException cancelled) {
                    interrupt(this, "Agent run was cancelled", Interruption.CANCEL);
                } catch (RunStop failure) {
                    if (!"runtime.boundary-interrupted".equals(failure.reasonCode())) throw failure;
                    interrupt(this, failure.getMessage(), Interruption.HOST);
                }
                // A result selected before the stop remains authoritative even when
                // the detached waiter observed cancellation or the deadline first.
                try {
                    return result.join();
                } catch (CompletionException failure) {
                    Throwable cause = unwrap(failure);
                    if (cause instanceof RuntimeException runtime) throw runtime;
                    if (cause instanceof Error fatal) throw fatal;
                    throw failure;
                }
            } finally {
                BoundaryInvoker.Invocation<ModelResponse> pending;
                synchronized (RunModelCallScope.this) {
                    pending = interruptionSelected ? invocation : null;
                }
                // Publication precedes external cancellation callbacks. The loop
                // still closes the original dispatch gate before it leaves await.
                if (pending != null) pending.cancel();
            }
        }
    }

    private static RunStop stopped(String code, String message) {
        return new RunStop(RunTermination.MODEL_FAILURE, code, message, Optional.of(ModelUsage.zero()));
    }
    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure;
    }
}
