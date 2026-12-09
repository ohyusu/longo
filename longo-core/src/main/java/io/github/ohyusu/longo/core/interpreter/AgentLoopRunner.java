package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.event.EventCode;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.core.model.ModelAttemptBudgetException;
import java.time.DateTimeException;
import java.util.function.Consumer;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.FinalizationContext;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.admission.ToolAdmissionContext;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.core.causal.AgentCausalReducer;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.core.causal.AgentLoopState.Failure;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.core.causal.FinalAdmission;
import io.github.ohyusu.longo.core.causal.ToolResultSemantics;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunFailure;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolExecutionException;
import io.github.ohyusu.longo.api.tool.ToolFailureKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.core.ExecutionIdGenerator;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Provider-neutral owner and driver of the supported Agent execution loop.
 * <p>The sequential Provider topology, complete Tool-batch settlement and steering/follow-up consumption points are supported behavior of this runner, not the Causal Constitution itself.
 * Future interpreters may use different mechanisms only after independently proving the same authority, occurrence, binding, uncertainty and linearization laws.</p> */
public final class AgentLoopRunner implements AgentRunner {
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
    private final AgentRunnerOptions options;
    private final CausalCommitterFactory committerFactory;
    private final Clock clock;
    private final ExecutionIdGenerator ids;
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final EventDeliveryExecutor eventDelivery;
    private final BoundaryInvoker boundaries;
    private final ExecutorService boundaryExecutor;
    private final ExecutorService readBatchExecutor;
    private final Semaphore runConcurrency;
    private final Semaphore toolConcurrency;
    private final OfflineJsonSchemaValidator jsonSchemas = new OfflineJsonSchemaValidator();
    private final Object lifecycleLock = new Object();
    private final Set<AgentLoopRunHandle> activeRuns = ConcurrentHashMap.newKeySet();
    private final Map<AgentLoopRunHandle, RunModelCallScope> modelScopes = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Creates a loop runner without an external causal committer.
     * @param options immutable runner configuration */
    public AgentLoopRunner(AgentRunnerOptions options) {
        this(options, CausalCommitterFactory.none());
    }

    /** First-party Harness bridge; exactly one committer is opened per run.
     * @param options immutable runner configuration
     * @param committerFactory default per-run committer factory */
    public AgentLoopRunner(AgentRunnerOptions options, CausalCommitterFactory committerFactory) {
        this(options, committerFactory, null);
    }

