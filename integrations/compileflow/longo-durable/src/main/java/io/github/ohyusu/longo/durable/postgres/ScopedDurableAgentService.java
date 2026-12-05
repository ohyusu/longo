package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission;
import io.github.ohyusu.longo.durable.admission.DurableAgentBackgroundJob;
import io.github.ohyusu.longo.durable.admission.DurableAgentNotification;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.admission.DurableQuestionRequest;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalRequest;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.runtime.DurableAgentRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.api.error.DurableErrorCode;
import com.alibaba.compileflow.durable.api.error.DurableProcessException;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Native Host boundary for one authenticated scope. Hosts select this immutable instance from
 * authenticated identity, never from model content or request metadata. It owns no worker or
 * execution state, and borrows its services. Every query, control and Wait decision checks the
 * original scope-owned admission before reaching the authoritative Process service.
 */
public final class ScopedDurableAgentService {
    private final PostgresDurableAgentProtocol protocol;
    private final DurableAgentService agents;
    private final Predicate<Action> access;
    private final PostgresDurableAgentApplication application;

    ScopedDurableAgentService(PostgresDurableAgentProtocol protocol, DurableAgentService agents,
            Predicate<Action> currentAccess, PostgresDurableAgentApplication application) {
        this.application = Objects.requireNonNull(application, "application");
        this.protocol = Objects.requireNonNull(protocol, "protocol");
        this.agents = Objects.requireNonNull(agents, "agents");
        access = Objects.requireNonNull(currentAccess, "currentAccess");
    }

    /**
     * Capabilities checked against current Host authorization before scope-local operations.
     */
    public enum Action {
        /** Admit direct, queued or detached input. */
        SUBMIT,
        /** Read scope-owned receipts, facts and results. */
        READ,
        /** Request cancellation, withdrawal or notification acknowledgement. */
        CONTROL,
        /** Complete an authorized approval or question Wait. */
        DECIDE,
        /** Append an explicit Session mutation. */
        SESSION_MUTATION,
        /** Recover committed Session projection and settlement. */
        PROJECT
    }

    /**
     * Returns this Host-selected immutable scope identity.
     *
     * @return authenticated scope bound to the borrowed services
     */
    public String scope() {
        return protocol.scope();
    }

    /**
     * Authorizes admission before resolving an exact replay or preparing new work.
     *
     * @param requestId stable request identity within this scope
     * @param canonicalIntent exact original request semantics
     * @param target optional Session identity and expected append head
     * @param prepare native preparation supplier invoked outside the admission transaction
     * @return immutable original admission receipt
     */
    public DurableAgentReceipt submit(String requestId, byte[] canonicalIntent,
            Optional<PostgresDurableAgentProtocol.SessionTarget> target,
            Supplier<PostgresDurableAgentProtocol.PreparedAdmission> prepare) {
        authorize(Action.SUBMIT);
        return protocol.submit(requestId, canonicalIntent, target, prepare);
    }

    /**
     * Authorizes reading the original receipt for an exact request.
     *
     * @param requestId original request identity
     * @param canonicalIntent exact original request bytes
     * @return original retained admission receipt, or empty when unavailable
     */
    public Optional<DurableAgentReceipt> receipt(String requestId, byte[] canonicalIntent) {
        authorize(Action.READ);
        return protocol.lookup(requestId, canonicalIntent);
    }

    /**
     * Checks read authority and original scope ownership before querying the Process.
     *
     * @param runId admitted Run identity in this scope
     * @return current native Run view, or empty when its Process source is unavailable
     */
    public Optional<DurableAgentRun> getRun(RunId runId) {
        requireRun(runId, Action.READ);
        return agents.getRun(runId);
    }

    /**
     * Checks read authority and scope ownership before reading the current result.
     *
     * @param runId admitted Run identity in this scope
     * @return current result classification, without inferring business success
     */
    public DurableAgentResult result(RunId runId) {
        requireRun(runId, Action.READ);
        return agents.result(runId);
    }

    /**
     * Checks control authority and scope ownership before requesting native cancellation.
     *
     * @param runId admitted Run identity in this scope
     * @return native Run view after the cancellation request
     */
    public DurableAgentRun cancel(RunId runId) {
        requireRun(runId, Action.CONTROL);
        return agents.cancel(runId);
    }

