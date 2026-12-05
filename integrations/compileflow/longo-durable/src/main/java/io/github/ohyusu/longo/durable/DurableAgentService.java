package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalRequest;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.admission.DurableQuestionRequest;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.runtime.DurableAgentRun;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.context.DurableContextContinuation;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.context.DurableContextFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunFailure;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunResult;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.engine.ProcessDefinition;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Product facade over one stable Process protocol and historical deployment source.
 */
public final class DurableAgentService {
    private final DurableProcessEngine processes;
    private final DurableAgentDeploymentSource deployments;
    private final Clock clock;
    private final DurableAgentProcessActions actions;
    private final EvidenceDocuments documents;
    private final Optional<String> applicationArtifactDigest;

    /**
     * Creates the run-time facade without retaining Process admin authority.
     *
     * @param processes Durable Process mutation and query service
     * @param deployments historical semantic deployment resolver
     * @param evidence borrowed immutable frame and observation store
     */
    public DurableAgentService(DurableProcessEngine processes, DurableAgentDeploymentSource deployments,
            DurableEvidenceStore evidence) {
        this(processes, deployments, evidence, Clock.systemUTC());
    }

    /**
     * Creates the facade with an explicit clock for deterministic Host assembly.
     *
     * @param processes Durable Process mutation and query service
     * @param deployments historical semantic deployment resolver
     * @param evidence borrowed immutable frame and observation store
     * @param clock authoritative start/deadline clock
     */
    public DurableAgentService(DurableProcessEngine processes, DurableAgentDeploymentSource deployments,
            DurableEvidenceStore evidence, Clock clock) {
        this(processes, deployments, evidence, clock, Optional.empty());
    }

    /**
     * Creates a facade whose prepared starts are pinned to a Host-resolved
     * application artifact identity, including the Agent adapter/runtime.
     *
     * @param processes authoritative Process service
     * @param deployments historical capability resolver
     * @param evidence immutable observation store
     * @param clock authoritative preparation clock
     * @param applicationArtifactDigest immutable deployment artifact SHA-256, not a mutable version alias
     */
    public DurableAgentService(DurableProcessEngine processes, DurableAgentDeploymentSource deployments,
            DurableEvidenceStore evidence, Clock clock, String applicationArtifactDigest) {
        this(processes, deployments, evidence, clock, Optional.of(EvidenceDigests.require(applicationArtifactDigest)));
    }

    private DurableAgentService(DurableProcessEngine processes, DurableAgentDeploymentSource deployments,
            DurableEvidenceStore evidence, Clock clock, Optional<String> applicationArtifactDigest) {
        this.processes = Objects.requireNonNull(processes, "processes");
        this.deployments = Objects.requireNonNull(deployments, "deployments");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.actions = new DurableAgentProcessActions(deployments, evidence, clock);
        this.documents = new EvidenceDocuments(evidence);
        this.applicationArtifactDigest = applicationArtifactDigest;
    }

    /**
     * Freezes the exact initial input without creating or dispatching a Process.
     *
     * @param runId caller-owned occurrence identity
     * @param deployment exact capability deployment
     * @param request resolved immutable request
     * @return admission value the Host must persist before starting
     */
    public DurableAgentPreparedStart prepare(RunId runId, DurableAgentDeployment deployment, AgentRequest request) {
        return prepare(runId, deployment, request, clock.instant());
    }

    /**
     * Freezes a start using an already retained Host budget origin.
     *
     * @param runId caller-owned occurrence identity
     * @param deployment exact capability deployment
     * @param request resolved immutable request
     * @param acceptedAt first accepted budget origin; retries must not replace it
     * @return immutable admission value and initial evidence retention root
     */
    public DurableAgentPreparedStart prepare(RunId runId, DurableAgentDeployment deployment, AgentRequest request,
            Instant acceptedAt) {
        return prepareFrame(runId, deployment, request, acceptedAt, null);
    }