    AgentLoopRunner(AgentRunnerOptions options, CausalCommitterFactory committerFactory,
            ExecutorService ownedBoundaryExecutor) {
        this.options = Objects.requireNonNull(options, "options");
        this.committerFactory = Objects.requireNonNull(committerFactory, "committerFactory");
        this.clock = options.clock();
        this.ids = options.idGenerator();
        // Bind before allocating owned executors or admitting any business work.
        options.diagnostics().ifPresent(diagnostics -> diagnostics.bindToRunner(this));
        this.runConcurrency = new Semaphore(options.maxConcurrentRuns());
        if (options.executor().isPresent()) {
            this.executor = options.executor().orElseThrow();
            this.ownedExecutor = null;
        } else {
            ThreadFactory threads =
                    runnable -> {
                Thread thread = new Thread(runnable, "longo-" + THREAD_SEQUENCE.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
            this.ownedExecutor = boundedExecutor(options.maxConcurrentRuns(), threads);
            this.executor = ownedExecutor;
        }
        this.eventDelivery = new EventDeliveryExecutor(options.maxConcurrentRuns());
        ThreadFactory boundaryThreads =
                runnable -> {
            Thread thread = new Thread(runnable, "longo-boundary-" + THREAD_SEQUENCE.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        int boundaryThreadLimit = options.maxConcurrentRuns() + options.maxToolConcurrency();
        this.boundaryExecutor = ownedBoundaryExecutor == null
                ? boundedExecutor(boundaryThreadLimit, boundaryThreads)
                : ownedBoundaryExecutor;
        this.boundaries = new BoundaryInvoker(boundaryExecutor);
        this.toolConcurrency = new Semaphore(options.maxToolConcurrency());
        if (!options.parallelReadOnlyTools().isEmpty() && options.maxToolConcurrency() > 1) {
            ThreadFactory readBatchThreads =
                    runnable -> {
                Thread thread = new Thread(runnable, "longo-read-" + THREAD_SEQUENCE.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
            this.readBatchExecutor = new ThreadPoolExecutor(0, options.maxToolConcurrency(), 60L, TimeUnit.SECONDS,
                    new SynchronousQueue<>(), readBatchThreads, new ThreadPoolExecutor.CallerRunsPolicy());
        } else {
            this.readBatchExecutor = null;
        }
    }

    static ThreadPoolExecutor boundedExecutor(int workerLimit, ThreadFactory threads) {
        // A completed result can admit its successor before the worker returns to the pool.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(workerLimit, workerLimit, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(workerLimit), threads, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    @Override
    public AgentRunHandle start(Agent agent, AgentRequest request) {
        return start(agent, request, committerFactory);
    }

    /** Starts one run with an exact host-selected causal committer factory.
     * @param agent immutable Agent definition
     * @param request run request
     * @param runCommitterFactory host-selected per-run committer factory
     * @return handle for the admitted asynchronous run */
    public AgentRunHandle start(Agent agent, AgentRequest request, CausalCommitterFactory runCommitterFactory) {
        return start(agent, request, runCommitterFactory, RunStepMaterializer.none());
    }

    /** Starts one run with exact host-selected persistence and step seams.
     * @param agent immutable Agent definition
     * @param request run request
     * @param runCommitterFactory host-selected per-run committer factory
     * @param stepMaterializer host-selected step materializer
     * @return handle for the admitted asynchronous run */
    public AgentRunHandle start(Agent agent, AgentRequest request, CausalCommitterFactory runCommitterFactory,
            RunStepMaterializer stepMaterializer) {
        return start(agent, request, runCommitterFactory, stepMaterializer, RunControlInboxFactory.inMemory());
    }

    /** Starts one run with exact persistence, Step and control mechanisms.
     * @param agent immutable Agent definition
     * @param request run request
     * @param runCommitterFactory host-selected per-run committer factory
     * @param stepMaterializer host-selected step materializer
     * @param controlInboxFactory host-selected control inbox factory
     * @return handle for the admitted asynchronous run */
    public AgentRunHandle start(Agent agent, AgentRequest request, CausalCommitterFactory runCommitterFactory,
            RunStepMaterializer stepMaterializer, RunControlInboxFactory controlInboxFactory) {
        return start(agent, request, runCommitterFactory, stepMaterializer, controlInboxFactory, ignored -> {});
    }

    /**
     * Binds the original Run's model-call capability without creating a second runner.
     *
     * @param agent immutable Agent definition
     * @param request run request
     * @param runCommitterFactory host-selected per-run committer factory
     * @param stepMaterializer host-selected step materializer
     * @param controlInboxFactory host-selected control inbox factory
     * @param modelCallsBound callback receiving this Run's original model-call capability
     * @return handle for the admitted asynchronous run
     */
    public AgentRunHandle start(Agent agent, AgentRequest request, CausalCommitterFactory runCommitterFactory,
            RunStepMaterializer stepMaterializer, RunControlInboxFactory controlInboxFactory,
            Consumer<RunModelCallScope> modelCallsBound) {
        Objects.requireNonNull(modelCallsBound, "modelCallsBound");
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(runCommitterFactory, "runCommitterFactory");
        Objects.requireNonNull(stepMaterializer, "stepMaterializer");
        Objects.requireNonNull(controlInboxFactory, "controlInboxFactory");
        if (closed.get()) {
            throw new IllegalStateException("Agent runner is closed");
        }
        agent
            .tools()
            .forEach(tool -> jsonSchemas.validateToolSchema(tool.spec()));
        agent.outputSchema().ifPresent(jsonSchemas::validateOutputSchema);

        RunId runId = ids.newRunId();
        ReplayEventPublisher<AgentEvent> publisher = new ReplayEventPublisher<>(eventDelivery);
        RunEventEmitter events = new RunEventEmitter(runId, clock, ids, publisher, options.maxReplayEvents(),
                request.limits().maxOutputCharacters());
        AgentLoopRunHandle handle;
        synchronized (lifecycleLock) {
            if (closed.get()) {
                throw new IllegalStateException("Agent runner is closed");
            }
            if (!runConcurrency.tryAcquire()) {
                throw new RejectedExecutionException("Maximum concurrent Agent runs were reached");
            }
            RunControlInbox controlInbox = null;
            try {
                controlInbox = Objects.requireNonNull(controlInboxFactory.open(runId),
                        "controlInboxFactory returned null");
                handle = new AgentLoopRunHandle(runId, publisher, events, controlInbox);
                activeRuns.add(handle);
            } catch (RuntimeException | Error failure) {
                try {
                    settleUnstartedControlInbox(controlInbox);
                } catch (Error settlementFailure) {
                    throw (Error) retainFailure(failure, settlementFailure);
                } finally {
                    runConcurrency.release();
                }
                throw failure;
            }
        }
        // A caller-runs executor can execute the entire Run before execute() returns.
        // Publish its handle first so close() can cancel it during submission or execution.
        AtomicBoolean executionClaimed = new AtomicBoolean();
        try {
            executor.execute(() -> {
                if (executionClaimed.compareAndSet(false, true)) {
                    execute(agent, request, handle, runCommitterFactory, stepMaterializer, modelCallsBound);
                }
            });
        } catch (RuntimeException | Error failure) {
            if (executionClaimed.compareAndSet(false, true)) {
                // close() may already be waiting for this admitted handle's terminal result.
                failInitialization(handle, failure);
            }
            if (failure instanceof RejectedExecutionException rejected) {
                throw new RejectedExecutionException("Agent runner executor rejected the run", rejected);
            }
            throw failure;
        }
        return handle;
    }

    private static void settleUnstartedControlInbox(RunControlInbox controlInbox) {
        if (controlInbox == null) {
            return;
        }
        try {
            controlInbox.settleRun(RunTermination.INTERNAL_FAILURE);
        } catch (RuntimeException ignored) {
            // The run never became externally controllable. A Harness-backed
            // inbox must reconcile any failed settlement on its next open.
        }
    }

    private void execute(Agent agent, AgentRequest request, AgentLoopRunHandle handle,
            CausalCommitterFactory runCommitterFactory, RunStepMaterializer stepMaterializer,
            Consumer<RunModelCallScope> modelCallsBound) {
        Instant startedAt;
        Instant deadline;
        List<AgentMessage> initialMessages;
        try {
            startedAt = Objects.requireNonNull(clock.instant(), "Clock returned no instant");
            deadline = deadlineAfter(startedAt, request.limits().maxDuration());
            RunModelCallScope modelCalls = new RunModelCallScope(handle.id(), request.limits(), deadline, clock,
                    boundaries, () -> handle.cancellationRequested());
            handle.bindModelCalls(modelCalls);
            synchronized (lifecycleLock) {
                // The admitted handle retains its original cancellation fact,
                // including when close ran before this worker began execution.
                modelScopes.put(handle, modelCalls);
            }
            modelCalls.settlement().whenComplete((ignored, failure) -> modelScopes.remove(handle, modelCalls));
            initialMessages = new ArrayList<>();
        } catch (RuntimeException | Error initializationFailure) {
            failInitialization(handle, initializationFailure);
            return;
        }
        AgentLoopState loop = null;
        String finalText = "";
        Optional<StructuredOutput> structuredOutput = Optional.empty();
        RunTermination termination = RunTermination.INTERNAL_FAILURE;
        String reasonCode = "runtime.internal-failure";
        String reason = "Agent run failed internally";
        boolean commitOutcomeUnknown = false;
        boolean completeWithResult = true;
        Error fatalFailure = null;
        AgentDiagnostics.RunRecording recording = null;

        try {
            if (options.diagnostics().isPresent()) {
                recording = options.diagnostics().orElseThrow().beginRun(handle.id());
            }
            CausalCommitter committer = Objects.requireNonNull(runCommitterFactory.open(handle.id(), deadline, () -> handle.cancellationRequested()),
                    "causal committer factory returned null");
            modelCallsBound.accept(handle.modelCalls());
            options.modelCallsBinding().ifPresent(binding -> binding.accept(handle.modelCalls()));
            handle.state(AgentRunState.PREPARING);
            handle
                .eventEmitter()
                .emit(AgentEventCodes.RUN_STARTED,
                        Map.of("agentId", agent.id().value(), "agentVersion", agent.version(), "modelId",
                                agent.modelId()));
            initialMessages.add(AgentMessage.system(ids.newMessageId(), agent.instructions()));
            int defaultHistoryLimit = Math.max(0, request.limits().maxInputMessages() - 1 - request
                .messages()
                .size());
            int sourceHistoryLimit = RunLimits.MAX_INPUT_MESSAGES - 1 - request.messages().size();
            initialMessages.addAll(CausalPrefix.validated(
                    committer.loadPrior(defaultHistoryLimit, sourceHistoryLimit), sourceHistoryLimit));
            initialMessages.addAll(request.messages());
            ModelStreamEventProjection.State signals = new ModelStreamEventProjection.State();
            loop = AgentLoopState.start(initialMessages);
            committer.commitInput(request.messages());

            while (true) {
                checkCancelled(handle);
                checkDeadline(deadline);

                List<AgentMessage> steering = handle.drainSteering();
                if (!steering.isEmpty()) {
                    loop = loop.appendInputs(steering);
                    committer.commitInput(steering);
                    settleConsumedControls(handle, AgentEventCodes.STEERING_CONSUMED, steering);
                }

                loop = loop.beginProviderTurn(request.limits());
                int turnNumber = loop.providerTurns();
                TurnId turnId = ids.newTurnId(handle.id(), turnNumber);
                RunStepBinding step;
                try (var ordinary = ordinaryAdmission(handle, deadline)) {
                    step = materializeStep(stepMaterializer, agent, request, handle, turnId, turnNumber,
                            loop.messages(), handle.modelCalls().snapshot().usage(), deadline);
                }
                Agent stepAgent = step.agent();
                stepAgent
                    .tools()
                    .forEach(tool -> jsonSchemas.validateToolSchema(tool.spec()));
                handle
                    .eventEmitter()
                    .emit(AgentEventCodes.TURN_PREPARED, turnId, null,
                            Map.of("turnNumber", Integer.toString(turnNumber), "messageCount",
                                    Integer.toString(loop.messages().size()), "toolCount",
                                    Integer.toString(stepAgent.tools().size()), "harnessSnapshot",
                                    step.snapshotIdentity()));

                ModelResponse response;
                try (var ordinary = ordinaryAdmission(handle, deadline)) {
                    response = invokeModel(stepAgent, request, step.modelRequest(), turnId, deadline, signals,
                            handle, step.promptCacheScope(), step.authority());
                }
                int observation = recording == null ? -1
                        : recording.providerObserved(turnId, turnNumber, step, loop, response, request.limits());
                AgentCausalReducer.ProviderTransition provider =
                        AgentCausalReducer.reduce(stepAgent, loop, response, request.limits(), jsonSchemas);
                if (recording != null) {
                    recording.providerReduced(observation, provider);
                }
                loop = provider.observedState();
                // Preserve observed usage before local projection or admission can exhaust a budget.
                if (signals.budgetExceeded()) {
                    throw new RunStop(RunTermination.LIMIT_REACHED, "budget.stream-output-characters",
                            "Streamed model output character budget was exhausted");
                }
                emitModelResponse(response, signals, turnId, handle);
                requireStepAuthority(() -> step.authority().observeProvider(response), false);
                handle.modelCalls().submitMain(turnId, stepAgent.model(), step.modelRequest(), step.promptCacheScope(),
                        step.authority(), ignored -> {}).requireAdoption();
                // A response can win the cancellation race. Retain its observed
                // facts, then check cancellation before admitting transcript
                // messages or dispatching later work.
                checkCancelled(handle);
                if (provider instanceof AgentCausalReducer.Rejected rejected) {
                    Map<String, String> invalid = new LinkedHashMap<>();
                    invalid.put("reasonCode", rejected.reasonCode());
                    rejected
                        .schemaName()
                        .ifPresent(schemaName -> invalid.put("schemaName", schemaName));
                    handle.eventEmitter().emit(AgentEventCodes.MODEL_OUTPUT_INVALID, turnId, null, invalid);
                    throw new RunStop(rejected.termination(), rejected.reasonCode(), rejected.message());
                }
                if (provider instanceof AgentCausalReducer.ToolBatch toolTransition) {
                    loop = toolTransition.nextState();
                    List<ToolCall> calls = response.message().toolCalls();
                    handle.state(AgentRunState.RUNNING_TOOLS);
                    ToolBatchPreflight preflight = toolTransition.truncated()
                            ? null
                            : preflightTools(stepAgent, request, turnId, calls, deadline, loop, handle);
                    ToolDispatchPlan dispatchPlan = toolTransition.truncated() || preflight.failure() != null
                            ? ToolDispatchPlan.none(calls.size())
                            : toolDispatchPlan(preflight.prepared());
                    // No Tool handler can run until the complete batch and its
                    // exact dispatch groups are durable.
                    committer.commitToolIntent(response.message(), dispatchPlan);
                    ToolBatchExecution toolBatch;
                    if (toolTransition.truncated()) {
                        toolBatch = rejectTruncatedToolCalls(turnId, calls, loop, handle, committer);
                    } else if (preflight.failure() != null) {
                        toolBatch = completePreflightFailure(calls, preflight.prepared(), preflight.failure(),
                                preflight.failedIndex(), preflight.state(), turnId, handle, committer);
                    } else {
                        toolBatch = executePreparedTools(request, turnId, preflight.prepared(), dispatchPlan, deadline,
                                preflight.state(), handle, committer);
                    }
                    loop = toolBatch.state().completeToolBatch(toolBatch.messages());
                    if (toolBatch.failure() != null) {
                        throw toolBatch.failure();
                    }
                    if (toolBatch.completion() != null) {
                      try (var ordinary = ordinaryAdmission(handle, deadline)) {
                        checkCancelled(handle);
                        AgentLoopRunHandle.DrainedControls boundaryInputs = handle.drainCompletionInputs();
                        if (!boundaryInputs.isEmpty()) {
                            loop = loop.appendInputs(boundaryInputs.messages());
                            committer.commitInput(boundaryInputs.messages());
                            settleConsumedControls(handle,
                                    boundaryInputs.placement() == AgentLoopRunHandle.ControlPlacement.STEERING
                                    ? AgentEventCodes.STEERING_CONSUMED
                                    : AgentEventCodes.FOLLOW_UP_CONSUMED, boundaryInputs.messages());
                            continue;
                        }
                        AgentMessage completionMessage = ToolResultSemantics.completionMessage(ids.newMessageId(),
                                toolBatch.completion().call(), toolBatch.completion().completion());
                        committer.commitFinal(completionMessage);
                        finalText = completionMessage.requireTextOnly();
                        structuredOutput = Optional.empty();
                        loop = loop.completeAfterTool(completionMessage);
                        termination = RunTermination.COMPLETED;
                        reasonCode = "run.completed";
                        reason = "A successful completion Tool ended the run";
                        handle.beginTerminal(AgentRunState.COMPLETED);
                        emitTerminal(handle, AgentEventCodes.RUN_COMPLETED,
                                    Map.of("providerTurns", Integer.toString(loop.providerTurns()), "toolCalls",
                                            Integer.toString(loop.toolCalls()), "completionTool",
                                            toolBatch.completion().call().toolName()));
                        break;
                      }
                    }
                    continue;
                }

                try (var ordinary = ordinaryAdmission(handle, deadline)) {
                FinalAdmission.Candidate finalCandidate = ((AgentCausalReducer.FinalCandidate) provider).candidate();
                if (finalCandidate.structuredOutput().isPresent()) {
                    handle
                        .eventEmitter()
                        .emit(AgentEventCodes.MODEL_OUTPUT_VALIDATED, turnId, null,
                                Map.of("schemaName", finalCandidate.structuredOutput().orElseThrow().schemaName()));
                }
                // Complete all local state-machine admission checks before a
                // Host receives the candidate. This transition is immutable;
                // no final fact is persisted until the gate accepts it.
                AgentLoopState candidateState = finalCandidate.admit();
                FinalizationDecision finalization = evaluateFinalization(stepAgent, request, finalCandidate.message(),
                        candidateState.messages(), handle.modelCalls().snapshot().usage(), turnId, deadline, handle);
                // Local validation and finalization operate on a candidate.
                // Only ACCEPT commits a final result; CONTINUE atomically
                // records the provisional response with sourced feedback.
                checkCancelled(handle);
                loop = candidateState;
                if (finalization.outcome() == FinalizationDecision.Outcome.CONTINUE) {
                    AgentMessage feedback = finalizationFeedback(finalization);
                    AgentLoopState continued = loop.continueAfterFinal(List.of(feedback));
                    committer.commitContinuation(finalCandidate.message(), feedback);
                    handle
                        .eventEmitter()
                        .emit(AgentEventCodes.FINALIZATION_CONTINUED, turnId, null,
                                Map.of("reasonCode", finalization.reasonCode()));
                    loop = continued;
                    continue;
                }
                AgentLoopRunHandle.DrainedControls boundaryInputs = handle.drainCompletionInputs();
                // Linearize cancellation/control admission before the final fact is
                // persisted. An cancellation accepted before this gate prevents the
                // commit; once the gate closes, a later cancellation is rejected.
                committer.commitFinal(finalCandidate.message());
                if (!boundaryInputs.isEmpty()) {
                    loop = loop.continueAfterFinal(boundaryInputs.messages());
                    committer.commitInput(boundaryInputs.messages());
                    settleConsumedControls(handle,
                            boundaryInputs.placement() == AgentLoopRunHandle.ControlPlacement.STEERING
                            ? AgentEventCodes.STEERING_CONSUMED
                            : AgentEventCodes.FOLLOW_UP_CONSUMED, boundaryInputs.messages());
                    continue;
                }

                finalText = finalCandidate.text();
                structuredOutput = finalCandidate.structuredOutput();
                loop = loop.complete();

                termination = RunTermination.COMPLETED;
                reasonCode = "run.completed";
                reason = "Agent produced a final response";
                handle.beginTerminal(AgentRunState.COMPLETED);
                emitTerminal(handle, AgentEventCodes.RUN_COMPLETED,
                            Map.of("providerTurns", Integer.toString(loop.providerTurns()), "toolCalls",
                                    Integer.toString(loop.toolCalls())));
                break;
                }
            }
        } catch (CausalCommitException commitFailure) {
            termination = RunTermination.HOST_FAILURE;
            reasonCode = commitFailure.reasonCode();
            reason = safeMessage(commitFailure);
            commitOutcomeUnknown = commitFailure.outcomeUnknown();
            handle.beginTerminal(AgentRunState.FAILED);
            emitTerminal(handle, AgentEventCodes.RUN_FAILED,
                        Map.of("termination", termination.name(), "reasonCode", reasonCode, "commitOutcomeUnknown",
                                Boolean.toString(commitFailure.outcomeUnknown())));
        } catch (AgentCancellationException cancelled) {
            termination = RunTermination.CANCELLED;
            reasonCode = "run.cancelled";
            reason = handle.cancellationReason();
            handle.beginTerminal(AgentRunState.CANCELLED);
            emitTerminal(handle, AgentEventCodes.RUN_CANCELLED, Map.of("reasonCode", reasonCode));
        } catch (RunStop stopped) {
            termination = stopped.termination();
            reasonCode = stopped.reasonCode();
            reason = safeMessage(stopped);
            if (loop != null && stopped.providerUsage().isPresent()) {
                try {
                    loop = loop.recordProviderFailure(stopped.providerUsage().orElseThrow());
                } catch (Failure overflow) {
                    termination = overflow.termination();
                    reasonCode = overflow.reasonCode();
                    reason = safeMessage(overflow);
                }
            }
            boolean cancelled = termination == RunTermination.CANCELLED;
            handle.beginTerminal(cancelled ? AgentRunState.CANCELLED : AgentRunState.FAILED);
            emitTerminal(handle, cancelled ? AgentEventCodes.RUN_CANCELLED : AgentEventCodes.RUN_FAILED,
                        Map.of("termination", termination.name(), "reasonCode", reasonCode));
        } catch (Failure stopped) {
            termination = stopped.termination();
            reasonCode = stopped.reasonCode();
            reason = safeMessage(stopped);
            handle.beginTerminal(AgentRunState.FAILED);
            emitTerminal(handle, AgentEventCodes.RUN_FAILED,
                        Map.of("termination", termination.name(), "reasonCode", reasonCode));
        } catch (Exception unexpected) {
            termination = RunTermination.INTERNAL_FAILURE;
            reasonCode = "runtime.unexpected-failure";
            reason = safeMessage(unexpected);
            handle.beginTerminal(AgentRunState.FAILED);
            emitTerminal(handle, AgentEventCodes.RUN_FAILED,
                        Map.of("termination", termination.name(), "reasonCode", reasonCode, "exception",
                                unexpected.getClass().getName()));
        } catch (Error fatal) {
            // Do not convert VM/linkage/assertion failures into an ordinary
            // AgentResult, but never strand callers waiting on this handle.
            completeWithResult = false;
            fatalFailure = fatal;
            handle.beginTerminal(AgentRunState.FAILED);
            throw fatal;
        } finally {
            AgentResult terminalResult = null;
            Throwable finalizationFailure = fatalFailure;
            try {
                String controlSettlementFailure = "";
                try {
                    handle.controlsTerminal(termination);
                } catch (RuntimeException settlementFailure) {
                    controlSettlementFailure = safeMessage(settlementFailure);
                }
                Instant finishedAt = clock.instant();
                if (completeWithResult) {
                    List<AgentMessage> resultMessages = loop == null ? List.copyOf(initialMessages) : loop.messages();
                    ModelUsage resultUsage = handle.modelCalls().freeze().usage();
                    terminalResult = new AgentResult(handle.id(), termination, finalText, structuredOutput, resultMessages,
                            resultUsage, startedAt, finishedAt.isBefore(startedAt) ? startedAt : finishedAt,
                            termination == RunTermination.COMPLETED
                            ? Optional.empty()
                            : Optional.of(new RunFailure(reasonCode, reason, commitOutcomeUnknown)),
                            controlSettlementFailure.isEmpty() ? Optional.empty() : Optional.of(controlSettlementFailure));
                    if (recording != null) {
                        recording.completed(loop, terminalResult);
                    }
                }
            } catch (Throwable failure) {
                if (finalizationFailure == null) finalizationFailure = failure;
                else if (finalizationFailure != failure) finalizationFailure.addSuppressed(failure);
            } finally {
                completeRun(handle, terminalResult, finalizationFailure);
            }
            // Preserve fatal-error behavior after making the handle and permit terminal.
            if (fatalFailure == null && finalizationFailure instanceof Error fatal) throw fatal;
        }
    }

    private void failInitialization(AgentLoopRunHandle handle, Throwable initializationFailure) {
        Throwable failure = initializationFailure;
        try {
            handle.beginTerminal(AgentRunState.FAILED);
        } catch (Throwable terminalFailure) {
            failure = retainFailure(failure, terminalFailure);
        }
        try {
            handle.controlsTerminal(RunTermination.INTERNAL_FAILURE);
        } catch (Throwable settlementFailure) {
            failure = retainFailure(failure, settlementFailure);
        }
        completeRun(handle, null, failure);
        if (failure instanceof Error fatal) throw fatal;
    }

    private static Throwable retainFailure(Throwable original, Throwable subsequent) {
        if (original == subsequent) return original;
        if (subsequent instanceof Error && !(original instanceof Error)) {
            subsequent.addSuppressed(original);
            return subsequent;
        }
        original.addSuppressed(subsequent);
        return original;
    }

    private void completeRun(AgentLoopRunHandle handle, AgentResult terminalResult, Throwable failure) {
        RunModelCallScope closingScope = null;
        try {
            synchronized (lifecycleLock) {
                activeRuns.remove(handle);
                if (closed.get()) closingScope = modelScopes.get(handle);
            }
        } finally {
            try {
                runConcurrency.release();
            } finally {
                try {
                    // Capacity is reusable before either completion becomes visible,
                    // including initialization and terminal projection failures.
                    if (failure != null) {
                        handle.failPublisher(failure);
                    } else {
                        try {
                            handle.finish(Objects.requireNonNull(terminalResult, "terminalResult"));
                        } catch (Throwable publicationFailure) {
                            handle.failPublisher(publicationFailure);
                            if (publicationFailure instanceof Error fatal) throw fatal;
                        }
                    }
                } finally {
                    // A failed active cancellation keeps its original Run outcome.
                    // Once it finishes, close still owns any retained side calls.
                    // Publish first so their cleanup cannot strand the Run result
                    // or bypass close's deferred executor-shutdown continuation.
                    if (closingScope != null) closingScope.revoke("Agent runner was closed");
                }
            }
        }
    }

    private static void settleConsumedControls(AgentLoopRunHandle handle,
            EventCode eventCode, List<AgentMessage> messages) {
        handle.controlsConsumed(messages);
        for (AgentMessage message : messages) {
            handle.eventEmitter().emit(eventCode, AgentLoopRunHandle.controlAttributes(message));
        }
    }

    private RunStepBinding materializeStep(RunStepMaterializer materializer, Agent agent, AgentRequest request,
            AgentLoopRunHandle handle, TurnId turnId, int providerTurnNumber, List<AgentMessage> conversation,
            ModelUsage cumulativeUsage, Instant deadline) {
        try {
            return awaitBoundary(() -> materializer.materialize(agent, request, handle.id(), turnId, providerTurnNumber, List.copyOf(
                            conversation), cumulativeUsage, deadline, () -> handle.cancellationRequested()), deadline,
                    handle);
        } catch (TimeoutException timeout) {
            throw new RunStop(RunTermination.HOST_FAILURE, "harness.step-timeout",
                    "Harness step materialization exceeded the run deadline");
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RunStepMaterializationException classified) {
            RuntimeException original = originalModelCallStop(classified);
            if (original != null) {
                throw original;
            }
            throw new RunStop(RunTermination.HOST_FAILURE, classified.reasonCode(), safeMessage(classified));
        } catch (RunStop known) {
            throw known;
        } catch (Failure known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new RunStop(RunTermination.HOST_FAILURE, "harness.step-failed",
                    "Harness step materialization failed: " + safeMessage(failure));
        }
    }

    /**
     * Harness transport may wrap a side call's existing Runtime stop. Recover
     * only the original Core types; arbitrary provider codes remain Host errors.
     */
    private static RuntimeException originalModelCallStop(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof RunStop || current instanceof Failure) {
                return (RuntimeException) current;
            }
            current = current.getCause();
        }
        return null;
    }

    private ModelResponse invokeModel(Agent agent, AgentRequest agentRequest, ModelRequest modelRequest, TurnId turnId,
            Instant deadline, ModelStreamEventProjection.State signals, AgentLoopRunHandle handle,
            Optional<String> promptCacheScope, RunStepAuthority authority) {
        try {
            AgentTranscript.effectiveModelContext(modelRequest.messages());
        } catch (IllegalArgumentException invalidContext) {
            throw new RunStop(RunTermination.HOST_FAILURE, "harness.step-context-invalid",
                    "Harness step produced an invalid model transcript: " + safeMessage(invalidContext));
        }
        AgentModelBudget.enforceInput(modelRequest, agentRequest.limits());
        handle.state(AgentRunState.RUNNING_MODEL);
        handle.eventEmitter().emit(AgentEventCodes.MODEL_STARTED, turnId, null, Map.of("modelId", agent.modelId()));
        signals.beginTurn();
        ModelStreamEventProjection stream =
                new ModelStreamEventProjection(handle, turnId, agentRequest.limits(), signals);
        RunModelCallScope.Call call = null;
        try {
            call = handle.modelCalls().submitMain(turnId, agent.model(), modelRequest,
                    promptCacheScope, authority, stream);
            ModelResponse response = call.await(handle.cancellationSignal());
            AgentLoopState.validateProviderResponse(response);
            return response;
        } catch (RunStop known) {
            if (known.termination() == RunTermination.MODEL_OUTCOME_UNKNOWN) {
                Map<String, String> attributes = new LinkedHashMap<>();
                attributes.put("errorCode", known.reasonCode());
                if (call != null) attributes.put("occurrencePhase", call.context().occurrence().snapshot().phase().name());
                handle.eventEmitter().emit(AgentEventCodes.MODEL_OUTCOME_UNKNOWN, turnId, null, attributes);
            }
            throw known;
        } catch (Failure rejected) {
            throw rejected;
        } catch (ModelAttemptBudgetException rejected) {
            throw new RunStop(RunTermination.LIMIT_REACHED, "budget.model-attempt", safeMessage(rejected));
        } catch (ModelExecutionException known) {
            if (known.kind() == ModelFailureKind.UNKNOWN) {
                Map<String, String> attributes = new LinkedHashMap<>();
                attributes.put("errorCode", known.errorCode());
                known
                    .providerResponseId()
                    .ifPresent(responseId -> attributes.put("providerResponseId", responseId));
                handle.eventEmitter().emit(AgentEventCodes.MODEL_OUTCOME_UNKNOWN, turnId, null, attributes);
                throw new RunStop(RunTermination.MODEL_OUTCOME_UNKNOWN, known.errorCode(), safeMessage(known),
                        Optional.of(known.usage()));
            }
            throw new RunStop(RunTermination.MODEL_FAILURE, known.errorCode(), safeMessage(known),
                    Optional.of(known.usage()));
        } catch (RuntimeException failure) {
            if (call != null && call.possiblyStarted()) {
                handle
                    .eventEmitter()
                    .emit(AgentEventCodes.MODEL_OUTCOME_UNKNOWN, turnId, null,
                            Map.of("errorCode", "model.call-outcome-unknown"));
                throw new RunStop(RunTermination.MODEL_OUTCOME_UNKNOWN, "model.call-outcome-unknown",
                        "Model call failed after dispatch may have started: " + safeMessage(failure));
            }
            throw new RunStop(RunTermination.MODEL_FAILURE, "model.call-failed",
                    "Model call failed: " + safeMessage(failure));
        } finally {
            // Drain admitted progress before returning a response or failure.
            // A retained sink cannot mutate this run after the boundary closes.
            stream.close();
        }
    }

    static void requireStepAuthority(Supplier<AdmissionDecision> check, boolean beforeDispatch) {
        Optional<ModelUsage> knownUsage = beforeDispatch ? Optional.of(ModelUsage.zero()) : Optional.empty();
        AdmissionDecision decision;
        try {
            decision = Objects.requireNonNull(check.get(), "Step authority decision");
        } catch (RuntimeException failure) {
            throw new RunStop(RunTermination.HOST_FAILURE, "harness.source-authority-failed",
                    "Step source authority could not establish current admission", knownUsage);
        }
        if (decision.outcome() == AdmissionDecision.Outcome.REJECT) {
            throw new RunStop(RunTermination.HOST_FAILURE, decision.reasonCode(), decision.explanation(), knownUsage);
        }
    }

    private static void emitTerminal(AgentLoopRunHandle handle, EventCode code,
            Map<String, String> attributes) {
        ModelUsage usage = handle.modelCalls().freeze().usage();
        List<RunModelCallScope.CallUsage> calls = handle.modelCalls().frozenCallUsage();
        handle.eventEmitter().emitModelUsage(calls);
        Map<String, String> terminal = new LinkedHashMap<>(attributes);
        terminal.put("inputTokens", Long.toString(usage.inputTokens()));
        terminal.put("outputTokens", Long.toString(usage.outputTokens()));
        terminal.put("inputTokensReported", Boolean.toString(usage.inputTokensReported()));
        terminal.put("outputTokensReported", Boolean.toString(usage.outputTokensReported()));
        terminal.put("costReported", Boolean.toString(usage.costReported()));
        terminal.put("usageComplete", Boolean.toString(usage.complete()));
        terminal.put("logicalModelCalls", Long.toString(calls.stream()
                .filter(RunModelCallScope.CallUsage::providerStarted).count()));
        handle.eventEmitter().emitTerminal(code, terminal);
    }

    private static void emitModelResponse(ModelResponse response, ModelStreamEventProjection.State signals,
            TurnId turnId, AgentLoopRunHandle handle) {
        ModelStreamEventProjection.emitCanonicalToolCommentary(response.message(), signals, turnId, handle);
        Map<String, String> accepted = new LinkedHashMap<>();
        accepted.put("finishReason", response.finishReason());
        accepted.put("responseStatus", response.status().name());
        accepted.put("messageId", response.message().id().value());
        CanonicalMessageContentDigest.Evidence content =
                CanonicalMessageContentDigest.capture(response.message().content());
        accepted.put("contentDigestVersion", content.digestVersion());
        accepted.put("contentSha256", content.sha256());
        accepted.put("contentParts", Integer.toString(content.parts()));
        accepted.put("textCharacters", Long.toString(content.textCharacters()));
        accepted.put("resourceCount", Integer.toString(content.resources()));
        accepted.put("inputTokens", Long.toString(response.usage().inputTokens()));
        accepted.put("outputTokens", Long.toString(response.usage().outputTokens()));
        accepted.put("inputTokensReported", Boolean.toString(response.usage().inputTokensReported()));
        accepted.put("outputTokensReported", Boolean.toString(response.usage().outputTokensReported()));
        accepted.put("costReported", Boolean.toString(response.usage().costReported()));
        accepted.put("usageComplete", Boolean.toString(response.usage().complete()));
        accepted.put("toolCalls", Integer.toString(response.message().toolCalls().size()));
        handle.eventEmitter().emit(AgentEventCodes.MODEL_RESPONSE_OBSERVED, turnId, null, accepted);
    }

    private FinalizationDecision evaluateFinalization(Agent agent, AgentRequest request, AgentMessage output,
            List<AgentMessage> transcript, ModelUsage usage, TurnId turnId, Instant deadline,
            AgentLoopRunHandle handle) {
        if (options.finalizationGate().isEmpty()) {
            return FinalizationDecision.accept();
        }
        FinalizationDecision decision;
        try {
            decision = awaitBoundary(() -> options
                        .finalizationGate()
                        .orElseThrow()
                        .decide(
                                new FinalizationContext(handle.id(), turnId, agent, output, transcript, usage, request.metadata(), deadline, () -> handle.cancellationRequested())),
                    deadline, handle);
        } catch (TimeoutException timeout) {
            throw new RunStop(RunTermination.HOST_FAILURE, "finalization.timeout",
                    "Finalization gate exceeded the run deadline");
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RunStop known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new RunStop(RunTermination.HOST_FAILURE, "finalization.failed",
                    "Finalization gate failed: " + safeMessage(failure));
        }
        if (decision == null) {
            throw new RunStop(RunTermination.HOST_FAILURE, "finalization.invalid-decision",
                    "Finalization gate returned no decision");
        }
        if (decision.outcome() == FinalizationDecision.Outcome.REJECT) {
            throw new RunStop(RunTermination.REJECTED, decision.reasonCode(), decision.explanation());
        }
        return decision;
    }

    private AgentMessage finalizationFeedback(FinalizationDecision decision) {
        return AgentMessage
            .builder(ids.newMessageId(), MessageRole.USER)
            .text(decision.explanation())
            .metadata(Map.of("runtime.input.kind", "finalization-continuation", "finalization.reason-code",
                    decision.reasonCode()))
            .build();
    }

    private ToolBatchPreflight preflightTools(Agent agent, AgentRequest request, TurnId turnId, List<ToolCall> calls,
            Instant runDeadline, AgentLoopState loop, AgentLoopRunHandle handle) {
        AgentLoopState state = loop;
        List<PreparedTool> prepared = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            try {
                prepared.add(prepareTool(agent, turnId, call, handle));
            } catch (RuntimeException failure) {
                return ToolBatchPreflight.failure(prepared, failure, prepared.size(), state);
            }
        }

        for (int index = 0; index < prepared.size(); index++) {
            PreparedTool tool = prepared.get(index);
            if (tool.tool() == null) {
                continue;
            }
            try {
                evaluateToolAdmission(agent, request, turnId, tool, runDeadline, handle);
            } catch (RuntimeException failure) {
                return ToolBatchPreflight.failure(prepared, failure, index, state);
            }
        }

        return ToolBatchPreflight.success(prepared, state);
    }

    private void evaluateToolAdmission(Agent agent, AgentRequest request, TurnId turnId, PreparedTool prepared,
            Instant deadline, AgentLoopRunHandle handle) {
        if (options.toolAdmissionGate().isEmpty()) {
            return;
        }
        AdmissionDecision decision;
        try (var ordinary = ordinaryAdmission(handle, deadline)) {
            decision = awaitBoundary(() -> options
                        .toolAdmissionGate()
                        .orElseThrow()
                        .admit(
                                new ToolAdmissionContext(handle.id(), turnId, agent, prepared.call(), prepared.tool(), request.metadata(), deadline, () -> handle.cancellationRequested())),
                    deadline, handle);
        } catch (TimeoutException timeout) {
            throw new RunStop(RunTermination.HOST_FAILURE, "tool-admission.timeout",
                    "Tool-admission gate exceeded the run deadline");
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RunStop known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new RunStop(RunTermination.HOST_FAILURE, "tool-admission.failed",
                    "Tool-admission gate failed: " + safeMessage(failure));
        }
        if (decision == null) {
            throw new RunStop(RunTermination.HOST_FAILURE, "tool-admission.invalid-decision",
                    "Tool-admission gate returned no decision");
        }
        if (decision.outcome() == AdmissionDecision.Outcome.REJECT) {
            throw new RunStop(RunTermination.REJECTED, decision.reasonCode(), decision.explanation());
        }
    }

    private ToolBatchExecution executePreparedTools(AgentRequest request, TurnId turnId, List<PreparedTool> prepared,
            ToolDispatchPlan dispatchPlan, Instant runDeadline, AgentLoopState state, AgentLoopRunHandle handle,
            CausalCommitter committer) {
        List<AgentMessage> messages = new ArrayList<>(prepared.size());
        RuntimeException batchFailure = null;
        ToolCompletion completion = null;
        boolean priorWriteFailed = false;
        int next = 0;
        while (next < prepared.size()) {
            int batchEnd = dispatchPlan.groupEnd(next);
            List<ToolTaskResult> outcomes;
            RunControlInbox.OrdinaryPermit permission = null;
            RuntimeException admissionFailure = null;
            try { permission = ordinaryAdmission(handle, runDeadline); }
            catch (RuntimeException failure) { admissionFailure = failure; }
            if (admissionFailure != null) {
                RuntimeException denied = admissionFailure;
                outcomes = prepared.subList(next, batchEnd).stream()
                        .map(tool -> ToolTaskResult.failure(tool.call(), denied)).toList();
            } else try (var ordinary = permission) {
            if (batchEnd - next > 1) {
                outcomes = executeParallelReadBatch(request, turnId, prepared.subList(next, batchEnd), runDeadline,
                        handle);
            } else {
                PreparedTool tool = prepared.get(next);
                if (priorWriteFailed && isWrite(tool)) {
                    ToolResult skipped = ToolResult.failure("TOOL_BATCH_SKIPPED_AFTER_WRITE_FAILURE",
                            "Tool was not executed because an earlier write in the same model batch failed");
                    emitToolResult(handle, turnId, tool.call(), skipped);
                    outcomes = List.of(ToolTaskResult.success(tool.call(), skipped));
                } else {
                    outcomes = List.of(
                            executePreparedTask(request, turnId, tool, runDeadline, handle, handle.cancellationSignal()));
                }
                batchEnd = next + 1;
            }
            }

            boolean stopAfterSettledBatch = false;
            for (int index = 0; index < outcomes.size(); index++) {
                PreparedTool tool = prepared.get(next + index);
                ToolTaskResult outcome = outcomes.get(index);
                ToolSettlement settlement = settleToolOutcome(turnId, tool, outcome, handle, committer);
                messages.add(settlement.message());
                batchFailure = selectToolFailure(batchFailure, settlement.failure());
                if (tool.declaredEffectKind() == EffectKind.WRITE
                        && settlement.result().outcome() != ToolResult.Outcome.SUCCEEDED) {
                    priorWriteFailed = true;
                }
                if (settlement.failure() == null && settlement.completion() != null) {
                    completion = new ToolCompletion(tool.call(), settlement.completion());
                }
                if (settlement.failure() != null || isTerminalToolResult(settlement.result())) {
                    stopAfterSettledBatch = true;
                }
                if (completion != null) {
                    stopAfterSettledBatch = true;
                }
            }
            next = batchEnd;
            if (stopAfterSettledBatch) {
                break;
            }
        }
        for (int index = next; index < prepared.size(); index++) {
            PreparedTool skipped = prepared.get(index);
            ToolResult result =
                    ToolResult.failure("TOOL_BATCH_SKIPPED",
                            "Tool was not executed because an earlier tool ended the run");
            emitToolResult(handle, turnId, skipped.call(), result);
            AgentMessage message = toolMessage(skipped.call(), result);
            committer.commitToolResult(message);
            messages.add(message);
        }
        return new ToolBatchExecution(messages, batchFailure, state, completion);
    }

    private ToolDispatchPlan toolDispatchPlan(List<PreparedTool> prepared) {
        StringBuilder dispatchable = new StringBuilder(prepared.size());
        StringBuilder parallelLinks = new StringBuilder(prepared.size());
        int next = 0;
        while (next < prepared.size()) {
            int batchEnd = parallelReadBatchEnd(prepared, next);
            boolean parallel = batchEnd - next > 1;
            for (int index = next; index < batchEnd; index++) {
                dispatchable.append(prepared.get(index).tool() == null ? '0' : '1');
                parallelLinks.append(parallel && index > next ? '1' : '0');
            }
            next = batchEnd;
        }
        return new ToolDispatchPlan(dispatchable.toString(), parallelLinks.toString());
    }

    private int parallelReadBatchEnd(List<PreparedTool> prepared, int start) {
        if (readBatchExecutor == null || !isParallelRead(prepared.get(start))) {
            return start + 1;
        }
        int end = start + 1;
        while (end < prepared.size() && isParallelRead(prepared.get(end))) {
            end++;
        }
        return end;
    }

    private boolean isParallelRead(PreparedTool prepared) {
        return prepared.tool() != null && !prepared.tool().completesRun()
                && prepared.tool().effectKind() == EffectKind.READ_ONLY
                && options.parallelReadOnlyTools().contains(prepared.tool().spec().name());
    }

    private List<ToolTaskResult> executeParallelReadBatch(AgentRequest request, TurnId turnId, List<PreparedTool> batch,
            Instant runDeadline, AgentLoopRunHandle handle) {
        List<CompletableFuture<ToolTaskResult>> pending = new ArrayList<>(batch.size());
        for (PreparedTool tool : batch) {
            try {
                pending.add(CompletableFuture.supplyAsync(() -> executePreparedTask(request, turnId, tool, runDeadline,
                                handle, handle.cancellationSignal()), readBatchExecutor));
            } catch (RejectedExecutionException rejected) {
                pending.add(CompletableFuture.completedFuture(ToolTaskResult.failure(tool.call(),
                        new RunStop(RunTermination.INTERNAL_FAILURE, "tool.read-batch-rejected",
                                "Read batch executor rejected an admitted Tool"))));
            }
        }
        CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).join();
        return pending.stream().map(CompletableFuture::join).toList();
    }

    private ToolSettlement settleToolOutcome(TurnId turnId, PreparedTool tool, ToolTaskResult outcome,
            AgentLoopRunHandle handle, CausalCommitter committer) {
        ToolResult result;
        RuntimeException outcomeFailure;
        boolean alreadyEmitted;
        ToolResultSemantics.Complete completion = null;
        if (outcome.failure() == null) {
            result = outcome.result();
            alreadyEmitted = tool.tool() != null;
            ToolResultSemantics.Decision decision =
                    ToolResultSemantics.classify(result, tool.tool() != null && tool.tool().completesRun());
            outcomeFailure = decision instanceof ToolResultSemantics.Stop stopped
                    ? new RunStop(stopped.termination(), stopped.reasonCode(), stopped.reason())
                    : null;
            if (decision instanceof ToolResultSemantics.Complete completed) {
                completion = completed;
            }
        } else {
            result = failureResult(outcome.failure());
            alreadyEmitted = false;
            outcomeFailure = outcome.failure();
        }
        if (!alreadyEmitted) {
            emitToolResult(handle, turnId, tool.call(), result);
        }
        AgentMessage message = toolMessage(tool.call(), result);
        try {
            committer.commitToolResult(message);
        } catch (AgentCancellationException cancelled) {
            if (isToolOutcomeUnknown(outcomeFailure)) {
                outcomeFailure.addSuppressed(cancelled);
                throw outcomeFailure;
            }
            throw cancelled;
        } catch (CausalCommitException commitFailure) {
            if (isToolOutcomeUnknown(outcomeFailure)) {
                outcomeFailure.addSuppressed(commitFailure);
                throw outcomeFailure;
            }
            throw commitFailure;
        }
        return new ToolSettlement(message, result, outcomeFailure, completion);
    }

    private ToolBatchExecution completePreflightFailure(List<ToolCall> calls, List<PreparedTool> prepared,
            RuntimeException failure, int failedIndex, AgentLoopState state, TurnId turnId, AgentLoopRunHandle handle,
            CausalCommitter committer) {
        List<AgentMessage> messages = new ArrayList<>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            ToolResult result;
            boolean alreadyEmitted = false;
            if (index < prepared.size() && prepared.get(index).immediateResult() != null) {
                result = prepared.get(index).immediateResult();
            } else if (index == failedIndex) {
                result = failureResult(failure);
            } else {
                result = ToolResult.failure("TOOL_BATCH_SKIPPED",
                        "Tool was not executed because batch preflight stopped");
            }
            if (!alreadyEmitted) {
                emitToolResult(handle, turnId, call, result);
            }
            AgentMessage message = toolMessage(call, result);
            committer.commitToolResult(message);
            messages.add(message);
        }
        return new ToolBatchExecution(messages, failure, state, null);
    }

    private AgentMessage toolMessage(ToolCall call, ToolResult result) {
        Map<String, String> metadata = new LinkedHashMap<>(result.metadata());
        ToolResultFact fact = ToolResultFact.from(call.toolName(), result);
        return AgentMessage.tool(ids.newMessageId(), call.id(), result.payload(), fact, metadata);
    }

    private static ToolResult failureResult(RuntimeException failure) {
        if (failure instanceof Failure stopped) {
            return ToolResult.terminalFailure(stopped.reasonCode(), safeMessage(stopped));
        }
        if (failure instanceof RunStop stopped) {
            return ToolResult.terminalFailure(stopped.reasonCode(), safeMessage(stopped));
        }
        if (failure instanceof AgentCancellationException) {
            return ToolResult.failure("TOOL_CANCELLED",
                    "Tool was not executed or did not complete because the run was cancelled");
        }
        return ToolResult.terminalFailure("TOOL_BATCH_FAILURE", safeMessage(failure));
    }

    private static RuntimeException selectToolFailure(RuntimeException current, RuntimeException candidate) {
        if (candidate == null) {
            return current;
        }
        if (isToolOutcomeUnknown(candidate) && !isToolOutcomeUnknown(current)) {
            return candidate;
        }
        return current == null ? candidate : current;
    }

    private static boolean isToolOutcomeUnknown(RuntimeException failure) {
        return failure instanceof RunStop stopped && stopped.termination() == RunTermination.TOOL_OUTCOME_UNKNOWN;
    }

    private PreparedTool prepareTool(Agent agent, TurnId turnId, ToolCall call, AgentLoopRunHandle handle) {
        handle.eventEmitter().emit(AgentEventCodes.TOOL_PROPOSED, turnId, call.id(), ToolCallEventFacts.project(call));

        Optional<Tool> found = agent.findTool(call.toolName());
        if (found.isEmpty()) {
            ToolResult missing = ToolResult.failure("TOOL_NOT_FOUND", "Tool '" + call.toolName() + "' is not available");
            return PreparedTool.immediate(call, missing, null);
        }
        Tool tool = found.orElseThrow();

        OfflineJsonSchemaValidator.Validation validation = jsonSchemas.validateToolArguments(tool.spec(), call.input());
        if (!validation.valid()) {
            ToolResult invalid = ToolResult.failure("TOOL_ARGUMENTS_INVALID", validation.explanation());
            return PreparedTool.immediate(call, invalid, tool.effectKind());
        }

        return PreparedTool.executable(call, tool);
    }

    private ToolBatchExecution rejectTruncatedToolCalls(TurnId turnId, List<ToolCall> calls, AgentLoopState loop,
            AgentLoopRunHandle handle, CausalCommitter committer) {
        AgentLoopState state = loop;
        List<AgentMessage> results = new ArrayList<>(calls.size());
        RuntimeException failure = null;
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            ToolResult result;
            if (failure == null) {
                try {
                    handle.eventEmitter().emit(AgentEventCodes.TOOL_PROPOSED, turnId, call.id(), ToolCallEventFacts.project(call));
                    result = ToolResult.failure("TOOL_ARGUMENTS_TRUNCATED",
                            "Tool call was not executed because the provider response ended at its output limit; "
                            + "the arguments are truncated and unsafe to run. Do not repeat the same large payload; "
                            + "split the work into smaller complete Tool calls");
                    emitToolResult(handle, turnId, call, result);
                } catch (RuntimeException stopped) {
                    failure = stopped;
                    result = failureResult(stopped);
                    emitToolResult(handle, turnId, call, result);
                }
            } else {
                result = ToolResult.failure("TOOL_BATCH_SKIPPED",
                        "Tool was not executed because truncated-call rejection stopped");
                emitToolResult(handle, turnId, call, result);
            }
            AgentMessage message = toolMessage(call, result);
            committer.commitToolResult(message);
            results.add(message);
        }
        return new ToolBatchExecution(results, failure, state, null);
    }

    private static boolean isWrite(PreparedTool prepared) {
        return prepared.tool() != null && prepared.tool().effectKind() == EffectKind.WRITE;
    }

    private ToolTaskResult executePreparedTask(AgentRequest request, TurnId turnId, PreparedTool prepared,
            Instant runDeadline, AgentLoopRunHandle handle, CompletionStage<?> cancellationSignal) {
        boolean acquired = false;
        try {
            acquireToolPermit(runDeadline, handle, cancellationSignal);
            acquired = true;
            ToolResult result = executePreparedTool(request, turnId, prepared, runDeadline, handle, cancellationSignal);
            return ToolTaskResult.success(prepared.call(), result);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            RuntimeException failure;
            if (handle.cancellationRequested() || cancellationSignal.toCompletableFuture().isDone()) {
                failure = new AgentCancellationException("Tool batch was cancelled while waiting to execute");
            } else {
                failure = new RunStop(RunTermination.INTERNAL_FAILURE, "tool.execution-interrupted",
                        "Tool execution was interrupted without an accepted cancellation");
            }
            return ToolTaskResult.failure(prepared.call(), failure);
        } catch (RuntimeException failure) {
            return ToolTaskResult.failure(prepared.call(), failure);
        } finally {
            if (acquired) {
                toolConcurrency.release();
            }
        }
    }

    private void acquireToolPermit(Instant runDeadline, AgentLoopRunHandle handle,
            CompletionStage<?> cancellationSignal) throws InterruptedException {
        long pollNanos = TimeUnit.MILLISECONDS.toNanos(25);
        while (true) {
            checkCancelled(handle);
            if (cancellationSignal.toCompletableFuture().isDone()) {
                throw new AgentCancellationException("Tool batch was cancelled while waiting to execute");
            }
            Instant now = clock.instant();
            if (!now.isBefore(runDeadline)) {
                checkDeadline(runDeadline);
            }
            long remainingNanos;
            try {
                remainingNanos = Duration.between(now, runDeadline).toNanos();
            } catch (ArithmeticException tooLarge) {
                remainingNanos = Long.MAX_VALUE;
            }
            if (toolConcurrency.tryAcquire(Math.max(1L, Math.min(pollNanos, remainingNanos)), TimeUnit.NANOSECONDS)) {
                return;
            }
        }
    }

    private ToolResult executePreparedTool(AgentRequest request, TurnId turnId, PreparedTool prepared,
            Instant runDeadline, AgentLoopRunHandle handle, CompletionStage<?> cancellationSignal) {
        if (prepared.immediateResult() != null) {
            return prepared.immediateResult();
        }
        ToolCall call = prepared.call();
        Tool tool = prepared.tool();

        checkCancelled(handle);
        if (cancellationSignal.toCompletableFuture().isDone()) {
            throw new AgentCancellationException("Tool batch was cancelled");
        }
        checkDeadline(runDeadline);
        handle.state(AgentRunState.RUNNING_TOOLS);
        handle.eventEmitter().emit(AgentEventCodes.TOOL_STARTED, turnId, call.id(), Map.of("toolName", call.toolName()));

        Instant toolDeadline = earlier(runDeadline, deadlineAfter(clock.instant(), tool.timeout()));
        ToolResult result;
        BoundaryInvoker.Invocation<ToolResult> boundary = null;
        ToolProgressGate progress = new ToolProgressGate(handle.eventEmitter(), turnId, call.id());
        try {
            ToolInvocation invocation =
                    new ToolInvocation(handle.id(), turnId, call.id(), call.toolName(), call.input(), request.metadata());
            ToolExecutionContext context = new ToolExecutionContext(toolDeadline,
                    () -> handle.cancellationRequested() || cancellationSignal.toCompletableFuture().isDone(), progress);
            boundary = boundaries.invoke(() -> {
                // Executor admission is not handler admission. The worker may start
                // after cancellation or the deadline, before Awaiter can retire it.
                if (context.cancellationToken().isCancellationRequested()) {
                    return CompletableFuture.completedFuture(ToolResult.failure("TOOL_CANCELLED",
                            "Tool was not executed because the run was cancelled"));
                }
                // Later completion of an admitted handler remains an authoritative fact.
                if (!clock.instant().isBefore(toolDeadline)) {
                    return CompletableFuture.completedFuture(ToolResult.terminalFailure("TOOL_TIMEOUT_BEFORE_DISPATCH",
                            "Tool deadline elapsed before dispatch"));
                }
                return tool.handler().execute(invocation, context);
            });
            result = Objects.requireNonNull(BoundaryAwaiter.await(boundary, toolDeadline, clock, cancellationSignal),
                    "Tool handler returned a null result");
        } catch (TimeoutException timeout) {
            if (boundary != null && boundary.possiblyStarted()) {
                result = ToolResult.unknown("TOOL_TIMEOUT_OUTCOME_UNKNOWN",
                        "Tool timed out; the external invocation outcome is unknown");
            } else {
                result = ToolResult.terminalFailure("TOOL_TIMEOUT_BEFORE_DISPATCH",
                        "Tool deadline elapsed before dispatch");
            }
        } catch (AgentCancellationException cancelled) {
            if (tool.effectKind() == EffectKind.WRITE && boundary != null && boundary.possiblyStarted()) {
                result = ToolResult.unknown("TOOL_CANCELLED_OUTCOME_UNKNOWN",
                        "Tool was cancelled after dispatch; the external write outcome is unknown");
            } else {
                throw cancelled;
            }
        } catch (ToolExecutionException known) {
            result = switch (known.kind()) {
                case KNOWN_FAILURE -> ToolResult.failure(known.errorCode(), safeMessage(known));
                case UNKNOWN -> ToolResult.unknown(known.errorCode(), safeMessage(known));
            };
        } catch (RunStop stopped) {
            if (tool.effectKind() == EffectKind.WRITE && boundary != null && boundary.possiblyStarted()) {
                result = ToolResult.unknown("TOOL_RUNTIME_STOP_OUTCOME_UNKNOWN",
                        "Runtime stopped after Tool dispatch; the external write outcome is unknown");
            } else {
                throw stopped;
            }
        } catch (RuntimeException unexpected) {
            if (boundary == null || !boundary.possiblyStarted()) {
                result = ToolResult.terminalFailure("TOOL_NOT_DISPATCHED",
                        "Tool could not be dispatched: " + safeMessage(unexpected));
            } else {
                result = tool.effectKind() == EffectKind.WRITE
                        ? ToolResult.unknown("TOOL_UNEXPECTED_OUTCOME_UNKNOWN",
                                "Unexpected tool failure; external outcome is unknown")
                        : ToolResult.terminalFailure("TOOL_UNEXPECTED_FAILURE", safeMessage(unexpected));
            }
        } finally {
            progress.close();
        }

        ToolResult.Outcome handlerOutcome = result.outcome();
        ToolOutputValidationOutcome outputValidationOutcome = ToolOutputValidationOutcome.NOT_APPLICABLE;
        if (result.outcome() == ToolResult.Outcome.SUCCEEDED) {
            OfflineJsonSchemaValidator.Validation outputValidation =
                    jsonSchemas.validateToolResult(tool.spec(), result.structuredJson());
            if (!outputValidation.valid()) {
                outputValidationOutcome = ToolOutputValidationOutcome.REJECTED;
                result = ToolResult.rejected(result,
                        result.structuredJson().isEmpty() ? "TOOL_OUTPUT_MISSING" : "TOOL_OUTPUT_INVALID",
                        outputValidation.explanation());
            } else if (tool.spec().outputJsonSchema().isPresent()) {
                outputValidationOutcome = ToolOutputValidationOutcome.ACCEPTED;
                result = ToolResult.accepted(result);
            }
        }

        emitToolResult(handle, turnId, call,
                new ToolExecutionObservation(result, handlerOutcome, outputValidationOutcome));
        return result;
    }

    private static boolean isTerminalToolResult(ToolResult result) {
        return result != null && result.disposition() == ToolResult.Disposition.STOP;
    }

    private void emitToolResult(AgentLoopRunHandle handle, TurnId turnId, ToolCall call, ToolResult result) {
        emitToolResult(handle, turnId, call, ToolExecutionObservation.committed(result));
    }

    private void emitToolResult(AgentLoopRunHandle handle, TurnId turnId, ToolCall call,
            ToolExecutionObservation observation) {
        ToolResult result = observation.committedResult();
        EventCode code = observation.outputValidation() == ToolOutputValidationOutcome.REJECTED
                ? AgentEventCodes.TOOL_RESULT_REJECTED
                : switch (result.outcome()) {
            case SUCCEEDED -> AgentEventCodes.TOOL_SUCCEEDED;
            case KNOWN_FAILURE -> AgentEventCodes.TOOL_FAILED;
            case UNKNOWN -> AgentEventCodes.TOOL_OUTCOME_UNKNOWN;
        };
        handle
            .eventEmitter()
            .emit(code, turnId, call.id(),
                    Map.of("toolName", call.toolName(), "outcome", result.outcome().name(), "admission",
                            result.admission().name(), "disposition", result.disposition().name(), "errorCode",
                            result.errorCode(), "admissionCode", result.admissionCode(), "handlerOutcome",
                            observation.handlerOutcome().name()));
    }

    private RunControlInbox.OrdinaryPermit ordinaryAdmission(AgentLoopRunHandle handle, Instant deadline) {
        checkCancelled(handle); checkDeadline(deadline);
        RunControlInbox.OrdinaryPermit permit;
        try { permit = Objects.requireNonNull(handle.acquireOrdinary(deadline), "ordinary permit"); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            checkCancelled(handle);
            throw new RunStop(RunTermination.INTERNAL_FAILURE, "run.admission-interrupted", "Ordinary admission interrupted");
        }
        try { checkCancelled(handle); checkDeadline(deadline); return permit; }
        catch (RuntimeException failure) { permit.close(); throw failure; }
    }

    private void checkCancelled(AgentLoopRunHandle handle) {
        if (handle.cancellationRequested()) {
            throw new AgentCancellationException(handle.cancellationReason());
        }
    }

    private void checkDeadline(Instant deadline) {
        if (!clock.instant().isBefore(deadline)) {
            throw new RunStop(RunTermination.LIMIT_REACHED, "budget.duration", "Run duration budget was exhausted");
        }
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private static Instant deadlineAfter(Instant startedAt, Duration duration) {
        try {
            return startedAt.plus(duration);
        } catch (DateTimeException overflow) {
            return Instant.MAX;
        }
    }

    private <T> T awaitBoundary(Supplier<? extends CompletionStage<T>> operation, Instant deadline,
            AgentLoopRunHandle handle) throws TimeoutException {
        return BoundaryAwaiter.await(boundaries.invoke(operation), deadline, clock, handle.cancellationSignal());
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.length() <= 2_048 ? message : message.substring(0, 2_048);
    }


    @Override
    public void close() {
        List<AgentLoopRunHandle> runs;
        List<RunModelCallScope> scopes;
        synchronized (lifecycleLock) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            runs = List.copyOf(activeRuns);
            scopes = modelScopes.entrySet().stream()
                    .filter(entry -> !activeRuns.contains(entry.getKey()))
                    .map(Map.Entry::getValue).toList();
        }
        // Every captured run retains deferred owner cleanup even if a cancellation
        // acknowledgement fails synchronously.
        AtomicInteger remaining = new AtomicInteger(runs.size());
        runs.forEach(handle -> handle.result().whenComplete((ignored, failure) -> {
            if (remaining.decrementAndGet() == 0) {
                shutdownOwnedExecutors();
            }
        }));
        Throwable closeFailure = null;
        for (AgentLoopRunHandle handle : runs) {
            try {
                handle.cancel("Agent runner was closed");
            } catch (RuntimeException | Error failure) {
                closeFailure = closeFailure == null ? failure : retainFailure(closeFailure, failure);
            }
        }
        // A successful Run releases its permit and leaves activeRuns while
        // admitted side calls retain their original scope. Owner close must
        // revoke those calls even when no ordinary Run is active, including a
        // late-bound raw stage.
        for (RunModelCallScope scope : scopes) {
            try {
                scope.revoke("Agent runner was closed");
            } catch (RuntimeException | Error failure) {
                closeFailure = closeFailure == null ? failure : retainFailure(closeFailure, failure);
            }
        }
        if (runs.isEmpty()) shutdownOwnedExecutors();
        if (closeFailure instanceof Error error) {
            throw error;
        }
        if (closeFailure instanceof RuntimeException failure) {
            throw failure;
        }
    }

    private void shutdownOwnedExecutors() {
        if (readBatchExecutor != null) {
            readBatchExecutor.shutdownNow();
        }
        boundaryExecutor.shutdownNow();
        eventDelivery.shutdown();
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }

    private record PreparedTool(ToolCall call, Tool tool, ToolResult immediateResult, EffectKind declaredEffectKind) {
        private static PreparedTool executable(ToolCall call, Tool tool) {
            return new PreparedTool(Objects.requireNonNull(call, "call"), Objects.requireNonNull(tool, "tool"), null,
                    tool.effectKind());
        }

        private static PreparedTool immediate(ToolCall call, ToolResult result, EffectKind declaredEffectKind) {
            // A known declaration classifies the failure without granting dispatch eligibility.
            return new PreparedTool(Objects.requireNonNull(call, "call"), null, Objects.requireNonNull(result, "result"),
                    declaredEffectKind);
        }
    }

    private record ToolTaskResult(ToolCall call, ToolResult result, RuntimeException failure) {
        private static ToolTaskResult success(ToolCall call, ToolResult result) {
            return new ToolTaskResult(Objects.requireNonNull(call, "call"), Objects.requireNonNull(result, "result"),
                    null);
        }

        private static ToolTaskResult failure(ToolCall call, RuntimeException failure) {
            return new ToolTaskResult(Objects.requireNonNull(call, "call"), null,
                    Objects.requireNonNull(failure, "failure"));
        }
    }

    private record ToolSettlement(AgentMessage message, ToolResult result, RuntimeException failure,
            ToolResultSemantics.Complete completion) {}

    private record ToolExecutionObservation(ToolResult committedResult, ToolResult.Outcome handlerOutcome,
            ToolOutputValidationOutcome outputValidation) {
        private ToolExecutionObservation {
            committedResult = Objects.requireNonNull(committedResult, "committedResult");
            handlerOutcome = Objects.requireNonNull(handlerOutcome, "handlerOutcome");
            outputValidation = Objects.requireNonNull(outputValidation, "outputValidation");
        }

        private static ToolExecutionObservation committed(ToolResult result) {
            return new ToolExecutionObservation(result, result.outcome(), ToolOutputValidationOutcome.NOT_APPLICABLE);
        }
    }

    private enum ToolOutputValidationOutcome {
        NOT_APPLICABLE,
        ACCEPTED,
        REJECTED
    }

    private record ToolBatchPreflight(List<PreparedTool> prepared, RuntimeException failure, int failedIndex,
            AgentLoopState state) {
        private ToolBatchPreflight {
            prepared = List.copyOf(prepared);
            state = Objects.requireNonNull(state, "state");
            if (failure == null && failedIndex != -1) {
                throw new IllegalArgumentException("Successful preflight cannot have a failed index");
            }
        }

        private static ToolBatchPreflight success(List<PreparedTool> prepared, AgentLoopState state) {
            return new ToolBatchPreflight(prepared, null, -1, state);
        }

        private static ToolBatchPreflight failure(List<PreparedTool> prepared, RuntimeException failure, int failedIndex,
                AgentLoopState state) {
            return new ToolBatchPreflight(prepared, Objects.requireNonNull(failure, "failure"), failedIndex, state);
        }
    }

    private record ToolCompletion(ToolCall call, ToolResultSemantics.Complete completion) {
        private ToolCompletion {
            call = Objects.requireNonNull(call, "call");
            completion = Objects.requireNonNull(completion, "completion");
        }
    }

    private record ToolBatchExecution(List<AgentMessage> messages, RuntimeException failure, AgentLoopState state,
            ToolCompletion completion) {
        private ToolBatchExecution {
            messages = List.copyOf(messages);
            state = Objects.requireNonNull(state, "state");
        }
    }
}
