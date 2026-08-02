package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalRequest;
import com.alibaba.compileflow.agent.api.attestation.RunAttestationContext;
import com.alibaba.compileflow.agent.api.attestation.RuntimeAttestation;
import com.alibaba.compileflow.agent.api.attestation.TurnAttestationContext;
import com.alibaba.compileflow.agent.api.context.ContextFailureMode;
import com.alibaba.compileflow.agent.api.context.ContextItem;
import com.alibaba.compileflow.agent.api.context.ContextSource;
import com.alibaba.compileflow.agent.api.context.ContextSourceContext;
import com.alibaba.compileflow.agent.api.context.ContextTransformContext;
import com.alibaba.compileflow.agent.api.context.ContextTransformer;
import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.event.AgentEventCodes;
import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;
import com.alibaba.compileflow.agent.api.guardrail.GuardrailDecision;
import com.alibaba.compileflow.agent.api.guardrail.InputGuardrail;
import com.alibaba.compileflow.agent.api.guardrail.InputGuardrailContext;
import com.alibaba.compileflow.agent.api.guardrail.OutputGuardrail;
import com.alibaba.compileflow.agent.api.guardrail.OutputGuardrailContext;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelExecutionException;
import com.alibaba.compileflow.agent.api.model.JsonOutputSchema;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.model.StructuredOutput;
import com.alibaba.compileflow.agent.api.policy.PolicyDecision;
import com.alibaba.compileflow.agent.api.policy.PolicyOutcome;
import com.alibaba.compileflow.agent.api.policy.ToolPolicyContext;
import com.alibaba.compileflow.agent.api.runtime.AgentCancellationException;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.api.runtime.AgentRunHandle;
import com.alibaba.compileflow.agent.api.runtime.AgentRunner;
import com.alibaba.compileflow.agent.api.runtime.AgentRunState;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.session.SessionStore;
import com.alibaba.compileflow.agent.api.tool.EffectKind;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolExecutionContext;
import com.alibaba.compileflow.agent.api.tool.ToolExecutionException;
import com.alibaba.compileflow.agent.api.tool.ToolFailureKind;
import com.alibaba.compileflow.agent.api.tool.ToolInvocation;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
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
import java.util.concurrent.atomic.AtomicLong;

/** Provider-neutral local reference implementation of the Agent loop. */
final class LocalAgentRunner implements AgentRunner {

    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
    private static final int EVENT_DELIVERY_THREAD_HEADROOM = 16;
    private static final int MAX_OUTSTANDING_TOOL_TASKS = 4_096;