    /**
     * Checks decision authority and scope ownership before completing the bound approval Wait.
     *
     * @param runId admitted Run owning the Wait
     * @param token exact native Wait authority token
     * @param decision decision bound to the retained approval request
     * @return native Run view after the decision
     */
    public DurableAgentRun completeApproval(RunId runId, WaitToken token, DurableToolApprovalDecision decision) {
        requireRun(runId, Action.DECIDE);
        return completeBound(() -> agents.completeApproval(runId, token, decision));
    }

    /**
     * Checks decision authority and scope ownership before completing the bound question Wait.
     *
     * @param runId admitted Run owning the Wait
     * @param token exact native Wait authority token
     * @param answer answer bound to the retained question request
     * @return native Run view after the answer
     */
    public DurableAgentRun completeQuestion(RunId runId, WaitToken token, DurableQuestionAnswer answer) {
        requireRun(runId, Action.DECIDE);
        return completeBound(() -> agents.completeQuestion(runId, token, answer));
    }

    /**
     * Reads question content after authorization; the content grants no Wait authority.
     *
     * @param runId admitted Run owning the request
     * @param requestRef retained question evidence reference
     * @param deadline exact native Wait deadline required by the request
     * @return validated question request content
     */
    public DurableQuestionRequest questionRequest(RunId runId, String requestRef, Instant deadline) {
        requireRun(runId, Action.READ);
        return agents.questionRequest(runId, requestRef, deadline);
    }

    /**
     * Reads approval content after authorization; the content grants no Wait authority.
     *
     * @param runId admitted Run owning the request
     * @param requestRef retained approval evidence reference
     * @param deadline exact native Wait deadline required by the request
     * @return validated approval request content
     */
    public DurableToolApprovalRequest approvalRequest(RunId runId, String requestRef, Instant deadline) {
        requireRun(runId, Action.READ);
        return agents.approvalRequest(runId, requestRef, deadline);
    }

    /**
     * Returns only this authenticated scope's unsettled Runs for projection recovery.
     *
     * @param limit maximum discovered Runs, from 1 through 256
     * @return scope-owned Run identities with pending projection work
     */
    public List<RunId> pendingProjection(int limit) {
        authorize(Action.PROJECT);
        return protocol
            .pendingProjection(limit)
            .stream()
            .map(id -> RunId.of(id.value()))
            .toList();
    }

    /**
     * Checks projection authority and original admission before committing accepted Session facts.
     *
     * @param runId admitted Run in this scope
     * @param batchSize maximum facts projected, from 1 through 256
     * @return receipt describing committed projection and settlement
     */
    public DurableAgentReceipt project(RunId runId, int batchSize) {
        requireRun(runId, Action.PROJECT);
        return protocol.project(new ProcessRunId(runId.value()), batchSize);
    }

    /**
     * Authorizes reading the current committed Session head.
     *
     * @param sessionId Session identity within this scope
     * @return current append head, with no writer reservation
     */
    public long sessionHead(String sessionId) {
        authorize(Action.READ);
        return protocol.sessionHead(sessionId);
    }

    /**
     * Authorizes reading immutable committed Session facts.
     *
     * @param sessionId Session identity within this scope
     * @param after exclusive nonnegative fact position
     * @param limit maximum returned facts, from 1 through 256
     * @return facts in ascending position order
     */
    public List<PostgresDurableAgentProtocol.SessionFact> sessionFacts(String sessionId, long after, int limit) {
        authorize(Action.READ);
        return protocol.sessionFacts(sessionId, after, limit);
    }

    /**
     * Authorizes appending an explicit immutable Session mutation.
     *
     * @param requestId stable mutation request identity
     * @param target Session identity and expected append head
     * @param canonicalIntent exact original mutation semantics
     * @param fact schema-qualified payload to append
     * @return committed or identically replayed mutation fact
     */
    public PostgresDurableAgentProtocol.SessionFact mutate(String requestId,
            PostgresDurableAgentProtocol.SessionTarget target, byte[] canonicalIntent, DurableStore.Emission fact) {
        authorize(Action.SESSION_MUTATION);
        return protocol.mutate(requestId, target, canonicalIntent, fact);
    }

    /**
     * Authorizes direct application admission or exact replay.
     *
     * @param command immutable command carrying the original request identity and semantics
     * @return original admission receipt
     */
    public DurableAgentReceipt submit(DurableAgentCommand command) {
        authorize(Action.SUBMIT);
        return application().submit(command);
    }