    /**
     * Freezes caller-selected Session history in this invocation's evidence. The deployment
     * remains a reusable capability binding and gains no Session projection writer.
     *
     * @param runId caller-retained UUID occurrence identity
     * @param deployment exact capability deployment without a Session projection binding
     * @param request new invocation messages, metadata and limits
     * @param acceptedAt original retained budget origin; retries must not advance it
     * @param history caller-selected committed history prefix frozen for this invocation
     * @return immutable admission facts and initial evidence, without creating a Process
     * @throws IllegalStateException if this facade has no pinned application artifact
     */
    public DurableAgentPreparedStart prepare(RunId runId, DurableAgentDeployment deployment, AgentRequest request,
            Instant acceptedAt, DurableAgentInvocationHistory history) {
        return prepareFrame(runId, deployment, request, acceptedAt, Objects.requireNonNull(history, "history"));
    }

    /**
     * Prepares exact Session admission facts without synthesizing a lifetime deadline.
     * @param runId stable Run identity
     * @param deployment exact historical deployment
     * @param request original input and limits
     * @param acceptedAt original database admission instant
     * @param deadline explicit absolute deadline, or null
     * @param history selected committed prefix
     * @return retained initial evidence and native admission facts
     */
    public DurableAgentPreparedStart prepareSession(RunId runId, DurableAgentDeployment deployment, AgentRequest request,
            Instant acceptedAt, Instant deadline, DurableAgentInvocationHistory history) {
        String artifact = requireApplicationArtifact();
        new ProcessRunId(Objects.requireNonNull(runId, "runId").value());
        DurableAgentBindingIdentity binding = DurableAgentBindingIdentity.create(deployment);
        requireResolvable(binding);
        DurableAgentFrame frame =
                DurableAgentProcess.initialSessionFrame(deployment, request, runId, acceptedAt, deadline, history);
        return new DurableAgentPreparedStart(runId, acceptedAt, deadline, binding.digest(), artifact,
                definitionDigest(bundledDefinition()), actions.initial(frame));
    }

    /**
     * Prepares enabled Context and Child branches in the original Session Run without starting it.
     * The Host retains one foreground and each enabled controller's initial evidence root.
     * With neither controller enabled, callers use the plain Session preparation.
     * The controller deadline is conservatively rounded down to whole milliseconds and cannot
     * extend the original absolute deadline or request duration.
     * @hidden
     */
    public DurableAgentManagedPreparedStart prepareSessionManaged(RunId runId, DurableAgentDeployment deployment,
            AgentRequest request, Instant acceptedAt, Instant deadline, DurableAgentInvocationHistory history,
            Instant controllerDeadline, boolean enableContext, boolean enableChild) {
        if (!enableContext && !enableChild)
            throw new IllegalArgumentException("Managed preparation requires an enabled controller");
        DurableAgentManagedPreparedStart.requireDeadline(acceptedAt, deadline, controllerDeadline);
        controllerDeadline = controllerDeadline.truncatedTo(ChronoUnit.MILLIS);
        DurableAgentManagedPreparedStart.requireDeadline(acceptedAt, deadline, controllerDeadline);
        if (controllerDeadline.isAfter(acceptedAt.plus(request.limits().maxDuration())))
            throw new IllegalArgumentException("Managed branches cannot extend the original Run budget");
        var original = prepareSession(runId, deployment, request, acceptedAt, deadline, history);
        var foreground = new DurableAgentPreparedStart(original.runId(), original.acceptedAt(), original.deadline(),
                original.bindingDigest(), original.applicationArtifactDigest(), bundledManagedProcessDefinitionDigest(),
                original.continuation());
        Optional<DurableContextContinuation> context = Optional.empty();
        if (enableContext) {
            var origin = new Origin(1, runId.value(), foreground.continuation().frameRef(), controllerDeadline);
            context = Optional.of(new DurableContextContinuation(runId.value(),
                    documents.save(DurableContextFrame.loading(origin)), "LOAD", null));
        }
        Optional<io.github.ohyusu.longo.durable.child.DurableChildContinuation> child = Optional.empty();
        if (enableChild) {
            var origin = new io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.Origin(
                    1, runId.value(), foreground.continuation().frameRef(), controllerDeadline);
            child = Optional.of(new io.github.ohyusu.longo.durable.child.DurableChildContinuation(runId.value(),
                    documents.save(io.github.ohyusu.longo.durable.child.DurableChildFrame.loading(origin)), "LOAD", null));
        }
        return new DurableAgentManagedPreparedStart(1, foreground, controllerDeadline, context, child);
    }