    private final LocalAgentRunnerOptions options;
    private final Clock clock;
    private final AgentIdGenerator ids;
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final Executor toolExecutor;
    private final ExecutorService ownedToolExecutor;
    private final Semaphore runConcurrency;
    private final Semaphore toolConcurrency;
    private final Semaphore toolTaskCapacity;
    private final OfflineJsonSchemaValidator jsonSchemas =
            new OfflineJsonSchemaValidator();
    private final Object lifecycleLock = new Object();
    private final Set<LocalRunHandle> activeRuns =
            ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    public LocalAgentRunner(LocalAgentRunnerOptions options) {
        this.options = Objects.requireNonNull(options, "options");
        this.clock = options.clock();
        this.ids = options.idGenerator();
        this.runConcurrency = new Semaphore(options.maxConcurrentRuns());
        if (options.executor().isPresent()) {
            this.executor = options.executor().orElseThrow();
            this.ownedExecutor = null;
        } else {
            ThreadFactory threads = runnable -> {
                Thread thread = new Thread(
                        runnable,
                        "compileflow-agent-" + THREAD_SEQUENCE.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
            int threadLimit = options.maxConcurrentRuns()
                    + EVENT_DELIVERY_THREAD_HEADROOM;
            this.ownedExecutor = new ThreadPoolExecutor(
                    0,
                    threadLimit,
                    60L,
                    TimeUnit.SECONDS,
                    new SynchronousQueue<>(),
                    threads,
                    new ThreadPoolExecutor.AbortPolicy());
            this.executor = ownedExecutor;
        }
        this.toolConcurrency = new Semaphore(options.maxToolConcurrency());
        int toolTaskLimit = Math.max(
                options.maxToolConcurrency(),
                Math.min(
                        MAX_OUTSTANDING_TOOL_TASKS,
                        options.maxConcurrentRuns()
                                * options.maxToolConcurrency()));
        this.toolTaskCapacity = new Semaphore(toolTaskLimit);
        if (options.maxToolConcurrency() == 1) {
            this.toolExecutor = executor;
            this.ownedToolExecutor = null;
        } else if (options.toolExecutor().isPresent()) {
            this.toolExecutor = options.toolExecutor().orElseThrow();
            this.ownedToolExecutor = null;
        } else {
            ThreadFactory toolThreads = runnable -> {
                Thread thread = new Thread(
                        runnable,
                        "compileflow-agent-tool-"
                                + THREAD_SEQUENCE.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
            this.ownedToolExecutor = new ThreadPoolExecutor(
                    options.maxToolConcurrency(),
                    options.maxToolConcurrency(),
                    0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(toolTaskLimit),
                    toolThreads,
                    new ThreadPoolExecutor.AbortPolicy());
            this.toolExecutor = ownedToolExecutor;
        }
    }

    @Override
    public AgentRunHandle start(
            Agent agent, AgentRequest request) {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(request, "request");
        if (closed.get()) {
            throw new IllegalStateException("Agent runner is closed");
        }
        if (request.sessionId().isPresent()
                && options.sessionStore().isEmpty()) {
            throw new IllegalArgumentException(
                    "AgentRequest has a sessionId but no SessionStore is configured");
        }
        agent.tools().forEach(tool ->
                jsonSchemas.validateToolSchema(tool.spec()));
        agent.outputSchema().ifPresent(jsonSchemas::validateOutputSchema);

        RunId runId = ids.newRunId();
        ReplayEventPublisher<AgentEvent> publisher =
                new ReplayEventPublisher<>(executor);
        RunEventEmitter events = new RunEventEmitter(
                runId,
                clock,
                ids,
                publisher,
                agent.budget().maxEvents(),
                agent.budget().maxOutputCharacters());
        LocalRunHandle handle = new LocalRunHandle(
                runId, publisher, events);
        synchronized (lifecycleLock) {
            if (closed.get()) {
                throw new IllegalStateException("Agent runner is closed");
            }
            if (!runConcurrency.tryAcquire()) {
                throw new RejectedExecutionException(
                        "Maximum concurrent Agent runs were reached");
            }
            activeRuns.add(handle);
            try {
                executor.execute(() -> execute(agent, request, handle));
            } catch (RejectedExecutionException rejected) {
                activeRuns.remove(handle);
                runConcurrency.release();
                throw new RejectedExecutionException(
                        "Agent runner executor rejected the run", rejected);
            } catch (RuntimeException failure) {
                activeRuns.remove(handle);
                runConcurrency.release();
                throw failure;
            }
        }
        return handle;
    }

    private void execute(
            Agent agent,
            AgentRequest request,
            LocalRunHandle handle) {
        Instant startedAt = clock.instant();
        Instant deadline = deadlineAfter(
                startedAt, agent.budget().maxDuration());
        List<AgentMessage> messages = new ArrayList<>();
        ModelUsage usage = ModelUsage.zero();
        String finalText = "";
        Optional<StructuredOutput> structuredOutput = Optional.empty();
        RunTermination termination = RunTermination.INTERNAL_FAILURE;
        String reasonCode = "runtime.internal-failure";
        String reason = "Agent run failed internally";
        boolean completeWithResult = true;

        try {
            handle.state(AgentRunState.PREPARING);
            handle.eventEmitter().emit(
                    AgentEventCodes.RUN_STARTED,
                    Map.of(
                            "agentId", agent.id().value(),
                            "agentVersion", agent.version(),
                            "modelId", agent.modelId()));
            Optional<RuntimeAttestation> runAttestation = attestRun(
                    agent, request, startedAt, deadline, handle);
            evaluateInputGuardrails(
                    agent, request, deadline, handle);

            messages.add(AgentMessage.system(
                    ids.newMessageId(), agent.instructions()));

            RunSession session = openSession(
                    request, handle);
            if (session != null) {
                messages.addAll(session.load(deadline));
            }
            messages.addAll(request.messages());
            RunCounters counters = new RunCounters();
            validateInitialTranscript(messages, counters);
            if (session != null) {
                session.append(request.messages(), deadline);
            }

            int turnNumber = 0;
            while (true) {
                checkCancelled(handle);
                checkDeadline(deadline);

                List<AgentMessage> steering = handle.drainSteering();
                if (!steering.isEmpty()) {
                    registerMessages(
                            steering,
                            counters,
                            RunTermination.CONTEXT_FAILURE,
                            "context.duplicate-message-id");
                    messages.addAll(steering);
                    if (session != null) {
                        session.append(steering, deadline);
                    }
                }

                turnNumber++;
                if (turnNumber > agent.budget().maxProviderTurns()) {
                    throw new RunStop(
                            RunTermination.BUDGET_EXHAUSTED,
                            "budget.provider-turns",
                            "Provider turn budget was exhausted");
                }
                TurnId turnId = ids.newTurnId(handle.id(), turnNumber);
                handle.eventEmitter().emit(
                        AgentEventCodes.TURN_PREPARED,
                        turnId,
                        null,
                        Map.of(
                                "turnNumber", Integer.toString(turnNumber),
                                "messageCount", Integer.toString(messages.size()),
                                "toolCount", Integer.toString(
                                        agent.tools().size())));

                ModelResponse response = invokeModel(
                        agent,
                        request,
                        messages,
                        turnId,
                        runAttestation,
                        deadline,
                        counters,
                        handle);
                try {
                    usage = usage.plus(response.usage());
                } catch (ArithmeticException usageOverflow) {
                    throw new RunStop(
                            RunTermination.BUDGET_EXHAUSTED,
                            "budget.usage-overflow",
                            "Cumulative model usage exceeded the runtime range");
                }
                counters.outputCharacters = ModelPayloadBudget.reserveOutput(
                        counters.outputCharacters,
                        response,
                        agent.budget());
                ModelPayloadBudget.enforceUsage(
                        agent.budget(), usage, counters.outputCharacters);
                // A provider response may win the same boundary race as an
                // accepted abort. Preserve its usage/event fact, but do not
                // admit a new transcript message or start later work after an
                // accepted cancellation.
                checkCancelled(handle);
                List<ToolCall> calls = response.message().toolCalls();
                registerMessage(
                        response.message(),
                        counters,
                        RunTermination.MODEL_FAILURE,
                        "model.duplicate-message-id");
                if (!calls.isEmpty()) {
                    // Tool call IDs are transcript correlation keys. Reject
                    // ambiguity before persisting the assistant message or
                    // starting any tool preflight work.
                    registerToolCalls(calls, counters);
                    messages.add(response.message());
                    handle.state(AgentRunState.RUNNING_TOOLS);
                    ToolBatchExecution toolBatch =
                            isTruncatedFinishReason(response.finishReason())
                                    ? rejectTruncatedToolCalls(
                                    agent,
                                    turnId,
                                    calls,
                                    counters,
                                    handle)
                                    : executeTools(
                                    agent,
                                    request,
                                    turnId,
                                    calls,
                                    deadline,
                                    counters,
                                    handle);
                    registerMessages(
                            toolBatch.messages(),
                            counters,
                            RunTermination.INTERNAL_FAILURE,
                            "runtime.duplicate-message-id");
                    messages.addAll(toolBatch.messages());
                    if (session != null) {
                        try {
                            List<AgentMessage> committedBatch =
                                    new ArrayList<>(
                                            toolBatch.messages().size() + 1);
                            committedBatch.add(response.message());
                            committedBatch.addAll(toolBatch.messages());
                            session.append(committedBatch, deadline);
                        } catch (AgentCancellationException cancelled) {
                            if (isToolOutcomeUnknown(toolBatch.failure())) {
                                toolBatch.failure().addSuppressed(cancelled);
                                throw toolBatch.failure();
                            }
                            throw cancelled;
                        } catch (RunStop sessionFailure) {
                            if (isToolOutcomeUnknown(toolBatch.failure())) {
                                toolBatch.failure().addSuppressed(sessionFailure);
                                throw toolBatch.failure();
                            }
                            throw sessionFailure;
                        }
                    }
                    if (toolBatch.failure() != null) {
                        throw toolBatch.failure();
                    }
                    continue;
                }

                messages.add(response.message());

                String candidateFinalText = response.message().text();
                Optional<StructuredOutput> candidateStructuredOutput =
                        validateStructuredOutput(
                                agent,
                                candidateFinalText,
                                turnId,
                                handle);
                evaluateOutputGuardrails(
                        agent,
                        request,
                        response.message(),
                        messages,
                        usage,
                        turnId,
                        deadline,
                        handle);
                if (session != null) {
                    // A blocked final answer remains an in-run diagnostic fact
                    // but is not admitted into future session context.
                    session.append(List.of(response.message()), deadline);
                }
                List<AgentMessage> boundaryInputs =
                        handle.drainCompletionInputs();
                if (!boundaryInputs.isEmpty()) {
                    registerMessages(
                            boundaryInputs,
                            counters,
                            RunTermination.CONTEXT_FAILURE,
                            "context.duplicate-message-id");
                    messages.addAll(boundaryInputs);
                    if (session != null) {
                        session.append(boundaryInputs, deadline);
                    }
                    continue;
                }

                finalText = candidateFinalText;
                structuredOutput = candidateStructuredOutput;

                termination = RunTermination.COMPLETED;
                reasonCode = "run.completed";
                reason = "Agent produced a final response";
                handle.beginTerminal(AgentRunState.COMPLETED);
                handle.eventEmitter().emitTerminal(
                        AgentEventCodes.RUN_COMPLETED,
                        Map.of(
                                "providerTurns", Integer.toString(turnNumber),
                                "toolCalls", Integer.toString(
                                        counters.toolCalls),
                                "externalWrites", Integer.toString(
                                        counters.externalWrites),
                                "approvalRequests", Integer.toString(
                                        counters.approvalRequests),
                                "inputTokens", Long.toString(
                                        usage.inputTokens()),
                                "outputTokens", Long.toString(
                                        usage.outputTokens()),
                                "inputTokensReported", Boolean.toString(
                                        usage.inputTokensReported()),
                                "outputTokensReported", Boolean.toString(
                                        usage.outputTokensReported()),
                                "costReported", Boolean.toString(
                                        usage.costReported()),
                                "usageComplete", Boolean.toString(
                                        usage.complete())));
                break;
            }
        } catch (AgentCancellationException cancelled) {
            termination = RunTermination.CANCELLED;
            reasonCode = "run.cancelled";
            reason = handle.abortReason();
            handle.beginTerminal(AgentRunState.CANCELLED);
            handle.eventEmitter().emitTerminal(
                    AgentEventCodes.RUN_CANCELLED,
                    Map.of("reasonCode", reasonCode));
        } catch (RunStop stopped) {
            termination = stopped.termination();
            reasonCode = stopped.reasonCode();
            reason = safeMessage(stopped);
            handle.beginTerminal(AgentRunState.FAILED);
            handle.eventEmitter().emitTerminal(
                    AgentEventCodes.RUN_FAILED,
                    Map.of(
                            "termination", termination.name(),
                            "reasonCode", reasonCode));
        } catch (Exception unexpected) {
            termination = RunTermination.INTERNAL_FAILURE;
            reasonCode = "runtime.unexpected-failure";
            reason = safeMessage(unexpected);
            handle.beginTerminal(AgentRunState.FAILED);
            handle.eventEmitter().emitTerminal(
                    AgentEventCodes.RUN_FAILED,
                    Map.of(
                            "termination", termination.name(),
                            "reasonCode", reasonCode,
                            "exception", unexpected.getClass().getName()));
        } catch (Error fatal) {
            // Do not convert VM/linkage/assertion failures into an ordinary
            // AgentResult, but never strand callers waiting on this handle.
            completeWithResult = false;
            handle.beginTerminal(AgentRunState.FAILED);
            handle.failPublisher(fatal);
            throw fatal;
        } finally {
            Instant finishedAt = clock.instant();
            try {
                if (completeWithResult) {
                    handle.finish(new AgentResult(
                            handle.id(),
                            termination,
                            finalText,
                            structuredOutput,
                            List.copyOf(messages),
                            usage,
                            startedAt,
                            finishedAt.isBefore(startedAt)
                                    ? startedAt
                                    : finishedAt,
                            Map.of(
                                    "reasonCode", reasonCode,
                                    "reason", reason,
                                    "usageComplete", Boolean.toString(
                                            usage.complete()))));
                }
            } finally {
                activeRuns.remove(handle);
                runConcurrency.release();
            }
        }
    }

    private RunSession openSession(
            AgentRequest request, LocalRunHandle handle) {
        if (request.sessionId().isEmpty()) {
            return null;
        }
        SessionStore store = options.sessionStore().orElseThrow();
        return new RunSession(
                request.sessionId().orElseThrow(),
                store,
                handle.id(),
                clock,
                handle.eventEmitter(),
                handle.cancellationSignal());
    }

    private ModelResponse invokeModel(
            Agent agent,
            AgentRequest agentRequest,
            List<AgentMessage> messages,
            TurnId turnId,
            Optional<RuntimeAttestation> runAttestation,
            Instant deadline,
            RunCounters counters,
            LocalRunHandle handle) {
        List<ModelTool> modelTools = agent.tools().stream()
                .map(tool -> new ModelTool(
                        tool.spec().name(),
                        tool.spec().description(),
                        tool.spec().inputJsonSchema(),
                        tool.spec().schemaDialect(),
                        tool.spec().outputJsonSchema(),
                        Map.of(
                                "effect.kind", tool.spec().effect().kind().name(),
                                "effect.risk", tool.spec().effect().risk().name())))
                .toList();
        List<AgentMessage> effectiveMessages = loadContextSources(
                messages,
                agentRequest,
                turnId,
                deadline,
                handle);
        effectiveMessages = transformContext(
                effectiveMessages, turnId, deadline, handle);
        ModelRequest modelRequest;
        try {
            TranscriptValidator.effectiveModelContext(effectiveMessages);
            modelRequest = new ModelRequest(
                    effectiveMessages,
                    modelTools,
                    agent.modelOptions(),
                    agent.outputSchema());
        } catch (IllegalArgumentException invalidContext) {
            throw new RunStop(
                    RunTermination.CONTEXT_FAILURE,
                    "context.transform-invalid",
                    "Context pipeline produced an invalid model transcript: "
                            + safeMessage(invalidContext));
        }
        ModelPayloadBudget.enforceInput(modelRequest, agent.budget());
        attestTurn(
                agent,
                modelRequest,
                turnId,
                runAttestation,
                deadline,
                handle);
        handle.state(AgentRunState.RUNNING_MODEL);
        handle.eventEmitter().emit(
                AgentEventCodes.MODEL_STARTED,
                turnId,
                null,
                Map.of("modelId", agent.modelId()));
        ModelCallContext context = new ModelCallContext(
                handle.id(), turnId, deadline,
                () -> handle.cancellationRequested());
        AtomicBoolean acceptingStreamEvents = new AtomicBoolean(true);
        try {
            CompletionStage<ModelResponse> generation =
                    agent.model().generate(
                            modelRequest,
                            context,
                            event -> {
                                if (acceptingStreamEvents.get()) {
                                    emitModelStreamEvent(
                                            handle,
                                            turnId,
                                            event,
                                            agent.budget(),
                                            counters);
                                }
                            });
            if (generation == null) {
                throw new RunStop(
                        RunTermination.MODEL_FAILURE,
                        "model.invalid-generation",
                        "Model adapter returned no completion stage");
            }
            ModelResponse response;
            try {
                response = BoundaryAwaiter.await(
                        generation,
                        deadline,
                        clock,
                        handle.cancellationSignal());
            } finally {
                acceptingStreamEvents.set(false);
            }
            if (counters.eventBudgetExceeded.get()) {
                throw new RunStop(
                        RunTermination.BUDGET_EXHAUSTED,
                        "budget.events",
                        "Run event budget was exhausted");
            }
            if (counters.streamBudgetExceeded.get()) {
                throw new RunStop(
                        RunTermination.BUDGET_EXHAUSTED,
                        "budget.stream-output-characters",
                        "Streamed model output character budget was exhausted");
            }
            if (response == null) {
                throw new RunStop(
                        RunTermination.MODEL_FAILURE,
                        "model.invalid-response",
                        "Model adapter completed without a response");
            }
            if (response.message().role() != MessageRole.ASSISTANT) {
                throw new RunStop(
                        RunTermination.MODEL_FAILURE,
                        "model.invalid-message-role",
                        "Model response message must have ASSISTANT role");
            }
            handle.eventEmitter().emit(
                    AgentEventCodes.MODEL_RESPONSE_ACCEPTED,
                    turnId,
                    null,
                    Map.of(
                            "finishReason", response.finishReason(),
                            "inputTokens", Long.toString(
                                    response.usage().inputTokens()),
                            "outputTokens", Long.toString(
                                    response.usage().outputTokens()),
                            "inputTokensReported", Boolean.toString(
                                    response.usage().inputTokensReported()),
                            "outputTokensReported", Boolean.toString(
                                    response.usage().outputTokensReported()),
                            "costReported", Boolean.toString(
                                    response.usage().costReported()),
                            "usageComplete", Boolean.toString(
                                    response.usage().complete()),
                            "toolCalls", Integer.toString(
                                    response.message().toolCalls().size())));
            return response;
        } catch (TimeoutException timeout) {
            throw new RunStop(
                    RunTermination.MODEL_OUTCOME_UNKNOWN,
                    "model.timeout-outcome-unknown",
                    "Model call timed out; provider acceptance, response, and cost are unknown");
        } catch (RunStop known) {
            throw known;
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (ModelExecutionException known) {
            if (known.kind()
                    == com.alibaba.compileflow.agent.api.model.ModelFailureKind.UNKNOWN) {
                Map<String, String> attributes = new LinkedHashMap<>();
                attributes.put("errorCode", known.errorCode());
                known.providerResponseId().ifPresent(responseId ->
                        attributes.put("providerResponseId", responseId));
                handle.eventEmitter().emit(
                        AgentEventCodes.MODEL_OUTCOME_UNKNOWN,
                        turnId,
                        null,
                        attributes);
                throw new RunStop(
                        RunTermination.MODEL_OUTCOME_UNKNOWN,
                        known.errorCode(),
                        safeMessage(known));
            }
            throw new RunStop(
                    RunTermination.MODEL_FAILURE,
                    known.errorCode(),
                    safeMessage(known));
        } catch (RuntimeException failure) {
            throw new RunStop(
                    RunTermination.MODEL_FAILURE,
                    "model.call-failed",
                    "Model call failed: " + safeMessage(failure));
        } finally {
            // A provider may retain the sink and publish after its terminal
            // stage.  The committed response is the boundary: late progress
            // is observational noise and must not mutate the run history.
            acceptingStreamEvents.set(false);
        }
    }

    private Optional<RuntimeAttestation> attestRun(
            Agent agent,
            AgentRequest request,
            Instant createdAt,
            Instant deadline,
            LocalRunHandle handle) {
        if (options.runtimeAttestor().isEmpty()) {
            return Optional.empty();
        }
        try {
            RuntimeAttestation attestation = BoundaryAwaiter.await(
                    options.runtimeAttestor().orElseThrow().attestRun(
                            new RunAttestationContext(
                                    handle.id(),
                                    agent,
                                    request,
                                    options.grantedCapabilities(),
                                    createdAt)),
                    deadline,
                    clock,
                    handle.cancellationSignal());
            handle.eventEmitter().emit(
                    AgentEventCodes.RUN_SNAPSHOT_COMMITTED,
                    attestationAttributes(attestation));
            return Optional.of(attestation);
        } catch (TimeoutException timeout) {
            throw new RunStop(
                    RunTermination.GOVERNANCE_FAILURE,
                    "governance.run-attestation-timeout",
                    "Run attestation exceeded the run deadline");
        } catch (RunStop known) {
            throw known;
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            throw new RunStop(
                    RunTermination.GOVERNANCE_FAILURE,
                    "governance.run-attestation-failed",
                    "Run attestation failed: " + safeMessage(failure));
        }
    }

    private void evaluateInputGuardrails(
            Agent agent,
            AgentRequest request,
            Instant deadline,
            LocalRunHandle handle) {
        for (InputGuardrail guardrail : options.inputGuardrails()) {
            GuardrailDecision decision;
            try {
                decision = BoundaryAwaiter.await(
                        guardrail.evaluate(new InputGuardrailContext(
                                handle.id(),
                                agent.id(),
                                agent.version(),
                                request.messages(),
                                request.metadata(),
                                deadline,
                                () -> handle.cancellationRequested())),
                        deadline,
                        clock,
                        handle.cancellationSignal());
            } catch (TimeoutException timeout) {
                throw guardrailFailure(
                        guardrail, "input", "timeout",
                        "Input guardrail exceeded the run deadline");
            } catch (AgentCancellationException cancelled) {
                throw cancelled;
            } catch (RunStop known) {
                throw known;
            } catch (RuntimeException failure) {
                throw guardrailFailure(
                        guardrail, "input", "failed",
                        "Input guardrail failed: " + safeMessage(failure));
            }
            applyGuardrailDecision(
                    guardrail, "input", decision, null, handle);
        }
    }

    private void evaluateOutputGuardrails(
            Agent agent,
            AgentRequest request,
            AgentMessage output,
            List<AgentMessage> transcript,
            ModelUsage usage,
            TurnId turnId,
            Instant deadline,
            LocalRunHandle handle) {
        for (OutputGuardrail guardrail : options.outputGuardrails()) {
            GuardrailDecision decision;
            try {
                decision = BoundaryAwaiter.await(
                        guardrail.evaluate(new OutputGuardrailContext(
                                handle.id(),
                                agent.id(),
                                agent.version(),
                                output,
                                List.copyOf(transcript),
                                usage,
                                request.metadata(),
                                deadline,
                                () -> handle.cancellationRequested())),
                        deadline,
                        clock,
                        handle.cancellationSignal());
            } catch (TimeoutException timeout) {
                throw guardrailFailure(
                        guardrail, "output", "timeout",
                        "Output guardrail exceeded the run deadline");
            } catch (AgentCancellationException cancelled) {
                throw cancelled;
            } catch (RunStop known) {
                throw known;
            } catch (RuntimeException failure) {
                throw guardrailFailure(
                        guardrail, "output", "failed",
                        "Output guardrail failed: " + safeMessage(failure));
            }
            applyGuardrailDecision(
                    guardrail, "output", decision, turnId, handle);
        }
    }

    private void applyGuardrailDecision(
            RuntimeExtension guardrail,
            String stage,
            GuardrailDecision decision,
            TurnId turnId,
            LocalRunHandle handle) {
        if (decision == null) {
            throw guardrailFailure(
                    guardrail,
                    stage,
                    "invalid-result",
                    "Guardrail returned no decision");
        }
        GuardrailDecision validated = decision;
        Map<String, String> attributes = Map.of(
                "guardrailId", guardrail.id(),
                "guardrailVersion", guardrail.version(),
                "stage", stage,
                "outcome", validated.outcome().name(),
                "reasonCode", validated.reasonCode());
        if (validated.outcome() == GuardrailDecision.Outcome.BLOCK) {
            try {
                handle.eventEmitter().emit(
                        AgentEventCodes.GUARDRAIL_TRIPPED,
                        turnId,
                        null,
                        attributes);
            } catch (RunStop eventBudgetExhausted) {
                // The reserved terminal event must preserve the safety block.
            }
            throw new RunStop(
                    RunTermination.GUARDRAIL_REJECTED,
                    validated.reasonCode(),
                    validated.explanation());
        }
        handle.eventEmitter().emit(
                AgentEventCodes.GUARDRAIL_EVALUATED,
                turnId,
                null,
                attributes);
    }

    private static RunStop guardrailFailure(
            RuntimeExtension guardrail,
            String stage,
            String suffix,
            String message) {
        return new RunStop(
                RunTermination.GUARDRAIL_FAILURE,
                "guardrail." + stage + "." + suffix,
                message + ": " + guardrail.id());
    }

    private void attestTurn(
            Agent agent,
            ModelRequest modelRequest,
            TurnId turnId,
            Optional<RuntimeAttestation> runAttestation,
            Instant deadline,
            LocalRunHandle handle) {
        if (options.runtimeAttestor().isEmpty()) {
            return;
        }
        List<String> contextComponents = new ArrayList<>();
        options.contextSources().forEach(source ->
                contextComponents.add(componentIdentity(
                        "context-source", source)));
        options.contextTransformers().forEach(transformer ->
                contextComponents.add(componentIdentity(
                        "context-transformer", transformer)));
        try {
            RuntimeAttestation attestation = BoundaryAwaiter.await(
                    options.runtimeAttestor().orElseThrow().attestTurn(
                            new TurnAttestationContext(
                                    handle.id(),
                                    turnId,
                                    agent,
                                    modelRequest,
                                    runAttestation.map(
                                            RuntimeAttestation::digest),
                                    contextComponents,
                                    clock.instant())),
                    deadline,
                    clock,
                    handle.cancellationSignal());
            handle.eventEmitter().emit(
                    AgentEventCodes.TURN_SNAPSHOT_COMMITTED,
                    turnId,
                    null,
                    attestationAttributes(attestation));
        } catch (TimeoutException timeout) {
            throw new RunStop(
                    RunTermination.GOVERNANCE_FAILURE,
                    "governance.turn-attestation-timeout",
                    "Turn attestation exceeded the run deadline");
        } catch (RunStop known) {
            throw known;
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            throw new RunStop(
                    RunTermination.GOVERNANCE_FAILURE,
                    "governance.turn-attestation-failed",
                    "Turn attestation failed: " + safeMessage(failure));
        }
    }

    private static String componentIdentity(
            String kind, RuntimeExtension extension) {
        return kind + ":" + extension.id() + "@" + extension.version()
                + "#" + extension.artifactDigest().orElse("unbound");
    }

    private static Map<String, String> attestationAttributes(
            RuntimeAttestation attestation) {
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("attestationKind", attestation.kind());
        attributes.put("digest", attestation.digest());
        attestation.metadata().forEach((key, value) ->
                attributes.put("attestation." + key, value));
        return Map.copyOf(attributes);
    }

    private List<AgentMessage> loadContextSources(
            List<AgentMessage> conversation,
            AgentRequest request,
            TurnId turnId,
            Instant deadline,
            LocalRunHandle handle) {
        if (options.contextSources().isEmpty()) {
            return List.copyOf(conversation);
        }
        List<AgentMessage> effective = new ArrayList<>(conversation);
        for (ContextSource source : options.contextSources()) {
            source.validateIdentity();
            List<ContextItem> items;
            try {
                items = List.copyOf(BoundaryAwaiter.await(
                        source.load(new ContextSourceContext(
                                handle.id(),
                                turnId,
                                List.copyOf(conversation),
                                request.metadata(),
                                deadline,
                                () -> handle.cancellationRequested())),
                        deadline,
                        clock,
                        handle.cancellationSignal()));
            } catch (TimeoutException timeout) {
                if (source.failureMode() == ContextFailureMode.REQUIRED) {
                    throw new RunStop(
                            RunTermination.MODEL_FAILURE,
                            "context.source-timeout",
                            "Required context source timed out: " + source.id());
                }
                emitContextSourceFailure(
                        source, turnId, "context.source-timeout", handle);
                continue;
            } catch (AgentCancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                if (source.failureMode() == ContextFailureMode.REQUIRED) {
                    throw new RunStop(
                            RunTermination.MODEL_FAILURE,
                            "context.source-failed",
                            "Required context source failed: " + source.id()
                                    + ": " + safeMessage(failure));
                }
                emitContextSourceFailure(
                        source, turnId, "context.source-failed", handle);
                continue;
            }

            int accepted = 0;
            int expired = 0;
            for (ContextItem item : items) {
                if (item.expiresAt().isPresent()
                        && !clock.instant().isBefore(
                        item.expiresAt().orElseThrow())) {
                    expired++;
                    continue;
                }
                Map<String, String> metadata = new LinkedHashMap<>();
                metadata.put("context.source.id", source.id());
                metadata.put("context.source.version", source.version());
                metadata.put("context.item.id", item.id());
                metadata.put("context.trust", item.trust().name());
                metadata.put(
                        "context.sensitivity", item.sensitivity().name());
                metadata.put(
                        "context.persistence", item.persistence().name());
                metadata.put(
                        "context.observed-at", item.observedAt().toString());
                item.expiresAt().ifPresent(value ->
                        metadata.put("context.expires-at", value.toString()));
                item.metadata().forEach((key, value) ->
                        metadata.put("context.meta." + key, value));
                effective.add(AgentMessage.context(
                        ids.newMessageId(), item.content(), metadata));
                accepted++;
            }
            handle.eventEmitter().emit(
                    AgentEventCodes.CONTEXT_SOURCE_LOADED,
                    turnId,
                    null,
                    Map.of(
                            "sourceId", source.id(),
                            "sourceVersion", source.version(),
                            "acceptedItems", Integer.toString(accepted),
                            "expiredItems", Integer.toString(expired)));
        }
        return List.copyOf(effective);
    }

    private void emitContextSourceFailure(
            ContextSource source,
            TurnId turnId,
            String reasonCode,
            LocalRunHandle handle) {
        handle.eventEmitter().emit(
                AgentEventCodes.CONTEXT_SOURCE_FAILED,
                turnId,
                null,
                Map.of(
                        "sourceId", source.id(),
                        "sourceVersion", source.version(),
                        "failureMode", source.failureMode().name(),
                        "reasonCode", reasonCode));
    }

    private List<AgentMessage> transformContext(
            List<AgentMessage> messages,
            TurnId turnId,
            Instant deadline,
            LocalRunHandle handle) {
        List<AgentMessage> effective = List.copyOf(messages);
        for (ContextTransformer transformer : options.contextTransformers()) {
            int before = effective.size();
            try {
                effective = List.copyOf(BoundaryAwaiter.await(
                        transformer.transform(
                                effective,
                                new ContextTransformContext(
                                        handle.id(),
                                        turnId,
                                        deadline,
                                        () -> handle.cancellationRequested())),
                        deadline,
                        clock,
                        handle.cancellationSignal()));
            } catch (TimeoutException timeout) {
                throw new RunStop(
                        RunTermination.MODEL_FAILURE,
                        "context.transform-timeout",
                        "Context transformer timed out: " + transformer.id());
            } catch (AgentCancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                throw new RunStop(
                        RunTermination.MODEL_FAILURE,
                        "context.transform-failed",
                        "Context transformer failed: " + transformer.id()
                                + ": " + safeMessage(failure));
            }
            if (effective.isEmpty()) {
                throw new RunStop(
                        RunTermination.MODEL_FAILURE,
                        "context.empty",
                        "Context transformer produced an empty model context: "
                                + transformer.id());
            }
            handle.eventEmitter().emit(
                    AgentEventCodes.CONTEXT_TRANSFORMED,
                    turnId,
                    null,
                    Map.of(
                            "transformerId", transformer.id(),
                            "transformerVersion", transformer.version(),
                            "beforeMessages", Integer.toString(before),
                            "afterMessages", Integer.toString(effective.size())));
        }
        return effective;
    }

    private void emitModelStreamEvent(
            LocalRunHandle handle,
            TurnId turnId,
            ModelStreamEvent event,
            RunBudget budget,
            RunCounters counters) {
        if (counters.eventBudgetExceeded.get()) {
            return;
        }
        try {
            if (event instanceof ModelStreamEvent.OutputTextDelta delta) {
                if (counters.streamBudgetExceeded.get()) {
                    return;
                }
                if (!reserveStreamCharacters(
                        delta.text().length(), budget, counters)) {
                    return;
                }
                handle.eventEmitter().emit(
                        AgentEventCodes.MODEL_DELTA,
                        turnId,
                        null,
                        Map.of("text", delta.text()));
            } else if (event instanceof ModelStreamEvent.ToolCallDelta delta) {
                if (counters.streamBudgetExceeded.get()
                        || !reserveStreamCharacters(
                        delta.argumentsDelta().length(), budget, counters)) {
                    return;
                }
                handle.eventEmitter().emit(
                        AgentEventCodes.MODEL_TOOL_CALL_DELTA,
                        turnId,
                        null,
                        Map.of(
                                "index", Integer.toString(delta.index()),
                                "callId", delta.callId(),
                                "toolName", delta.toolName(),
                                "argumentsDelta", delta.argumentsDelta(),
                                "complete", Boolean.toString(delta.complete())));
            } else if (event instanceof ModelStreamEvent.ProviderEvent provider) {
                Map<String, String> attributes = new LinkedHashMap<>(
                        provider.attributes());
                attributes.put("providerCode", provider.code());
                handle.eventEmitter().emit(
                        AgentEventCodes.MODEL_PROVIDER_EVENT,
                        turnId,
                        null,
                        attributes);
            }
        } catch (RunStop eventBudgetExhausted) {
            // A provider callback must not be able to turn local replay
            // pressure into a provider failure or an unknown provider result.
            // The worker observes this flag at the authoritative response
            // boundary and emits the reserved terminal budget fact.
            counters.eventBudgetExceeded.set(true);
        }
    }

    private static boolean reserveStreamCharacters(
            int characters, RunBudget budget, RunCounters counters) {
        long streamed;
        try {
            streamed = counters.streamedOutputCharacters.updateAndGet(
                    current -> Math.addExact(current, characters));
        } catch (ArithmeticException overflow) {
            counters.streamBudgetExceeded.set(true);
            return false;
        }
        if (streamed > budget.maxOutputCharacters()) {
            counters.streamBudgetExceeded.set(true);
            return false;
        }
        return true;
    }

    private Optional<StructuredOutput> validateStructuredOutput(
            Agent agent,
            String output,
            TurnId turnId,
            LocalRunHandle handle) {
        Optional<JsonOutputSchema> contract = agent.outputSchema();
        if (contract.isEmpty()) {
            return Optional.empty();
        }
        JsonOutputSchema schema = contract.orElseThrow();
        OfflineJsonSchemaValidator.Validation validation =
                jsonSchemas.validateOutput(schema, output);
        if (!validation.valid()) {
            handle.eventEmitter().emit(
                    AgentEventCodes.MODEL_OUTPUT_INVALID,
                    turnId,
                    null,
                    Map.of(
                            "schemaName", schema.name(),
                            "reasonCode", "model.structured-output-invalid"));
            throw new RunStop(
                    RunTermination.MODEL_FAILURE,
                    "model.structured-output-invalid",
                    validation.explanation());
        }
        handle.eventEmitter().emit(
                AgentEventCodes.MODEL_OUTPUT_VALIDATED,
                turnId,
                null,
                Map.of("schemaName", schema.name()));
        return Optional.of(new StructuredOutput(schema.name(), output));
    }

    private ToolBatchExecution executeTools(
            Agent agent,
            AgentRequest request,
            TurnId turnId,
            List<ToolCall> calls,
            Instant runDeadline,
            RunCounters counters,
            LocalRunHandle handle) {
        try {
            reserveToolCalls(agent.budget(), calls.size(), counters);
        } catch (RuntimeException failure) {
            return completePreflightFailure(
                    calls, List.of(), failure, 0, turnId, handle);
        }
        List<PreparedTool> prepared = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            try {
                prepared.add(prepareTool(
                        agent,
                        turnId,
                        call,
                        handle));
            } catch (RuntimeException failure) {
                return completePreflightFailure(
                        calls, prepared, failure, prepared.size(),
                        turnId, handle);
            }
        }

        int firstWrite = -1;
        int writeCount = 0;
        for (int index = 0; index < prepared.size(); index++) {
            Tool tool = prepared.get(index).tool();
            if (tool != null
                    && tool.spec().effect().kind() == EffectKind.WRITE) {
                if (firstWrite < 0) {
                    firstWrite = index;
                }
                writeCount++;
            }
        }
        if ((long) counters.externalWrites + writeCount
                > agent.budget().maxExternalWrites()) {
            return completePreflightFailure(
                    calls,
                    prepared,
                    new RunStop(
                            RunTermination.BUDGET_EXHAUSTED,
                            "budget.external-writes",
                            "External write budget was exhausted"),
                    firstWrite,
                    turnId,
                    handle);
        }
        counters.externalWrites += writeCount;

        List<PolicyDecision> policies = new ArrayList<>(prepared.size());
        int firstApproval = -1;
        int approvalCount = 0;
        for (int index = 0; index < prepared.size(); index++) {
            PreparedTool tool = prepared.get(index);
            if (tool.tool() == null) {
                policies.add(null);
                continue;
            }
            PolicyDecision decision;
            try {
                decision = evaluatePolicy(
                        agent,
                        request,
                        turnId,
                        tool.call(),
                        tool.tool(),
                        runDeadline,
                        handle);
            } catch (RuntimeException failure) {
                return completePreflightFailure(
                        calls, prepared, failure, index, turnId, handle);
            }
            policies.add(decision);
            if (decision.outcome() == PolicyOutcome.DENY) {
                return completePreflightFailure(
                        calls,
                        prepared,
                        new RunStop(
                                RunTermination.POLICY_DENIED,
                                decision.reasonCode(),
                                decision.explanation()),
                        index,
                        turnId,
                        handle);
            }
            if (decision.outcome() == PolicyOutcome.REQUIRE_APPROVAL) {
                if (firstApproval < 0) {
                    firstApproval = index;
                }
                approvalCount++;
            }
        }
        if ((long) counters.approvalRequests + approvalCount
                > agent.budget().maxApprovalRequests()) {
            return completePreflightFailure(
                    calls,
                    prepared,
                    new RunStop(
                            RunTermination.BUDGET_EXHAUSTED,
                            "budget.approval-requests",
                            "Approval request budget was exhausted"),
                    firstApproval,
                    turnId,
                    handle);
        }
        for (int index = 0; index < policies.size(); index++) {
            PolicyDecision decision = policies.get(index);
            if (decision == null
                    || decision.outcome() != PolicyOutcome.REQUIRE_APPROVAL) {
                continue;
            }
            PreparedTool tool = prepared.get(index);
            counters.approvalRequests++;
            try {
                requireApproval(
                        turnId,
                        tool.call(),
                        tool.tool(),
                        decision,
                        runDeadline,
                        handle);
            } catch (RuntimeException failure) {
                return completePreflightFailure(
                        calls, prepared, failure, index, turnId, handle);
            }
        }

        List<ToolTaskResult> outcomes;
        RuntimeException batchFailure = null;
        if (canExecuteInParallel(prepared)) {
            CompletableFuture<Void> batchCancellation =
                    new CompletableFuture<>();
            CompletionStage<?> taskCancellation = CompletableFuture.anyOf(
                    handle.cancellationSignal().toCompletableFuture(),
                    batchCancellation);
            List<CompletableFuture<ToolTaskResult>> tasks =
                    new ArrayList<>(prepared.size());
            for (PreparedTool tool : prepared) {
                if (!toolTaskCapacity.tryAcquire()) {
                    batchFailure = new RunStop(
                            RunTermination.BUDGET_EXHAUSTED,
                            "tool.executor-saturated",
                            "Outstanding tool task capacity was exhausted");
                    break;
                }
                try {
                    CompletableFuture<ToolTaskResult> task =
                            CompletableFuture.supplyAsync(
                                    () -> executePreparedTask(
                                            request,
                                            turnId,
                                            tool,
                                            runDeadline,
                                            handle,
                                            taskCancellation),
                                    toolExecutor);
                    task.whenComplete((ignored, failure) ->
                            toolTaskCapacity.release());
                    tasks.add(task);
                } catch (RuntimeException dispatchFailure) {
                    toolTaskCapacity.release();
                    batchFailure = new RunStop(
                            dispatchFailure
                                    instanceof RejectedExecutionException
                                    ? RunTermination.BUDGET_EXHAUSTED
                                    : RunTermination.INTERNAL_FAILURE,
                            dispatchFailure
                                    instanceof RejectedExecutionException
                                    ? "tool.executor-saturated"
                                    : "tool.executor-failed",
                            safeMessage(dispatchFailure));
                    break;
                }
            }
            if (batchFailure != null) {
                cancelParallelTasks(batchCancellation, tasks);
            } else {
                try {
                    BoundaryAwaiter.await(
                            CompletableFuture.allOf(
                                    tasks.toArray(CompletableFuture[]::new)),
                            runDeadline,
                            clock,
                            handle.cancellationSignal());
                } catch (TimeoutException timeout) {
                    cancelParallelTasks(batchCancellation, tasks);
                    batchFailure = new RunStop(
                            RunTermination.BUDGET_EXHAUSTED,
                            "tool.batch-timeout",
                            "Parallel tool batch exceeded the run deadline");
                } catch (RuntimeException failure) {
                    cancelParallelTasks(batchCancellation, tasks);
                    batchFailure = failure;
                }
            }
            if (batchFailure == null) {
                outcomes = tasks.stream()
                        .map(CompletableFuture::join)
                        .toList();
            } else {
                RuntimeException failure = batchFailure;
                outcomes = new ArrayList<>(tasks.size());
                for (int index = 0; index < tasks.size(); index++) {
                    CompletableFuture<ToolTaskResult> task = tasks.get(index);
                    if (task.isDone() && !task.isCancelled()
                            && !task.isCompletedExceptionally()) {
                        outcomes.add(task.join());
                    } else {
                        outcomes.add(ToolTaskResult.failure(
                                prepared.get(index).call(), failure));
                    }
                }
            }
        } else {
            outcomes = new ArrayList<>(prepared.size());
            for (PreparedTool tool : prepared) {
                ToolTaskResult outcome = executePreparedTask(
                        request,
                        turnId,
                        tool,
                        runDeadline,
                        handle,
                        handle.cancellationSignal());
                outcomes.add(outcome);
                if (outcome.failure() != null
                        || isTerminalToolResult(outcome.result())) {
                    break;
                }
            }
        }
        return completeExecutionBatch(
                prepared, outcomes, batchFailure, turnId, handle);
    }

    private ToolBatchExecution completePreflightFailure(
            List<ToolCall> calls,
            List<PreparedTool> prepared,
            RuntimeException failure,
            int failedIndex,
            TurnId turnId,
            LocalRunHandle handle) {
        List<AgentMessage> messages = new ArrayList<>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            ToolResult result;
            boolean alreadyEmitted = false;
            if (index < prepared.size()
                    && prepared.get(index).immediateResult() != null) {
                result = prepared.get(index).immediateResult();
                alreadyEmitted = true;
            } else if (index == failedIndex) {
                result = failureResult(failure);
            } else {
                result = ToolResult.recoverableFailure(
                        "TOOL_BATCH_SKIPPED",
                        "Tool was not executed because batch preflight stopped");
            }
            if (!alreadyEmitted) {
                emitToolResultBestEffort(
                        handle, turnId, call, result);
            }
            messages.add(toolMessage(call, result));
        }
        return new ToolBatchExecution(messages, failure);
    }

    private ToolBatchExecution completeExecutionBatch(
            List<PreparedTool> prepared,
            List<ToolTaskResult> outcomes,
            RuntimeException batchFailure,
            TurnId turnId,
            LocalRunHandle handle) {
        List<AgentMessage> messages = new ArrayList<>(prepared.size());
        RuntimeException failure = batchFailure;
        for (int index = 0; index < prepared.size(); index++) {
            PreparedTool tool = prepared.get(index);
            ToolResult result;
            boolean alreadyEmitted;
            if (index < outcomes.size()) {
                ToolTaskResult outcome = outcomes.get(index);
                if (outcome.failure() == null) {
                    result = outcome.result();
                    alreadyEmitted = tool.immediateResult() != null
                            || tool.tool() != null;
                    failure = selectToolFailure(
                            failure, terminalToolFailure(result));
                } else {
                    result = failureResult(outcome.failure());
                    alreadyEmitted = false;
                    failure = selectToolFailure(
                            failure, outcome.failure());
                }
            } else {
                result = ToolResult.recoverableFailure(
                        "TOOL_BATCH_SKIPPED",
                        "Tool was not executed because an earlier tool ended the run");
                alreadyEmitted = false;
            }
            if (!alreadyEmitted) {
                emitToolResultBestEffort(
                        handle, turnId, tool.call(), result);
            }
            messages.add(toolMessage(tool.call(), result));
        }
        return new ToolBatchExecution(messages, failure);
    }

    private AgentMessage toolMessage(ToolCall call, ToolResult result) {
        Map<String, String> metadata = new LinkedHashMap<>(result.metadata());
        // Runtime-owned correlation and status facts are authoritative even
        // when a tool accidentally uses the same metadata keys.
        metadata.put("tool.name", call.toolName());
        metadata.put("tool.status", result.status().name());
        metadata.put("tool.error-code", result.errorCode());
        return result.structuredJson().isPresent()
                ? AgentMessage.toolStructured(
                        ids.newMessageId(),
                        call.id(),
                        result.content(),
                        result.structuredJson().orElseThrow(),
                        metadata)
                : AgentMessage.tool(
                        ids.newMessageId(),
                        call.id(),
                        result.content(),
                        metadata);
    }

    private static ToolResult failureResult(RuntimeException failure) {
        if (failure instanceof RunStop stopped) {
            return ToolResult.terminalFailure(
                    stopped.reasonCode(), safeMessage(stopped));
        }
        if (failure instanceof AgentCancellationException) {
            return ToolResult.recoverableFailure(
                    "TOOL_CANCELLED",
                    "Tool was not executed or did not complete because the run was cancelled");
        }
        return ToolResult.terminalFailure(
                "TOOL_BATCH_FAILURE", safeMessage(failure));
    }

    private void emitToolResultBestEffort(
            LocalRunHandle handle,
            TurnId turnId,
            ToolCall call,
            ToolResult result) {
        try {
            emitToolResult(handle, turnId, call, result);
        } catch (RunStop eventBudgetExhausted) {
            // The original classified boundary failure and structurally
            // complete transcript are more important than another event.
        }
    }

    private static RuntimeException selectToolFailure(
            RuntimeException current, RuntimeException candidate) {
        if (candidate == null) {
            return current;
        }
        if (isToolOutcomeUnknown(candidate)
                && !isToolOutcomeUnknown(current)) {
            return candidate;
        }
        return current == null ? candidate : current;
    }

    private static boolean isToolOutcomeUnknown(RuntimeException failure) {
        return failure instanceof RunStop stopped
                && stopped.termination() == RunTermination.TOOL_OUTCOME_UNKNOWN;
    }

    private PreparedTool prepareTool(
            Agent agent,
            TurnId turnId,
            ToolCall call,
            LocalRunHandle handle) {
        handle.eventEmitter().emit(
                AgentEventCodes.TOOL_PROPOSED,
                turnId,
                call.id(),
                Map.of("toolName", call.toolName()));

        Optional<Tool> found = agent.findTool(call.toolName());
        if (found.isEmpty()) {
            ToolResult missing = ToolResult.recoverableFailure(
                    "TOOL_NOT_FOUND",
                    "Tool '" + call.toolName() + "' is not available");
            emitToolResult(handle, turnId, call, missing);
            return PreparedTool.immediate(call, missing);
        }
        Tool tool = found.orElseThrow();

        OfflineJsonSchemaValidator.Validation validation =
                jsonSchemas.validateToolArguments(
                        tool.spec(), call.argumentsJson());
        if (!validation.valid()) {
            ToolResult invalid = ToolResult.recoverableFailure(
                    "TOOL_ARGUMENTS_INVALID", validation.explanation());
            emitToolResult(handle, turnId, call, invalid);
            return PreparedTool.immediate(call, invalid);
        }

        return PreparedTool.executable(call, tool);
    }

    private ToolBatchExecution rejectTruncatedToolCalls(
            Agent agent,
            TurnId turnId,
            List<ToolCall> calls,
            RunCounters counters,
            LocalRunHandle handle) {
        try {
            reserveToolCalls(agent.budget(), calls.size(), counters);
        } catch (RuntimeException failure) {
            return completePreflightFailure(
                    calls, List.of(), failure, 0, turnId, handle);
        }
        List<AgentMessage> results = new ArrayList<>(calls.size());
        RuntimeException failure = null;
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            ToolResult result;
            if (failure == null) {
                try {
                    handle.eventEmitter().emit(
                            AgentEventCodes.TOOL_PROPOSED,
                            turnId,
                            call.id(),
                            Map.of("toolName", call.toolName()));
                    result = ToolResult.recoverableFailure(
                            "TOOL_ARGUMENTS_TRUNCATED",
                            "Tool call was not executed because the provider response "
                                    + "ended at its output limit; issue a complete call");
                    emitToolResult(handle, turnId, call, result);
                } catch (RuntimeException stopped) {
                    failure = stopped;
                    result = failureResult(stopped);
                    emitToolResultBestEffort(
                            handle, turnId, call, result);
                }
            } else {
                result = ToolResult.recoverableFailure(
                        "TOOL_BATCH_SKIPPED",
                        "Tool was not executed because truncated-call rejection stopped");
                emitToolResultBestEffort(
                        handle, turnId, call, result);
            }
            results.add(toolMessage(call, result));
        }
        return new ToolBatchExecution(results, failure);
    }

    private static void reserveToolCalls(
            RunBudget budget, int batchSize, RunCounters counters) {
        long reserved = (long) counters.toolCalls + batchSize;
        if (reserved > budget.maxToolCalls()) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    "budget.tool-calls",
                    "Tool call budget was exhausted");
        }
        counters.toolCalls = (int) reserved;
    }