    /**
     * Authorizes durable queued input without claiming a Run has started.
     *
     * @param command immutable command to retain
     * @param expiresAt queue-expiry deadline, or null without a queue-expiry bound
     * @return retained submission state
     */
    public DurableAgentSubmission enqueue(DurableAgentCommand command, Instant expiresAt) {
        authorize(Action.SUBMIT);
        return application().enqueue(command, expiresAt);
    }

    /**
     * Authorizes reading retained queued-input state.
     *
     * @param requestId original queued-input identity
     * @return retained submission, or empty when unavailable
     */
    public Optional<DurableAgentSubmission> submission(String requestId) {
        authorize(Action.READ);
        return application().submissions().lookup(requestId);
    }

    /**
     * Authorizes reading the original admission for the exact encoded command.
     *
     * @param command original immutable command
     * @return original admission receipt, or empty when unavailable
     */
    public Optional<DurableAgentReceipt> receipt(DurableAgentCommand command) {
        authorize(Action.READ);
        return protocol.lookup(command.requestId(), command.encode());
    }

    /**
     * Authorizes withdrawal of pending input using the exact command identity.
     *
     * @param command original immutable queued command
     * @return winning retained decision; an already admitted Run is not cancelled
     */
    public DurableAgentSubmission withdraw(DurableAgentCommand command) {
        authorize(Action.CONTROL);
        return application().submissions().withdraw(command.requestId(), command.encode());
    }

    /**
     * Authorizes withdrawal using the retained request identity and exact intent.
     *
     * @param requestId original queued-input identity
     * @param canonicalIntent exact original request bytes
     * @return winning retained decision; an already admitted Run is not cancelled
     */
    public DurableAgentSubmission withdraw(String requestId, byte[] canonicalIntent) {
        authorize(Action.CONTROL);
        return application().submissions().withdraw(requestId, canonicalIntent);
    }

    /**
     * Authorizes capturing a closed model-history suffix at one immutable Session head.
     *
     * @param sessionId Session identity within this scope
     * @param maximumMessages maximum retained causal messages, from zero through 65,536
     * @return history bound to the captured head
     */
    public DurableAgentInvocationHistory history(String sessionId, int maximumMessages) {
        authorize(Action.READ);
        return application().history().capture(sessionId, maximumMessages);
    }

    /**
     * Authorizes detached child admission with explicit notification-only delivery.
     *
     * @param parent admitted parent Run in this scope
     * @param logicalCallId stable logical call identity within the parent
     * @param child explicitly budgeted and authorized detached command
     * @param targetSessionId Session receiving the result notification
     * @return retained child admission and handoff provenance
     */
    public DurableAgentBackgroundJob startBackground(RunId parent, String logicalCallId, DurableAgentCommand child,
            String targetSessionId) {
        authorize(Action.SUBMIT);
        return application().background().start(parent, logicalCallId, child, targetSessionId);
    }

    /**
     * Authorizes reading delivered background notifications.
     *
     * @param sessionId target Session within this scope
     * @param afterSequence exclusive nonnegative notification cursor
     * @param limit maximum returned notifications, from 1 through 256
     * @return notifications in ascending sequence, including acknowledgement state
     */
    public List<DurableAgentNotification> notifications(String sessionId, long afterSequence, int limit) {
        authorize(Action.READ);
        return application().background().notifications(sessionId, afterSequence, limit);
    }

    /**
     * Authorizes explicit acknowledgement of a previously delivered notification.
     *
     * @param jobRef child Run whose notification is acknowledged
     */
    public void acknowledgeNotification(RunId jobRef) {
        authorize(Action.CONTROL);
        application().background().acknowledge(jobRef);
    }

    private PostgresDurableAgentApplication application() {
        return application;
    }

    private void requireRun(RunId runId, Action action) {
        authorize(action);
        protocol.requireRun(new ProcessRunId(Objects.requireNonNull(runId, "runId").value()));
    }

    private static DurableAgentRun completeBound(Supplier<DurableAgentRun> completion) {
        try {
            return completion.get();
        } catch (DurableProcessException failure) {
            if (failure.getErrorCode() == DurableErrorCode.INVALID_WAIT_TOKEN) {
                throw new DurableAgentProtocolException(DurableAgentProtocolException.Failure.NOT_FOUND,
                        "Wait is unavailable in this scope", failure);
            }
            throw failure;
        }
    }

    private void authorize(Action action) {
        if (!access.test(action)) {
            throw new SecurityException("Scope capability is not currently authorized");
        }
    }
}
