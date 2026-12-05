package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.count;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.fail;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.facts;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.now;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.one;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.rows;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.sha;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.update;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.Row;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TurnView;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Transaction-local implementation of the Session authority's binding, projection, and Turn closure.
 * Every operation borrows the authority caller's existing connection and locks. This companion
 * neither opens a transaction nor commits, rolls back, or closes a connection; original submission,
 * admission, and native Run facts remain the only lifecycle truth.
 */
final class PostgresSessionTurnLifecycle {
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    private final PostgresSessionInteractions interactions;
    private final PostgresSessionAuthority authority;

    PostgresSessionTurnLifecycle(PostgresDurableAgentApplication application, PostgresDurableAgentProtocol protocol,
            SessionContractSettings settings, PostgresSessionInteractions interactions, PostgresSessionAuthority authority) {
        this.application = application;
        this.protocol = protocol;
        this.settings = settings;
        this.interactions = interactions;
        this.authority = authority;
    }

    /**
     * The original CF terminal seal closes execution, not knowledge of remote effects. Its
     * activeWork is an unresolved-occurrence summary and can retain UNKNOWN after bounded drain.
     * Counts do not prove occurrence identity: the original CF seal remains that authority.
     */
    static void requireExecutionSealed(ProcessRun source) {
        if (!source.status().isTerminal() || source.completedAt() == null) throw fail(Reason.NOT_QUIESCENT);
        var work = source.activeWork();
        if (work.isEmpty()) return;
        var seal = source.termination();
        if (seal == null
                || seal.policy().mode() != ProcessStopPolicy.Mode.BOUNDED_DRAIN
                || seal.unresolvedAtSeal().isEmpty()
                || work.waits() != 0 || work.timers() != 0 || work.runningEffects() != 0
                || work.effects() != work.unknownEffects()) {
            throw fail(Reason.NOT_QUIESCENT);
        }
    }

    /** Retains both current unresolved knowledge and the immutable original termination seal. */
    static Map<String, Object> executionClosure(
            ProcessRun source, boolean hasChildren) {
        requireExecutionSealed(source);
        var work = source.activeWork();
        Map<String, Object> closure = new LinkedHashMap<>();
        closure.put("status", source.status().name());
        closure.put("completedAt", WireScalars.microInstant(source.completedAt()));
        closure.put("waits", Integer.toString(work.waits()));
        closure.put("timers", Integer.toString(work.timers()));
        closure.put("effects", Integer.toString(work.effects()));
        closure.put("runningEffects", Integer.toString(work.runningEffects()));
        closure.put("unknownEffects", Integer.toString(work.unknownEffects()));
        closure.put("reviewRequiredEffects", Integer.toString(work.reviewRequiredEffects()));
        closure.put("requiredChildWork", hasChildren ? "ORIGINAL_DISPOSITIONS_RETAINED" : "NONE_SUPPORTED");
        var sourceSeal = source.termination();
        if (sourceSeal != null) {
            Map<String, Object> policy = new LinkedHashMap<>();
            policy.put("mode", sourceSeal.policy().mode().name());
            if (sourceSeal.policy().drainDuration() != null)
                policy.put("drainDuration", sourceSeal.policy().drainDuration().toString());
            if (sourceSeal.policy().authorizationRef() != null)
                policy.put("authorizationRef", sourceSeal.policy().authorizationRef());
            Map<String, Object> seal = new LinkedHashMap<>();
            seal.put("kind", sourceSeal.kind().name());
            seal.put("intentId", sourceSeal.intentId().toString());
            seal.put("origin", sourceSeal.origin());
            seal.put("requestedAt", WireScalars.microInstant(sourceSeal.requestedAt()));
            seal.put("policy", Map.copyOf(policy));
            if (sourceSeal.drainDeadline() != null)
                seal.put("drainDeadline", WireScalars.microInstant(sourceSeal.drainDeadline()));
            seal.put("unresolvedAtSeal", sourceSeal.unresolvedAtSeal().stream().map(UUID::toString).toList());
            closure.put("terminationSeal", Map.copyOf(seal));
        }
        return Map.copyOf(closure);
    }