    private static void registerToolCall(
            ToolCall call, RunCounters counters) {
        if (!counters.toolCallIds.add(call.id())) {
            throw new RunStop(
                    RunTermination.MODEL_FAILURE,
                    "model.duplicate-tool-call-id",
                    "Provider reused tool call ID: " + call.id().value());
        }
    }

    private static void registerToolCalls(
            List<ToolCall> calls, RunCounters counters) {
        for (ToolCall call : calls) {
            registerToolCall(call, counters);
        }
    }

    private static void validateInitialTranscript(
            List<AgentMessage> messages, RunCounters counters) {
        TranscriptValidator.Identity identity;
        try {
            identity = TranscriptValidator.persisted(messages);
        } catch (IllegalArgumentException invalid) {
            throw invalidTranscript(safeMessage(invalid));
        }
        counters.messageIds.addAll(identity.messageIds());
        counters.toolCallIds.addAll(identity.toolCallIds());
    }

    private static RunStop invalidTranscript(String message) {
        return new RunStop(
                RunTermination.CONTEXT_FAILURE,
                "context.transcript-invalid",
                message);
    }

    private static void registerMessage(
            AgentMessage message,
            RunCounters counters,
            RunTermination termination,
            String reasonCode) {
        if (!counters.messageIds.add(message.id())) {
            throw new RunStop(
                    termination,
                    reasonCode,
                    "Message ID was reused in one run: "
                            + message.id().value());
        }
    }