    private DurableAgentPreparedStart prepareFrame(RunId runId, DurableAgentDeployment deployment, AgentRequest request,
            Instant acceptedAt, DurableAgentInvocationHistory history) {
        String artifact = requireApplicationArtifact();
        new ProcessRunId(Objects.requireNonNull(runId, "runId").value());
        DurableAgentBindingIdentity binding = DurableAgentBindingIdentity.create(deployment);
        requireResolvable(binding);
        ProcessDefinition.Inline definition = bundledDefinition();
        DurableAgentFrame frame = history == null
                ? DurableAgentProcess.initialFrame(deployment, request, runId, acceptedAt)
                : DurableAgentProcess.initialFrame(deployment, request, runId, acceptedAt, history);
        return new DurableAgentPreparedStart(runId, acceptedAt, Instant.parse(frame.deadline()), binding.digest(),
                artifact, definitionDigest(definition), actions.initial(frame));
    }

    /**
     * Starts exactly the retained input, preserving its deadline and binding.
     *
     * <p>Ordinary CF creation replays the original Run for the same retained
     * input while its creation evidence is retained. A changed intent, or a Run
     * admitted without ordinary creation evidence, remains a conflict. This does
     * not interpret NotFound as proof of non-creation. A Host may retry an
     * ambiguous start only while its admission record proves that the same storage
     * generation retains all possibly created Runs. Missing historical artifacts
     * or evidence block execution before Process creation.</p>
     *
     * @param prepared previously retained admission value
     * @return authoritative committed Run view
     */
    public DurableAgentRun start(DurableAgentPreparedStart prepared) {
        NativeStart nativeStart = prepareNative(prepared);
        ProcessRun started = processes.start(nativeStart.runId(), nativeStart.definition(), nativeStart.input());
        return new DurableAgentRun(prepared.runId(), started);
    }

    /**
     * Validates the retained Agent start and returns the exact native Process input.
     * This value creates no Process and owns no transaction or engine lifecycle.
     *
     * @param prepared retained admission facts whose original artifacts and initial frame must still resolve
     * @return the exact Run identity, bundled definition and continuation for the chosen native admission path
     * @throws IllegalStateException if the facade lacks or differs from the required application or Process artifact
     * @throws IllegalArgumentException if the original deployment cannot resolve exactly or the initial frame differs from the retained preparation
     */
    public NativeStart prepareNative(DurableAgentPreparedStart prepared) {
        validatePrepared(prepared);
        return new NativeStart(new ProcessRunId(prepared.runId().value()), bundledDefinition(),
                Map.of("continuation", prepared.continuation()));
    }

    /**
     * Immutable, JDBC-independent input for an explicitly chosen Process admission path.
     */
    public record NativeStart(ProcessRunId runId, ProcessDefinition definition, Map<String, Object> input) {
        /**
         * Retains native admission inputs and copies the top-level argument map.
         *
         * @param runId exact Process Run identity to admit
         * @param definition Process definition submitted with this Run
         * @param input serializer-safe Process arguments; callers supply immutable argument values
         * @throws NullPointerException if a required argument or map entry is null
         */
        public NativeStart {
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(definition, "definition");
            input = Map.copyOf(Objects.requireNonNull(input, "input"));
        }
    }

    private void validatePrepared(DurableAgentPreparedStart prepared) {
        validatePrepared(prepared, bundledDefinition());
    }