    void prepareBinding(Connection c, PostgresDurableSubmissionQueue.Candidate candidate, ProcessRunId run)
            throws SQLException {
        Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?", protocol.scope(),
                candidate.submission().request().sessionId());
        if (head.number("revision") != candidate.sessionRevision()) {
            throw new DurableAgentProtocolException(DurableAgentProtocolException.Failure.HEAD_CONFLICT,
                    "Session changed during preparation");
        }
        if (PostgresSessionPauses.queuedBlocked(c, protocol.scope(), candidate.submission().request().sessionId(), candidate.submission().request().requestId())) {
            throw new DurableAgentProtocolException(DurableAgentProtocolException.Failure.QUEUE_PENDING,"Original queued Turn is paused");
        }
        Row originalTurn = one(c, "SELECT turn_id,configuration_ref FROM cfa_durable_submission WHERE scope_id=? AND request_id=?",
                protocol.scope(), candidate.submission().request().requestId());
        PostgresSessionConfigurations.forSubmission(c, settings, protocol.scope(),
                TurnRef.of(SessionRef.of(head.text("command_scope_ref"), candidate.submission().request().sessionId()), originalTurn.text("turn_id")),
                originalTurn.text("configuration_ref"), DurableAgentCommand.decode(candidate.submission().request().payload()));
        long revision = Math.addExact(head.number("revision"), 1);
        Instant now = now(c);
        update(c,
                "UPDATE cfa_durable_submission SET state='BOUND',run_id=?,bound_at=?,bound_revision=?,"
                + "applied_session_head=?,applied_history_head=?,input_position=?,decided_at=?,revision=? "
                + "WHERE scope_id=? AND request_id=? AND state='QUEUED'", UUID.fromString(run.value()), now, revision,
                candidate.sessionHead(), candidate.historyHead(), candidate.sessionHead() + 1, now, revision,
                protocol.scope(), candidate.submission().request().requestId());
        update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?", revision,
                protocol.scope(), candidate.submission().request().sessionId());
        authority.event(c, candidate.submission().request().sessionId(), revision, "TURN_OBSERVED",
                facts("binding", run.value(), Long.toString(candidate.historyHead())));
    }

    void insertBinding(Connection c, String requestId, ProcessRunId run, Long position) throws SQLException {
        int changed = update(c,
                "INSERT INTO cfa_durable_admission(scope_id,request_id,run_id,canonical_intent,session_id,"
                + "input_position,turn_id,submit_command_id,release_ref,input_digest,bound_at,bound_revision,"
                + "history_head,configuration_ref) SELECT scope_id,request_id,run_id,canonical_intent,session_id,input_"
                + "position,turn_id,submit_command_id,release_ref,input_digest,bound_at,bound_revision,"
                + "applied_history_head,configuration_ref FROM cfa_durable_submission WHERE scope_id=? AND request_id=? AND "
                + "run_id=? AND input_position=? AND state='BOUND'", protocol.scope(), requestId,
                UUID.fromString(run.value()), position);
        if (changed != 1) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
    }

    void recordProjection(Connection c, ProcessRunId run, long sequence) throws SQLException {
        Row turn = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND run_id=?", protocol.scope(),
                UUID.fromString(run.value()));
        Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?", protocol.scope(),
                turn.text("session_id"));
        long revision = Math.addExact(head.number("revision"), 1);
        update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?", revision,
                protocol.scope(), turn.text("session_id"));
        update(c, "UPDATE cfa_durable_submission SET revision=? WHERE scope_id=? AND request_id=?", revision,
                protocol.scope(), turn.text("request_id"));
        authority.event(c, turn.text("session_id"), revision, "TURN_OBSERVED",
                PostgresSessionMaterials.canonical(Map.of("runId", run.value(), "adoptedSequence",
                        Long.toString(sequence))));
    }

    void completeProjection(Connection c, ProcessRunId run, long finalSequence, String status) throws SQLException {
        Row turn = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND run_id=?", protocol.scope(),
                UUID.fromString(run.value()));
        var nativeRun = application.sessionRun(c, run);
        requireExecutionSealed(nativeRun);
        if (count(c, "SELECT count(*) FROM cfa_durable_background WHERE scope_id=? AND parent_run_id=?",
                protocol.scope(), UUID.fromString(run.value())) != 0
                || (!interactions.enabled()
                && count(c,
                        "SELECT count(*) FROM cfa_durable_inbox WHERE tenant=? AND run_id=? AND event_type='WAIT_"
                        + "COMMITTED' AND approval_deadline IS NOT NULL AND resolved=false",
                        settings.storageNamespaceRef(), run.value()) != 0)) {
            throw fail(Reason.NOT_QUIESCENT);
        }
        // Managed Interaction closure is part of terminal() below, after this exact native Run has
        // proved execution sealed. Unresolved effect knowledge is retained independently.
        DurableAgentResult result = application.sessionResult(c, run);
        TurnView.TerminationReason reason;
        if (result instanceof DurableAgentResult.Completed completed) {
            var value = completed.result();
            reason = value.termination() == RunTermination.COMPLETED
                    ? TurnView.TerminationReason.COMPLETED
                    : value.termination() == RunTermination.CANCELLED
                    ? TurnView.TerminationReason.CANCELLED
                    : value.terminalFailure().map(f -> f.reasonCode().equals("budget.duration")).orElse(false)
                    ? TurnView.TerminationReason.DEADLINE_EXCEEDED
                    : TurnView.TerminationReason.FAILED;
        } else if (result instanceof DurableAgentResult.Cancelled) {
            reason = TurnView.TerminationReason.CANCELLED;
        } else if (result instanceof DurableAgentResult.ProcessFailed) {
            reason = TurnView.TerminationReason.FAILED;
        } else {
            throw fail(Reason.NOT_QUIESCENT);
        }
        Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?", protocol.scope(),
                turn.text("session_id"));
        long revision = Math.addExact(head.number("revision"), 1);
        Instant now = now(c);
        String barrier = terminal(c, turn, reason, now, revision, run.value(), finalSequence);
        update(c, "UPDATE cfa_durable_admission SET release_barrier_ref=? WHERE scope_id=? AND run_id=?", barrier,
                protocol.scope(), UUID.fromString(run.value()));
        update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?", revision,
                protocol.scope(), turn.text("session_id"));
        authority.event(c, turn.text("session_id"), revision, "TURN_OBSERVED", facts("terminal", reason.name(), barrier));
    }

    void expire(Connection c, String sessionId) throws SQLException {
        Instant now = now(c);
        List<Row> expired = rows(c,
                "SELECT session_id,request_id,turn_id,submit_command_id,run_id,publication_history_head "
                + "FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND state='QUEUED' "
                + "AND expires_at IS NOT NULL AND expires_at<=? ORDER BY queue_sequence", protocol.scope(), sessionId,
                now);
        for (Row turn : expired) {
            Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                    protocol.scope(), sessionId);
            long revision = Math.addExact(head.number("revision"), 1);
            String barrier = terminal(c, turn, TurnView.TerminationReason.DEADLINE_EXCEEDED, now, revision, null, 0);
            update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?", revision,
                    protocol.scope(), sessionId);
            authority.event(c, sessionId, revision, "TURN_OBSERVED", facts("expired", turn.text("turn_id"), barrier));
        }
    }

    String terminal(Connection c, Row turn, TurnView.TerminationReason reason, Instant now, long revision,
            String run, long finalSequence) throws SQLException {
        Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?", protocol.scope(),
                turn.text("session_id"));
        boolean hasChildren=head.number("max_child_goals")>0;
        if(hasChildren&&run==null)authority.children().lifecycle().closeUnbound(c,turn,reason==TurnView.TerminationReason.CANCELLED,now);
        Row childTurn=hasChildren?one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),turn.text("session_id"),turn.text("turn_id")):turn;
        var childBarrier=hasChildren?authority.children().lifecycle().barrier(c,childTurn,reason==TurnView.TerminationReason.COMPLETED):new PostgresChildLifecycle.Barrier(List.of(),List.of());
        Map<String, Object> target = Map.of("sessionRef",
                Map.of("scope", head.text("command_scope_ref"), "sessionId", turn.text("session_id")), "turnId",
                turn.text("turn_id"));
        Map<String, Object> termination = Map.of("reason", reason.name(), "at", WireScalars.microInstant(now));
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("schema", "cfa.turn-barrier/1");
        evidence.put("turnRef", target);
        evidence.put("submitCommandRef",
                Map.of("scope", head.text("command_scope_ref"), "commandId", turn.text("submit_command_id")));
        evidence.put("termination", termination);
        evidence.put("requiredWorkRefs", childBarrier.required());
        evidence.put("closedWorkEvidenceRefs", childBarrier.closed());
        evidence.put("adoptedTranscriptHead", Long.toString(turn.value("publication_history_head") == null
                ? head.number("head_position") : turn.number("publication_history_head")));
        evidence.put("observedCut",
                Map.of("scope", head.text("command_scope_ref"), "revision", Long.toString(revision), "observedAt",
                        WireScalars.microInstant(now)));
        if (run == null) {
            if (turn.value("run_id") != null) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            evidence.put("wasUnbound", true);
        } else {
            var source = application.sessionRun(c, new ProcessRunId(run));
            Map<String, Object> executionClosure = executionClosure(source, hasChildren);
            evidence.put("execution",
                    Map.of("kind", "CF_DURABLE", "runRef",
                            Map.of("transactionDomainRef",
                                    ((EffectiveProfile.PgExecution) settings.profile().value().execution()).transactionDomainRef(),
                                    "runId", run)));
            evidence.put("finalEmissionSequence", Long.toString(finalSequence));
            evidence.put("adoptedFinalSequence", Long.toString(finalSequence));
            String executionClosureRef = PostgresSessionMaterials.retain(c, settings, head.text("command_scope_ref"),
                    "TURN", turn.text("turn_id"), "cfa.original-run-closure/1",
                    PostgresSessionMaterials.canonical(Map.of("schema", "cfa.original-run-closure/1", "runId", run,
                            "closure", executionClosure)));
            var work = interactions.closeForTerminal(c, turn.text("session_id"), turn.text("turn_id"), run, now,
                    revision, executionClosureRef);
            var requiredWork=new java.util.ArrayList<String>(work.required());requiredWork.addAll(childBarrier.required());
            var closedWork=new java.util.ArrayList<String>(work.closed());closedWork.addAll(childBarrier.closed());
            evidence.put("requiredWorkRefs", List.copyOf(requiredWork));
            evidence.put("closedWorkEvidenceRefs", List.copyOf(closedWork));
            Map<String, Object> closed = new LinkedHashMap<>(executionClosure);
            closed.put("pendingInteractions", "0");
            evidence.put("executionClosure", closed);
        }
        String barrier = PostgresSessionMaterials
            .retain(c, settings, head.text("command_scope_ref"), "TURN", turn.text("turn_id"), "cfa.turn-barrier/1",
                    PostgresSessionMaterials.canonical(evidence))
            .substring(7);
        // Establish the publication once while the original Turn is still BOUND. The later
        // terminal UPDATE freezes the whole row; both changes share this caller-owned transaction.
        if (run != null) authority.settlePublication(c, new ProcessRunId(run), finalSequence, barrier,
                reason.name(), now, revision);
        byte[] outcome =
                PostgresSessionMaterials.canonical(Map.of("schema", "cfa.turn-termination/1", "termination", termination));
        update(c,
                "UPDATE cfa_durable_submission SET state='TERMINAL',terminal_barrier_at=?,barrier_evidence_"
                + "ref=?,outcome_schema='cfa.turn-termination/1',outcome_bytes=?,outcome_digest=?,revision=?,"
                + "decided_at=?,rejection_reason=? WHERE scope_id=? AND request_id=?", now, barrier, outcome,
                sha(outcome), revision, now, reason.name(), protocol.scope(), turn.text("request_id"));
        return barrier;
    }
}