    private static void registerMessages(
            List<AgentMessage> messages,
            RunCounters counters,
            RunTermination termination,
            String reasonCode) {
        for (AgentMessage message : messages) {
            registerMessage(
                    message, counters, termination, reasonCode);
        }
    }

    private static boolean isTruncatedFinishReason(String finishReason) {
        String normalized = finishReason
                .trim()
                .toLowerCase(java.util.Locale.ROOT)
                .replace('-', '_');
        return normalized.equals("length")
                || normalized.equals("max_tokens")
                || normalized.equals("max_output_tokens");
    }

    private boolean canExecuteInParallel(List<PreparedTool> prepared) {
        if (options.maxToolConcurrency() <= 1 || prepared.size() <= 1) {
            return false;
        }
        return prepared.stream()
                .filter(tool -> tool.tool() != null)
                .allMatch(tool ->
                        tool.tool().spec().effect().kind()
                                != EffectKind.WRITE
                                && tool.tool().spec().effect()
                                .concurrencyKeyField().isEmpty());
    }

    private ToolTaskResult executePreparedTask(
            AgentRequest request,
            TurnId turnId,
            PreparedTool prepared,
            Instant runDeadline,
            LocalRunHandle handle,
            CompletionStage<?> cancellationSignal) {
        boolean acquired = false;
        try {
            toolConcurrency.acquire();
            acquired = true;
            ToolResult result = executePreparedTool(
                    request,
                    turnId,
                    prepared,
                    runDeadline,
                    handle,
                    cancellationSignal);
            return ToolTaskResult.success(prepared.call(), result);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ToolTaskResult.failure(
                    prepared.call(),
                    new RunStop(
                            RunTermination.CANCELLED,
                            "tool.execution-interrupted",
                            "Tool execution was interrupted"));
        } catch (RuntimeException failure) {
            return ToolTaskResult.failure(prepared.call(), failure);
        } finally {
            if (acquired) {
                toolConcurrency.release();
            }
        }
    }