    private DurableAgentFrame validatePrepared(DurableAgentPreparedStart prepared, ProcessDefinition.Inline definition) {
        DurableAgentPreparedStart exact = Objects.requireNonNull(prepared, "prepared");
        if (!requireApplicationArtifact().equals(exact.applicationArtifactDigest())
                || !definitionDigest(definition).equals(exact.processDefinitionDigest())) {
            throw new IllegalStateException("Prepared start requires its original application and Process artifacts");
        }
        DurableAgentFrame frame = actions.frame(exact.continuation());
        DurableAgentDeployment deployment = requireResolvable(exact.bindingDigest());
        RunLimits limits = AgentRunLimitsCodec.decode(frame.runLimits());
        AgentLoopState state = DurableAgentStateCodec.decode(frame.agentState(), limits);
        int initialInput = 1
                + (frame.invocationHistory() == null
                ? deployment.session().map(session -> session.priorMessages().size()).orElse(0)
                : frame.invocationHistory().initialHistoryMessageCount());
        if (state.messages().size() <= initialInput) {
            throw new IllegalArgumentException("Prepared start contains no initial user input");
        }
        AgentRequest request = new AgentRequest(state.messages().subList(initialInput, state.messages().size()),
                frame.requestContext(), limits);
        DurableAgentFrame expected;
        if (frame.invocationHistory() == null) {
            expected = DurableAgentProcess.initialFrame(deployment, request, exact.runId(), exact.acceptedAt());
        } else {
            var descriptor = frame.invocationHistory();
            var history = new DurableAgentInvocationHistory(SessionId.of(descriptor.sessionId()),
                    descriptor.snapshotHead(), state.messages().subList(1, initialInput));
            expected = frame.acceptedAt() != null
                    ? DurableAgentProcess.initialSessionFrame(deployment, request, exact.runId(), exact.acceptedAt(),
                            exact.deadline(), history)
                    : DurableAgentProcess.initialFrame(deployment, request, exact.runId(), exact.acceptedAt(), history);
        }
        if (!Objects.equals(frame.deadline() == null ? null : Instant.parse(frame.deadline()), exact.deadline())
                || !actions.initial(expected).equals(exact.continuation())) {
            throw new IllegalArgumentException("Prepared start does not contain the exact initial Agent state");
        }
        return frame;
    }

    private String requireApplicationArtifact() {
        return applicationArtifactDigest.orElseThrow(() -> new IllegalStateException(
                "Prepared starts require a Host-resolved application artifact digest"));
    }

    private static ProcessDefinition.Inline bundledDefinition() {
        return bundledDefinition(DurableAgentProcess.DEFINITION);
    }