    private ToolResult executePreparedTool(
            AgentRequest request,
            TurnId turnId,
            PreparedTool prepared,
            Instant runDeadline,
            LocalRunHandle handle,
            CompletionStage<?> cancellationSignal) {
        if (prepared.immediateResult() != null) {
            return prepared.immediateResult();
        }
        ToolCall call = prepared.call();
        Tool tool = prepared.tool();

        checkCancelled(handle);
        if (cancellationSignal.toCompletableFuture().isDone()) {
            throw new AgentCancellationException(
                    "Tool batch was cancelled");
        }
        checkDeadline(runDeadline);
        handle.state(AgentRunState.RUNNING_TOOLS);
        handle.eventEmitter().emit(
                AgentEventCodes.TOOL_STARTED,
                turnId,
                call.id(),
                Map.of("toolName", call.toolName()));

        Instant toolDeadline = earlier(
                runDeadline,
                deadlineAfter(
                        clock.instant(), tool.spec().effect().timeout()));
        ToolResult result;
        try {
            ToolInvocation invocation = new ToolInvocation(
                    handle.id(), turnId, call.id(), call.toolName(),
                    call.argumentsJson(), request.metadata());
            ToolExecutionContext context = new ToolExecutionContext(
                    toolDeadline,
                    () -> handle.cancellationRequested()
                            || cancellationSignal.toCompletableFuture().isDone());
            result = Objects.requireNonNull(
                    BoundaryAwaiter.await(
                            tool.handler().execute(invocation, context),
                            toolDeadline,
                            clock,
                            cancellationSignal),
                    "Tool handler returned a null result");
        } catch (TimeoutException timeout) {
            result = tool.spec().effect().kind() == EffectKind.WRITE
                    ? ToolResult.unknown(
                    "TOOL_TIMEOUT_OUTCOME_UNKNOWN",
                    "Tool timed out; the external write outcome is unknown")
                    : ToolResult.recoverableFailure(
                    "TOOL_TIMEOUT", "Tool execution timed out");
        } catch (AgentCancellationException cancelled) {
            if (tool.spec().effect().kind() == EffectKind.WRITE) {
                result = ToolResult.unknown(
                        "TOOL_CANCELLED_OUTCOME_UNKNOWN",
                        "Tool was cancelled after dispatch; the external write outcome is unknown");
            } else {
                throw cancelled;
            }
        } catch (ToolExecutionException known) {
            result = switch (known.kind()) {
                case RETRYABLE -> ToolResult.recoverableFailure(
                        known.errorCode(), safeMessage(known));
                case TERMINAL -> ToolResult.terminalFailure(
                        known.errorCode(), safeMessage(known));
                case UNKNOWN -> ToolResult.unknown(
                        known.errorCode(), safeMessage(known));
            };
        } catch (RuntimeException unexpected) {
            result = tool.spec().effect().kind() == EffectKind.WRITE
                    ? ToolResult.unknown(
                    "TOOL_UNEXPECTED_OUTCOME_UNKNOWN",
                    "Unexpected tool failure; external outcome is unknown")
                    : ToolResult.terminalFailure(
                    "TOOL_UNEXPECTED_FAILURE", safeMessage(unexpected));
        }

        if (result.status() == ToolResult.Status.SUCCESS) {
            OfflineJsonSchemaValidator.Validation outputValidation =
                    jsonSchemas.validateToolResult(
                            tool.spec(), result.structuredJson());
            if (!outputValidation.valid()) {
                result = new ToolResult(
                        ToolResult.Status.TERMINAL_FAILURE,
                        outputValidation.explanation(),
                        result.structuredJson().isEmpty()
                                ? "TOOL_OUTPUT_MISSING"
                                : "TOOL_OUTPUT_INVALID",
                        Map.of("tool.handler-status", "SUCCESS"));
            }
        }

        emitToolResult(handle, turnId, call, result);
        return result;
    }