    private static ProcessDefinition.Inline bundledDefinition(ProcessDefinition.Classpath definition) {
        try (InputStream source = DurableAgentProcess.class
            .getClassLoader()
            .getResourceAsStream(definition.resourcePath())) {
            if (source == null) {
                throw new IllegalStateException("Bundled Durable Agent Process is unavailable");
            }
            return ProcessDefinition.inline(definition.modelType(),
                    definition.code(), new String(source.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalStateException("Bundled Durable Agent Process cannot be read", failure);
        }
    }

    /** Validates every initial branch against its original retained frame before native admission. @hidden */
    public NativeStart prepareNative(DurableAgentManagedPreparedStart prepared) {
        var exact = Objects.requireNonNull(prepared);
        var definition = bundledDefinition(io.github.ohyusu.longo.durable.runtime.DurableManagedProcess.DEFINITION);
        var foreground = validatePrepared(exact.foreground(), definition);
        if (foreground.acceptedAt() == null || foreground.invocationHistory() == null)
            throw new IllegalArgumentException("Managed preparation requires an original Session frame");
        if (exact.controllerDeadline().isAfter(exact.foreground().acceptedAt()
                .plus(AgentRunLimitsCodec.decode(foreground.runLimits()).maxDuration())))
            throw new IllegalArgumentException("Managed branches cannot extend the original Run budget");
        exact.child().ifPresent(value -> {
            if (!documents.read(value.frameRef(), io.github.ohyusu.longo.durable.child.DurableChildFrame.class)
                    .equals(io.github.ohyusu.longo.durable.child.DurableChildFrame.loading(exact.childOrigin())))
                throw new IllegalArgumentException("Managed Child initial frame differs from its original origin");
        });
        exact.context().ifPresent(value -> {
            if (!documents.read(value.frameRef(), DurableContextFrame.class)
                    .equals(DurableContextFrame.loading(exact.contextOrigin())))
                throw new IllegalArgumentException("Managed Context initial frame differs from its original origin");
        });
        return new NativeStart(new ProcessRunId(exact.foreground().runId().value()), definition,
                io.github.ohyusu.longo.durable.runtime.DurableManagedProcess.input(exact.foreground().continuation(),
                        exact.controllerDeadline(), exact.context(), exact.child()));
    }

    /**
     * Exact bundled source used by both admission and registered execution requirements.
     *
     * @return SHA-256 of the bundled Process source encoded as UTF-8
     * @hidden
     */
    public static String bundledProcessDefinitionDigest() {
        return definitionDigest(bundledDefinition());
    }

    /** Exact fixed Managed graph identity; this value grants no execution capability. @hidden */
    public static String bundledManagedProcessDefinitionDigest() {
        return definitionDigest(bundledDefinition(io.github.ohyusu.longo.durable.runtime.DurableManagedProcess.DEFINITION));
    }

    private static String definitionDigest(ProcessDefinition.Inline definition) {
        return EvidenceDigests.sha256(definition.content().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Allocates one identity and starts the bundled Durable Agent Process.
     *
     * <p>Callers that must recover an ambiguous Start response should allocate
     * and retain a canonical UUID first, then use
     * {@link #start(RunId, DurableAgentDeployment, AgentRequest)}.</p>
     *
     * @param deployment exact semantic capability deployment
     * @param request immutable invocation facts and limits
     * @return authoritative committed run view
     */
    public DurableAgentRun start(DurableAgentDeployment deployment, AgentRequest request) {
        ProcessRunId processRunId = ProcessRunId.random();
        return start(RunId.of(processRunId.value()), deployment, request);
    }

    /**
     * Starts a caller-identified run so an ambiguous response is recoverable.
     *
     * <p>Use {@link #prepare(RunId, DurableAgentDeployment, AgentRequest)} when
     * recovering the interval between Product admission and Process creation.
     * This convenience method chooses a fresh budget origin on each call.
     * A missing Run after retention must never be restarted automatically.</p>
     *
     * @param runId caller-retained UUID identity and recovery handle
     * @param deployment exact semantic capability deployment
     * @param request immutable invocation facts and limits
     * @return authoritative committed run view
     */
    public DurableAgentRun start(RunId runId, DurableAgentDeployment deployment, AgentRequest request) {
        RunId identity = Objects.requireNonNull(runId, "runId");
        ProcessRunId processRunId = new ProcessRunId(identity.value());
        DurableAgentBindingIdentity bindingIdentity = DurableAgentBindingIdentity.create(deployment);
        requireResolvable(bindingIdentity);
        Map<String, Object> input = Map.of("continuation",
                actions.initial(DurableAgentProcess.initialFrame(deployment, request, identity, clock.instant())));
        // Definition admission and Run creation are one mutation, so the caller-owned Run ID is
        // sufficient to resolve an ambiguous Start response.
        ProcessRun started = processes.start(processRunId, DurableAgentProcess.DEFINITION, input);
        return new DurableAgentRun(identity, started);
    }

    /**
     * Gets the sanitized authoritative Process projection.
     *
     * @param runId exact run identity
     * @return the run when present
     */
    public Optional<DurableAgentRun> getRun(RunId runId) {
        RunId identity = Objects.requireNonNull(runId, "runId");
        return processes
            .getRun(new ProcessRunId(identity.value()))
            .map(view -> new DurableAgentRun(identity, view));
    }

    /**
     * Requests cooperative Process cancellation.
     *
     * @param runId exact run identity
     * @return authoritative committed run view
     */
    public DurableAgentRun cancel(RunId runId) {
        RunId identity = Objects.requireNonNull(runId, "runId");
        return new DurableAgentRun(identity, processes.cancel(new ProcessRunId(identity.value())));
    }

    /**
     * Completes the exact active Tool-approval Wait with an authenticated Host decision.
     *
     * <p>The one-shot Wait token is the authority binding this decision to a
     * suspended Tool call. The Agent adapter does not infer approval from Run
     * identity, Tool name, or mutable policy state.</p>
     *
     * @param waitToken exact one-shot Wait capability delivered through the Durable outbox
     * @param decision authenticated bounded approval decision
     * @return authoritative committed run view
     */
    public DurableAgentRun completeApproval(WaitToken waitToken, DurableToolApprovalDecision decision) {
        ProcessRun completed = processes.completeWait(Objects.requireNonNull(waitToken, "waitToken"),
                Objects.requireNonNull(decision, "decision").processVariables());
        return new DurableAgentRun(RunId.of(completed.runId().value()), completed);
    }

    /**
     * Completes an approval only for the exact Run already authorized by the Host.
     *
     * @param runId exact Run whose access the Host has authorized
     * @param waitToken one-shot capability for that Run's active approval Wait
     * @param decision authenticated bounded Host decision for the frozen Tool call
     * @return the committed Process view after Wait resolution, without implying Tool or Run completion
     */
    public DurableAgentRun completeApproval(RunId runId, WaitToken waitToken, DurableToolApprovalDecision decision) {
        ProcessRun completed = processes.completeWait(new ProcessRunId(Objects.requireNonNull(runId, "runId").value()),
                Objects.requireNonNull(waitToken, "waitToken"),
                Objects.requireNonNull(decision, "decision").processVariables());
        return new DurableAgentRun(runId, completed);
    }

    /**
     * Reads a frozen question body after the Host authorizes access to this exact Run.
     *
     * @param runId exact Run whose access the Host has authorized
     * @param requestRef content digest of the immutable question evidence
     * @param deadline original effective question Wait deadline
     * @return the question matching the retained body, Run and deadline, without a Wait capability
     * @throws IllegalArgumentException if the Run, body or deadline differs from the retained question
     */
    public DurableQuestionRequest questionRequest(RunId runId, String requestRef, Instant deadline) {
        return actions.questionRequest(Objects.requireNonNull(runId, "runId"), requestRef, deadline);
    }

    /**
     * Reads a frozen approval body after the Host authorizes access to this exact Run.
     *
     * @param runId exact Run whose access the Host has authorized
     * @param requestRef content digest of the immutable pending approval frame
     * @param deadline effective approval Wait deadline supplied by the authority
     * @return the approval request derived from that exact frame, without a Wait capability
     * @throws IllegalArgumentException if the evidence belongs to another Run
     */
    public DurableToolApprovalRequest approvalRequest(RunId runId, String requestRef, Instant deadline) {
        return actions.approvalRequest(Objects.requireNonNull(runId, "runId"), requestRef, deadline);
    }

    /**
     * Completes the exact active question Wait with an authenticated bounded answer.
     *
     * @param waitToken one-shot capability for the active question Wait
     * @param answer bounded answer with the actor identity supplied by the authenticated Host
     * @return the committed Process view after Wait resolution, without implying Tool or Run completion
     */
    public DurableAgentRun completeQuestion(WaitToken waitToken, DurableQuestionAnswer answer) {
        ProcessRun completed = processes.completeWait(Objects.requireNonNull(waitToken, "waitToken"),
                Objects.requireNonNull(answer, "answer").processVariables());
        return new DurableAgentRun(RunId.of(completed.runId().value()), completed);
    }

    /**
     * Completes a question only for the exact Run already authorized by the Host.
     *
     * @param runId exact Run whose access the Host has authorized
     * @param waitToken one-shot capability for that Run's active question Wait
     * @param answer bounded answer with the actor identity supplied by the authenticated Host
     * @return the committed Process view after Wait resolution, without implying Tool or Run completion
     */
    public DurableAgentRun completeQuestion(RunId runId, WaitToken waitToken, DurableQuestionAnswer answer) {
        ProcessRun completed = processes.completeWait(new ProcessRunId(Objects.requireNonNull(runId, "runId").value()),
                Objects.requireNonNull(waitToken, "waitToken"),
                Objects.requireNonNull(answer, "answer").processVariables());
        return new DurableAgentRun(runId, completed);
    }

    /**
     * Returns a closed active or terminal result projection.
     *
     * @param runId exact run identity
     * @return current closed result
     */
    public DurableAgentResult result(RunId runId) {
        RunId identity = Objects.requireNonNull(runId, "runId");
        return readResult(identity, processes.getRunResult(new ProcessRunId(identity.value())), documents);
    }

    /**
     * Decodes one original native result with the caller's bounded evidence reader.
     * This method performs no native query and owns no transaction or engine lifecycle.
     *
     * @param runId exact expected Run identity
     * @param nativeResult already decoded native result for that Run
     * @param documents verified evidence reader owned by the caller's read scope
     * @return the classified Agent result without changing its original outcome
     * @hidden
     */
    public static DurableAgentResult readResult(RunId runId, ProcessRunResult nativeResult,
            EvidenceDocuments documents) {
        RunId identity = Objects.requireNonNull(runId, "runId");
        ProcessRunResult result = Objects.requireNonNull(nativeResult, "nativeResult");
        Objects.requireNonNull(documents, "documents");
        if (!identity.value().equals(result.runId().value())) {
            throw new IllegalArgumentException("Native result belongs to another Run");
        }
        if (result instanceof ProcessRunResult.NotFound) {
            return new DurableAgentResult.NotFound(identity);
        }
        if (result instanceof ProcessRunResult.NotCompleted active) {
            return new DurableAgentResult.NotCompleted(identity, active.status());
        }
        if (result instanceof ProcessRunResult.Failed failed) {
            return new DurableAgentResult.ProcessFailed(identity, failed.errorCode(), failed.errorMessage(),
                    failed.completedAt());
        }
        if (result instanceof ProcessRunResult.Cancelled cancelled) {
            return new DurableAgentResult.Cancelled(identity, cancelled.completedAt());
        }
        ProcessRunResult.Succeeded succeeded = (ProcessRunResult.Succeeded) result;
        Object output = succeeded.output().get("result");
        if (!(output instanceof DurableAgentContinuation continuation) || !continuation.done()
                || !continuation.runId().equals(identity.value())) {
            throw new IllegalStateException("Durable Agent Process completed without a matching terminal continuation");
        }
        DurableAgentFrame frame = documents.read(continuation.frameRef(), DurableAgentFrame.class);
        if (!identity.value().equals(frame.agentRunId())) {
            throw new IllegalStateException("Durable Agent frame belongs to another Run");
        }
        return new DurableAgentResult.Completed(identity, agentResult(identity, frame, succeeded.completedAt()));
    }

    private DurableAgentDeployment requireResolvable(DurableAgentBindingIdentity identity) {
        return requireResolvable(identity.digest());
    }

    private DurableAgentDeployment requireResolvable(String identity) {
        DurableAgentBindingDigest digest = new DurableAgentBindingDigest(identity);
        DurableAgentDeployment resolved = deployments
            .resolve(digest)
            .orElseThrow(() -> new IllegalArgumentException(
                    "Durable Agent deployment source cannot resolve binding " + digest.value()));
        if (!identity.equals(DurableAgentBindingIdentity.create(resolved).digest())) {
            throw new IllegalArgumentException("Durable Agent deployment source returned a different binding");
        }
        return resolved;
    }

    private static AgentResult agentResult(RunId runId, DurableAgentFrame frame, Instant completedAt) {
        RunLimits limits = AgentRunLimitsCodec.decode(frame.runLimits());
        AgentLoopState state = DurableAgentStateCodec.decode(frame.agentState(), limits);
        String text = "";
        if (frame.outcome().termination() == RunTermination.COMPLETED) {
            AgentMessage tail = state.messages().get(state.messages().size() - 1);
            if (tail.role() != MessageRole.ASSISTANT) {
                throw new IllegalStateException("Completed Durable Agent has no final assistant message");
            }
            text = tail.requireTextOnly();
        }
        return new AgentResult(runId, frame.outcome().termination(), text, frame.outcome().structuredOutput(),
                state.messages(), state.usage(), startedAt(frame, limits.maxDuration()), completedAt,
                frame.outcome().termination() == RunTermination.COMPLETED
                ? Optional.empty()
                : Optional.of(new RunFailure(frame.outcome().reasonCode(), frame.outcome().reason())), Optional.empty());
    }

    private static Instant startedAt(DurableAgentFrame frame, Duration maxDuration) {
        try {
            return frame.budgetOrigin();
        } catch (DateTimeException | ArithmeticException invalid) {
            throw new IllegalStateException("Durable Agent frame contains an invalid deadline", invalid);
        }
    }
}