    private static boolean isTerminalToolResult(ToolResult result) {
        return result != null
                && (result.status() == ToolResult.Status.TERMINAL_FAILURE
                || result.status() == ToolResult.Status.UNKNOWN);
    }

    private static RunStop terminalToolFailure(ToolResult result) {
        return switch (result.status()) {
            case TERMINAL_FAILURE -> new RunStop(
                    RunTermination.TOOL_FAILURE,
                    result.errorCode(),
                    result.content());
            case UNKNOWN -> new RunStop(
                    RunTermination.TOOL_OUTCOME_UNKNOWN,
                    result.errorCode(),
                    result.content());
            case SUCCESS, RECOVERABLE_FAILURE -> null;
        };
    }

    private void cancelParallelTasks(
            CompletableFuture<Void> batchCancellation,
            List<CompletableFuture<ToolTaskResult>> tasks) {
        batchCancellation.complete(null);
        CompletableFuture<Void> cleanup = CompletableFuture.allOf(
                tasks.toArray(CompletableFuture[]::new));
        try {
            cleanup.get(100, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException
                 | TimeoutException ignored) {
            // Cooperative handlers normally settle immediately. A handler
            // blocking synchronously cannot be made safe by CompletableFuture;
            // unfinished wrapper tasks are cancelled best-effort below.
        } finally {
            tasks.forEach(task -> {
                if (!task.isDone()) {
                    task.cancel(true);
                }
            });
        }
    }

    private PolicyDecision evaluatePolicy(
            Agent agent,
            AgentRequest request,
            TurnId turnId,
            ToolCall call,
            Tool tool,
            Instant deadline,
            LocalRunHandle handle) {
        Set<String> missing = missingCapabilities(tool);
        try {
            PolicyDecision decision = missing.isEmpty()
                    ? BoundaryAwaiter.await(
                    options.toolPolicy().evaluate(new ToolPolicyContext(
                                    agent.id(),
                                    agent.version(),
                                    handle.id(),
                                    turnId,
                                    call,
                                    tool.spec(),
                                    options.grantedCapabilities(),
                                    request.metadata())),
                            deadline,
                            clock,
                            handle.cancellationSignal())
                    : PolicyDecision.deny(
                    "capability.missing",
                    "Missing required capabilities: "
                            + String.join(",", missing));
            if (decision == null) {
                throw new RunStop(
                        RunTermination.POLICY_DENIED,
                        "policy.invalid-decision",
                        "Tool policy returned no decision");
            }
            if (decision.outcome() == PolicyOutcome.ALLOW
                    && tool.spec().effect().approvalPolicy().isPresent()) {
                decision = PolicyDecision.requireApproval(
                        "tool.declared-approval",
                        "The tool declares an approval policy",
                        tool.spec().effect().approvalPolicy().orElseThrow());
            }
            handle.eventEmitter().emit(
                    AgentEventCodes.POLICY_EVALUATED,
                    turnId,
                    call.id(),
                    Map.of(
                            "outcome", decision.outcome().name(),
                            "reasonCode", decision.reasonCode(),
                            "missingCapabilities", String.join(",", missing)));
            return decision;
        } catch (TimeoutException timeout) {
            throw new RunStop(
                    RunTermination.POLICY_DENIED,
                    "policy.timeout",
                    "Tool policy evaluation timed out");
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RunStop known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new RunStop(
                    RunTermination.POLICY_DENIED,
                    "policy.failed",
                    "Tool policy evaluation failed: " + safeMessage(failure));
        }
    }

    private Set<String> missingCapabilities(Tool tool) {
        Set<String> missing = new java.util.TreeSet<>(
                tool.spec().requiredCapabilities());
        missing.removeAll(options.grantedCapabilities());
        return Set.copyOf(missing);
    }

    private void requireApproval(
            TurnId turnId,
            ToolCall call,
            Tool tool,
            PolicyDecision policy,
            Instant deadline,
            LocalRunHandle handle) {
        handle.state(AgentRunState.WAITING_APPROVAL);
        String approvalId = ids.newApprovalId();
        ApprovalRequest approval = new ApprovalRequest(
                approvalId,
                handle.id(),
                turnId,
                call,
                tool.spec(),
                policy.approvalPolicy().orElseThrow(),
                deadline);
        handle.eventEmitter().emit(
                AgentEventCodes.APPROVAL_REQUESTED,
                turnId,
                call.id(),
                Map.of(
                        "approvalId", approvalId,
                        "policy", approval.policy(),
                        "expiresAt", approval.expiresAt().toString()));
        ApprovalDecision decision;
        try {
            decision = BoundaryAwaiter.await(
                    options.approvalProvider().request(approval),
                    deadline,
                    clock,
                    handle.cancellationSignal());
            if (decision == null) {
                throw new RunStop(
                        RunTermination.POLICY_DENIED,
                        "approval.invalid-decision",
                        "Approval provider returned no decision");
            }
        } catch (TimeoutException timeout) {
            throw new RunStop(
                    RunTermination.POLICY_DENIED,
                    "approval.expired",
                    "Approval did not arrive before the run deadline");
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RunStop known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new RunStop(
                    RunTermination.POLICY_DENIED,
                    "approval.failed",
                    "Approval provider failed: " + safeMessage(failure));
        }
        ApprovalDecision.Outcome outcome =
                !clock.instant().isBefore(deadline)
                        || !decision.decidedAt().isBefore(deadline)
                        ? ApprovalDecision.Outcome.EXPIRED
                        : decision.outcome();
        handle.eventEmitter().emit(
                AgentEventCodes.APPROVAL_RESOLVED,
                turnId,
                call.id(),
                Map.of(
                        "approvalId", approvalId,
                        "outcome", outcome.name(),
                        "actor", decision.actor()));
        if (outcome != ApprovalDecision.Outcome.APPROVED) {
            throw new RunStop(
                    RunTermination.POLICY_DENIED,
                    "approval." + outcome.name().toLowerCase(java.util.Locale.ROOT),
                    decision.reason());
        }
    }

    private void emitToolResult(
            LocalRunHandle handle,
            TurnId turnId,
            ToolCall call,
            ToolResult result) {
        com.alibaba.compileflow.agent.api.event.EventCode code =
                isRejectedToolResult(result)
                        ? AgentEventCodes.TOOL_RESULT_REJECTED
                        : switch (result.status()) {
                            case SUCCESS -> AgentEventCodes.TOOL_COMMITTED;
                            case RECOVERABLE_FAILURE, TERMINAL_FAILURE ->
                                    AgentEventCodes.TOOL_FAILED;
                            case UNKNOWN ->
                                    AgentEventCodes.TOOL_OUTCOME_UNKNOWN;
                        };
        try {
            handle.eventEmitter().emit(
                    code,
                    turnId,
                    call.id(),
                    Map.of(
                            "toolName", call.toolName(),
                            "status", result.status().name(),
                            "errorCode", result.errorCode(),
                            "handlerStatus", result.metadata().getOrDefault(
                                    "tool.handler-status",
                                    result.status().name())));
        } catch (RunStop eventBudgetExhausted) {
            if (result.status() != ToolResult.Status.UNKNOWN) {
                throw eventBudgetExhausted;
            }
            // An uncertain external effect is more safety-critical than an
            // exhausted observability budget. The terminal event is reserved
            // and will still expose TOOL_OUTCOME_UNKNOWN plus its reason.
        }
    }

    private static boolean isRejectedToolResult(ToolResult result) {
        return result.metadata().getOrDefault(
                        "tool.handler-status", "")
                .equals("SUCCESS")
                && (result.errorCode().equals("TOOL_OUTPUT_MISSING")
                || result.errorCode().equals("TOOL_OUTPUT_INVALID"));
    }

    private void checkCancelled(LocalRunHandle handle) {
        if (handle.cancellationRequested()) {
            throw new AgentCancellationException(handle.abortReason());
        }
    }

    private void checkDeadline(Instant deadline) {
        if (!clock.instant().isBefore(deadline)) {
            throw new RunStop(
                    RunTermination.BUDGET_EXHAUSTED,
                    "budget.duration",
                    "Run duration budget was exhausted");
        }
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private static Instant deadlineAfter(
            Instant startedAt, Duration duration) {
        try {
            return startedAt.plus(duration);
        } catch (java.time.DateTimeException overflow) {
            return Instant.MAX;
        }
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.length() <= 2_048
                ? message
                : message.substring(0, 2_048);
    }

    @Override
    public void close() {
        List<LocalRunHandle> runs;
        synchronized (lifecycleLock) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            runs = List.copyOf(activeRuns);
        }
        runs.forEach(handle -> handle.abort("Agent runner was closed"));
        if (runs.isEmpty()) {
            shutdownOwnedExecutors();
            return;
        }
        AtomicInteger remaining = new AtomicInteger(runs.size());
        runs.forEach(handle -> handle.result().whenComplete(
                (ignored, failure) -> {
                    if (remaining.decrementAndGet() == 0) {
                        shutdownOwnedExecutors();
                    }
                }));
    }

    private void shutdownOwnedExecutors() {
        if (ownedToolExecutor != null) {
            ownedToolExecutor.shutdown();
        }
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }

    private static final class RunCounters {
        private int toolCalls;
        private int externalWrites;
        private int approvalRequests;
        private final AtomicLong streamedOutputCharacters = new AtomicLong();
        private final AtomicBoolean streamBudgetExceeded = new AtomicBoolean();
        private final AtomicBoolean eventBudgetExceeded = new AtomicBoolean();
        private final Set<MessageId> messageIds = new java.util.HashSet<>();
        private final Set<ToolCallId> toolCallIds =
                new java.util.HashSet<>();
        private long outputCharacters;
    }

    private record PreparedTool(
            ToolCall call,
            Tool tool,
            ToolResult immediateResult) {

        private static PreparedTool executable(
                ToolCall call, Tool tool) {
            return new PreparedTool(
                    Objects.requireNonNull(call, "call"),
                    Objects.requireNonNull(tool, "tool"),
                    null);
        }

        private static PreparedTool immediate(
                ToolCall call, ToolResult result) {
            return new PreparedTool(
                    Objects.requireNonNull(call, "call"),
                    null,
                    Objects.requireNonNull(result, "result"));
        }
    }

    private record ToolTaskResult(
            ToolCall call,
            ToolResult result,
            RuntimeException failure) {

        private static ToolTaskResult success(
                ToolCall call, ToolResult result) {
            return new ToolTaskResult(
                    Objects.requireNonNull(call, "call"),
                    Objects.requireNonNull(result, "result"),
                    null);
        }

        private static ToolTaskResult failure(
                ToolCall call, RuntimeException failure) {
            return new ToolTaskResult(
                    Objects.requireNonNull(call, "call"),
                    null,
                    Objects.requireNonNull(failure, "failure"));
        }
    }

    private record ToolBatchExecution(
            List<AgentMessage> messages,
            RuntimeException failure) {

        private ToolBatchExecution {
            messages = List.copyOf(messages);
        }

    }

}
