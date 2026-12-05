package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunTermination;
import com.alibaba.compileflow.durable.api.control.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * Existing application recovery participant. Claims are committed before exact-Run CF calls.
 */
final class PostgresSessionControls {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    private final PostgresSessionInteractions interactions;
    // Disposable scan hints only; committed command claims remain the sole delivery authority.
    private ScanCursor cursor;
    private ScanCycle cycle;

    PostgresSessionControls(PostgresDurableAgentApplication application, PostgresDurableAgentProtocol protocol,
            SessionContractSettings settings, PostgresSessionInteractions interactions) {
        this.application = application;
        this.protocol = protocol;
        this.settings = settings;
        this.interactions = interactions;
    }

    synchronized void deliver(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("Control recovery limit must be positive");
        }
        if (cycle == null) {
            beginCycle();
        }
        List<ScanCursor> candidates = candidates(limit);
        if (candidates.isEmpty()) {
            beginCycle();
            candidates = candidates(limit);
        }
        RuntimeException first = null;
        for (ScanCursor candidate : candidates) {
            // Advance even when a current policy denial or corrupt row prevents a claim.
            cursor = candidate;
            String id = candidate.commandId();
            try {
                Claim claim = claim(id);
                if (claim == null) {
                    continue;
                }
                PostgresSessionInteractions.ResponseDelivery[] response = {null};
                PostgresSessionPauses.NativeDelivery[] pause = {null};
                DispatchCheck check = protocol.transaction(c -> {
                    Row row = lock(c, id);
                    if (row.bool("claim_closed") || known(row) || row.number("delivery_seq") != claim.sequence()
                            || !claim.owner().equals(row.uuid("current_claim_owner"))) {
                        return DispatchCheck.STALE;
                    }
                    boolean authorized =
                            permitted(c, row)
                            && row.number("visibility_revision") == row.number("accepted_visibility_revision");
                    Instant now = PostgresSessionAuthority.now(c);
                    if (row.instant("current_lease_until") == null || !row.instant("current_lease_until").isAfter(now)) {
                        return DispatchCheck.STALE;
                    }
                    if (authorized && "RESPOND".equals(claim.kind())) {
                        response[0] = interactions.delivery(c, id);
                    }
                    if (authorized && PostgresSessionPauses.isPause(claim.kind())) pause[0]=PostgresSessionPauses.delivery(c,settings,protocol.scope(),id);
                    return authorized ? DispatchCheck.READY : DispatchCheck.AUTHORITY_UNAVAILABLE;
                });
                if (check == DispatchCheck.STALE) {
                    continue;
                }
                if (check == DispatchCheck.AUTHORITY_UNAVAILABLE) {
                    merge(claim, null, "AUTHORITY_UNAVAILABLE");
                    continue;
                }
                if (PostgresSessionPauses.isPause(claim.kind())) {
                    PostgresSessionPauses.NativeDelivery original=Objects.requireNonNull(pause[0]);
                    RunHoldResult held;
                    try {
                        RunHoldAuthority authority=application.sessionHolds();
                        held=authority.find(original.request().hold(),original.request().command())
                                .orElseGet(() -> authority.change(original.request()));
                        original.verify(held);
                    } catch(RuntimeException unavailable) {
                        merge(claim,null,"DELIVERY_UNCONFIRMED");continue;
                    }
                    mergePause(claim,held);continue;
                }
                ProcessRun result;
                try {
                    result = "RESPOND".equals(claim.kind())
                            ? application
                        .agents()
                        .completeApproval(RunId.of(claim.run().value()),
                                Objects.requireNonNull(response[0]).token(), response[0].decision())
                        .process()
                            : application.cancelSessionRun(claim.run());
                } catch (RuntimeException failure) {
                    merge(claim, null, "DELIVERY_UNCONFIRMED");
                    continue;
                }
                merge(claim, result, "CANCEL_POSTCONDITION_UNCONFIRMED");
            } catch (RuntimeException failure) {
                if (first == null) {
                    first = failure;
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    private void beginCycle() {
        ScanCycle next = protocol.transaction(c -> {
            Instant dueThrough = PostgresSessionAuthority.now(c);
            try (var s = c.prepareStatement(
                    "SELECT accepted_at,command_id FROM cfa_durable_command control WHERE scope_id=? AND kind IN('CANCEL_TURN','RESPOND','PAUSE_TURN','RESUME_TURN')"
                    + " AND NOT claim_closed AND application IN('PENDING','UNKNOWN') AND (next_delivery_at "
                    + "IS NULL OR next_delivery_at<=?) AND (current_lease_until IS NULL OR current_lease_until<=?"
                    + ") AND "
                    + application.executionRouting().sessionPredicate("control.scope_id", "control.owner_session_id")
                    + " ORDER BY accepted_at DESC,command_id DESC LIMIT 1")) {
                bind(s, protocol.scope(), dueThrough, dueThrough);
                application.executionRouting().bind(s, 4);
                try (var r = s.executeQuery()) {
                    return r.next()
                            ? new ScanCycle(new ScanCursor(r.getTimestamp(1).toInstant(), r.getString(2)), dueThrough)
                            : null;
                }
            }
        });
        cursor = null;
        cycle = next;
    }

    private List<ScanCursor> candidates(int limit) {
        if (cycle == null) {
            return List.of();
        }
        return protocol.transaction(c -> {
            List<ScanCursor> found = new ArrayList<>();
            String sql = "SELECT accepted_at,command_id FROM cfa_durable_command control WHERE scope_id=? AND kind IN('CANCEL_TURN','RESPOND','PAUSE_TURN','RESUME_TURN') AND NOT claim_closed AND application IN('PENDING','UNKNOWN') AND (next_delivery_at IS NULL OR next_delivery_at<=?) AND (current_lease_until IS NULL OR current_lease_until<=?) AND (accepted_at,command_id)<=(?,?) "
                    + (cursor == null ? "" : "AND (accepted_at,command_id)>(?,?) ") + "AND "
                    + application.executionRouting().sessionPredicate("control.scope_id", "control.owner_session_id")
                    + " " + "ORDER BY accepted_at,command_id LIMIT ?";
            try (var s = c.prepareStatement(sql)) {
                if (cursor == null) {
                    bind(s, protocol.scope(), cycle.dueThrough(), cycle.dueThrough(), cycle.end().acceptedAt(),
                            cycle.end().commandId());
                } else {
                    bind(s, protocol.scope(), cycle.dueThrough(), cycle.dueThrough(), cycle.end().acceptedAt(),
                            cycle.end().commandId(), cursor.acceptedAt(), cursor.commandId());
                }
                int parameter = application.executionRouting().bind(s, cursor == null ? 6 : 8);
                s.setInt(parameter, limit);
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        found.add(new ScanCursor(r.getTimestamp(1).toInstant(), r.getString(2)));
                    }
                }
            }
            return List.copyOf(found);
        });
    }

    private Claim claim(String id) {
        UUID owner = UUID.randomUUID();
        Claim[] attempted = {null};
        try {
            return protocol.transaction(c -> {
                Row row = lock(c, id);
                Instant now = PostgresSessionAuthority.now(c);
                if (!application.executionRouting().allowsSession(c, protocol.scope(), row.text("owner_session_id"))) {
                    return null;
                }
                if (row.bool("claim_closed") || known(row) || !permitted(c, row)) {
                    return null;
                }
                if (row.number("visibility_revision") != row.number("accepted_visibility_revision")) {
                    return null;
                }
                if (row.instant("current_lease_until") != null && row.instant("current_lease_until").isAfter(now)
                        || row.instant("next_delivery_at") != null && row.instant("next_delivery_at").isAfter(now)) {
                    return null;
                }
                EffectiveProfile.PgControlRecovery recovery = recovery(row);
                long previous = row.number("delivery_seq"), revision = Math.addExact(row.number("session_revision"), 1);
                if (previous == 0 && "TERMINAL".equals(row.text("turn_state")) && !PostgresSessionPauses.isPause(row.text("kind"))) {
                    closeNeverClaimed(c, row, revision, now);
                    return null;
                }
                if (previous >= recovery.maxClaimsPerCommand()) {
                    exhaust(c, row, revision, now);
                    return null;
                }
                long next = previous + 1;
                int claimed = update(c,
                        "UPDATE cfa_durable_command SET delivery_seq=?,current_claim_owner=?,current_claimed_at=?,"
                        + "current_lease_until=?,next_delivery_at=NULL,application=CASE WHEN delivery_seq=0 THEN "
                        + "application ELSE 'UNKNOWN' END,unknown_ever=unknown_ever OR delivery_seq>0,first_unknown_"
                        + "delivery_no=CASE WHEN first_unknown_delivery_no IS NULL AND delivery_seq>0 THEN delivery_"
                        + "seq ELSE first_unknown_delivery_no END,disposition_code=?,disposition_revision=? WHERE "
                        + "command_id=? AND delivery_seq=? AND NOT claim_closed", next, owner, now,
                        now.plusSeconds(recovery.claimLeaseSeconds()),
                        previous == 0 ? "DELIVERY_PENDING" : "DELIVERY_UNCONFIRMED", revision, id, previous);
                if (claimed != 1) {
                    throw integrity();
                }
                event(c, row, revision, "DELIVERY_CLAIMED", next, null);
                Claim value = new Claim(id, row.text("scope_ref"), row.text("owner_session_id"),
                        row.text("target_turn_id"), new ProcessRunId(row.uuid("delivery_run_id").toString()), next,
                        owner, row.text("kind"));
                attempted[0] = value;
                return value;
            });
        } catch (SessionAuthorityException uncertain) {
            if (uncertain.reason() != SessionAuthorityException.Reason.OUTCOME_UNKNOWN || attempted[0] == null) {
                throw uncertain;
            }
            Claim value = attempted[0];
            // A larger sequence does not prove that this attempted claim committed.
            return protocol.transaction(c -> {
                Row row = lock(c, id);
                return row.number("delivery_seq") == value.sequence()
                        && value.owner().equals(row.uuid("current_claim_owner")) && !row.bool("claim_closed")
                        ? value
                        : null;
            });
        }
    }

    private void merge(Claim claim, ProcessRun result, String unknownCode) {
        protocol.transaction(c -> {
            Row row = lock(c, claim.commandId());
            if (!claim.run().value().equals(row.uuid("delivery_run_id").toString()) || claim.sequence() < 1
                    || claim.sequence() > row.number("delivery_seq")) {
                throw integrity();
            }
            if ("RESPOND".equals(claim.kind()) && result != null && result.runId().equals(claim.run())) {
                interactions.callAck(c, claim.commandId(), claim.sequence(), result.runId());
                return null;
            }
            Instant now = PostgresSessionAuthority.now(c);
            long revision = Math.addExact(row.number("session_revision"), 1);
            boolean positive = result != null && result.runId().equals(claim.run()) && result.termination() != null
                    && result.termination().kind() == ProcessRunTermination.Kind.CANCELLED
                    && result.termination().intentId() != null;
            if (positive) {
                String evidence = ack(c, row, claim, result, revision, now);
                if ("NOT_APPLIED".equals(row.text("application"))) {
                    if (row.text("integrity_conflict_ref") == null) {
                        Map<String, Object> conflict = base(row, revision, now, "cfa.control-integrity-conflict/1");
                        conflict.put("originalKnownEvidenceRef", "sha256:" + row.text("ack_evidence_ref"));
                        conflict.put("contradictingEvidenceRef", evidence);
                        conflict.put("conflictCode", "LATE_ACK_CONTRADICTS_KNOWN");
                        String ref = retain(c, row, "cfa.control-integrity-conflict/1", conflict);
                        update(c,
                                "UPDATE cfa_durable_command SET integrity_conflict_ref=?,disposition_revision=? WHERE command_id=?",
                                ref.substring(7), revision, claim.commandId());
                        event(c, row, revision, "INTEGRITY_CONFLICT", claim.sequence(), ref);
                    }
                    return null;
                }
                if ("APPLIED".equals(row.text("application"))) {
                    return null;
                }
                update(c,
                        "UPDATE cfa_durable_command SET application='APPLIED',disposition_code='CONTROL_AUTHORITY_"
                        + "ACK',disposition_revision=?,claim_closed=true,claim_closed_at=COALESCE(claim_closed_at,?),"
                        + "claim_close_code=COALESCE(claim_close_code,'AUTHORITY_ACK'),next_delivery_at=NULL,ack_"
                        + "basis='CANCEL_CALL_ACK',ack_delivery_no=?,ack_evidence_ref=? WHERE command_id=?", revision,
                        now, claim.sequence(), evidence.substring(7), claim.commandId());
                event(c, row, revision, "CONTROL_AUTHORITY_ACK", claim.sequence(), evidence);
                return null;
            }
            if (known(row)) {
                return null;
            }
            EffectiveProfile.PgControlRecovery recovery = recovery(row);
            boolean current =
                    claim.sequence() == row.number("delivery_seq")
                    && claim.owner().equals(row.uuid("current_claim_owner"));
            boolean exhausted = current && claim.sequence() >= recovery.maxClaimsPerCommand();
            Instant next = now.plusSeconds(recovery
                .retryBackoffSeconds()
                .get((int) Math.min(claim.sequence() - 1, recovery.retryBackoffSeconds().size() - 1)));
            update(c,
                    "UPDATE cfa_durable_command SET application='UNKNOWN',unknown_ever=true,first_unknown_"
                    + "delivery_no=COALESCE(first_unknown_delivery_no,?),disposition_code=?,disposition_"
                    + "revision=?,claim_closed=claim_closed OR ?,claim_closed_at=CASE WHEN ? THEN COALESCE(claim_"
                    + "closed_at,?) ELSE claim_closed_at END,claim_close_code=CASE WHEN ? THEN COALESCE(claim_"
                    + "close_code,'RECOVERY_LIMIT') ELSE claim_close_code END,next_delivery_at=CASE WHEN ? THEN "
                    + "NULL WHEN ? THEN ? ELSE next_delivery_at END,current_lease_until=CASE WHEN ? THEN "
                    + "GREATEST(current_claimed_at,?) ELSE current_lease_until END WHERE command_id=?", claim.sequence(),
                    exhausted ? "RECOVERY_LIMIT" : unknownCode, revision, exhausted, exhausted, now, exhausted,
                    exhausted, current, next, current, now, claim.commandId());
            event(c, row, revision, exhausted ? "RECOVERY_LIMIT" : unknownCode, claim.sequence(), null);
            return null;
        });
    }

    private void mergePause(Claim claim, RunHoldResult result) {
        protocol.transaction(c -> {
            Row row=lock(c,claim.commandId());
            if(!claim.run().value().equals(row.uuid("delivery_run_id").toString()) || claim.sequence()<1 || claim.sequence()>row.number("delivery_seq")) throw integrity();
            var original=PostgresSessionPauses.delivery(c,settings,protocol.scope(),claim.commandId());
            original.verify(result);
            boolean applied=switch(result.outcome()) {
                case ADDED,RELEASED,CLOSED_BEFORE_ADD -> true;
                case ADD_SUPPRESSED,TERMINAL_PRECLUDED -> false;
            };
            if(known(row) && applied=="APPLIED".equals(row.text("application"))) return null;
            Instant now=PostgresSessionAuthority.now(c);
            long revision=Math.addExact(row.number("session_revision"),1);
            var command=original.original().receipt().commandRef();
            var policy=original.original().policy();
            String policyRef=PostgresSessionMaterials.retain(c,settings,command.scope(),"COMMAND",command.commandId(),ExecutionHoldPolicy.SCHEMA,policy.bytes());
            String requestRef=PostgresSessionMaterials.retain(c,settings,command.scope(),"COMMAND",command.commandId(),RunHoldCommand.SCHEMA,original.request().bytes());
            String resultRef=PostgresSessionMaterials.retain(c,settings,command.scope(),"COMMAND",command.commandId(),RunHoldResult.SCHEMA,result.bytes());
            if(!policyRef.equals(policy.reference()) || !requestRef.equals(original.request().intentDigest()) || !resultRef.equals(result.resultRef())) throw integrity();
            Map<String,Object> body=base(row,revision,now,PostgresSessionPauses.SCHEMA);
            body.remove("turnRef");body.put("target",PostgresSessionPauses.target(original.original().cause()));
            body.put("factSource","CF_RUN_HOLD_RESULT");body.put("operation",claim.kind());
            body.put("deliveryNo",Long.toString(claim.sequence()));body.put("result",applied?"APPLIED":"NOT_APPLIED");
            body.put("native",Map.of("authorityId",protocol.scope(),"policyRef",policyRef,"requestRef",requestRef,"resultRef",resultRef,
                    "transitionId",result.transitionId().toString(),"timelineSequence",Long.toString(result.timelineSequence()),
                    "causeRevision",Long.toString(result.causeRevision()),"outcome",result.outcome().name()));
            String reason=result.outcome()==RunHoldResult.Outcome.ADD_SUPPRESSED?"PAUSE_SUPERSEDED_BEFORE_APPLICATION":"TARGET_TERMINATED_BEFORE_APPLICATION";
            if(!applied) body.put("reason",reason);
            String evidence=retain(c,row,PostgresSessionPauses.SCHEMA,body);
            if(known(row)) {
                if(row.text("integrity_conflict_ref")==null) {
                    Map<String,Object> conflict=base(row,revision,now,"cfa.control-integrity-conflict/1");
                    conflict.put("originalKnownEvidenceRef","sha256:"+row.text("ack_evidence_ref"));conflict.put("contradictingEvidenceRef",evidence);
                    conflict.put("conflictCode","LATE_ACK_CONTRADICTS_KNOWN");
                    String ref=retain(c,row,"cfa.control-integrity-conflict/1",conflict);
                    update(c,"UPDATE cfa_durable_command SET integrity_conflict_ref=?,disposition_revision=? WHERE command_id=?",ref.substring(7),revision,claim.commandId());
                    event(c,row,revision,"INTEGRITY_CONFLICT",claim.sequence(),ref);
                }
                return null;
            }
            String basis=applied?"PAUSE_AUTHORITY_ACK":"PAUSE_AUTHORITY_PRECLUDED";
            update(c,"UPDATE cfa_durable_command SET application=?,disposition_code=?,disposition_revision=?,claim_closed=true,claim_closed_at=COALESCE(claim_closed_at,?),claim_close_code=COALESCE(claim_close_code,'AUTHORITY_ACK'),next_delivery_at=NULL,ack_basis=?,ack_delivery_no=?,ack_evidence_ref=? WHERE command_id=?",
                    applied?"APPLIED":"NOT_APPLIED",applied?basis:reason,revision,now,basis,claim.sequence(),evidence.substring(7),claim.commandId());
            event(c,row,revision,basis,claim.sequence(),evidence);
            return null;
        });
    }

    private void closeNeverClaimed(Connection c, Row row, long revision, Instant now) throws SQLException {
        if (row.text("barrier_evidence_ref") == null) {
            throw integrity();
        }
        Map<String, Object> body = base(row, revision, now, "cfa.control-never-claimed-closure/1");
        body.put("deliverySeq", "0");
        body.put("claimClosed", true);
        body.put("closeReason", "TARGET_TERMINAL_BEFORE_FIRST_CLAIM");
        body.put("terminalTargetEvidenceRef", "sha256:" + row.text("barrier_evidence_ref"));
        String ref = retain(c, row, "cfa.control-never-claimed-closure/1", body);
        update(c,
                "UPDATE cfa_durable_command SET application='NOT_APPLIED',disposition_code='NEVER_CLAIMED_"
                + "CLOSED',disposition_revision=?,claim_closed=true,claim_closed_at=?,claim_close_"
                + "code='TARGET_TERMINAL',next_delivery_at=NULL,ack_basis='NEVER_CLAIMED_TERMINAL',ack_"
                + "evidence_ref=? WHERE command_id=? AND delivery_seq=0 AND NOT claim_closed", revision, now,
                ref.substring(7), row.text("command_id"));
        event(c, row, revision, "NEVER_CLAIMED_CLOSED", 0, ref);
    }

    private void exhaust(Connection c, Row row, long revision, Instant now) throws SQLException {
        update(c,
                "UPDATE cfa_durable_command SET application='UNKNOWN',unknown_ever=true,first_unknown_"
                + "delivery_no=COALESCE(first_unknown_delivery_no,delivery_seq),disposition_code='RECOVERY_"
                + "LIMIT',disposition_revision=?,claim_closed=true,claim_closed_at=?,claim_close_"
                + "code='RECOVERY_LIMIT',next_delivery_at=NULL WHERE command_id=? AND NOT claim_closed", revision, now,
                row.text("command_id"));
        event(c, row, revision, "RECOVERY_LIMIT", row.number("delivery_seq"), null);
    }

    private String ack(Connection c, Row row, Claim claim, ProcessRun result, long revision, Instant now)
            throws SQLException {
        Map<String, Object> body = base(row, revision, now, "cfa.control-authority-ack/1");
        body.put("deliveryNo", Long.toString(claim.sequence()));
        body.put("ackKind", "CANCEL_POSTCONDITION_CONFIRMED");
        body.put("factSource", "CF_ENGINE_CANCEL_ACK");
        ProcessRunTermination t = result.termination();
        Map<String, Object> termination = new LinkedHashMap<>();
        termination.put("kind", t.kind().name());
        termination.put("intentId", t.intentId().toString());
        termination.put("requestedAt", WireScalars.microInstant(t.requestedAt()));
        termination.put("origin", t.origin());
        termination.put("policy", t.policy().mode().name());
        if (t.drainDeadline() != null) {
            termination.put("drainDeadline", WireScalars.microInstant(t.drainDeadline()));
        }
        termination.put("unresolvedAtSeal", t.unresolvedAtSeal().stream().map(UUID::toString).toList());
        body.put("authorityResult",
                Map.of("runId", result.runId().value(), "status", result.status().name(), "termination", termination));
        return retain(c, row, "cfa.control-authority-ack/1", body);
    }

    private Map<String, Object> base(Row row, long revision, Instant now, String schema) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schema", schema);
        body.put("commandRef", Map.of("scope", row.text("scope_ref"), "commandId", row.text("command_id")));
        body.put("turnRef",
                Map.of("sessionRef", Map.of("scope", row.text("scope_ref"), "sessionId", row.text("owner_session_id")),
                        "turnId", row.text("target_turn_id")));
        body.put("execution",
                Map.of("kind", "CF_DURABLE", "runRef",
                        Map.of("transactionDomainRef",
                                ((EffectiveProfile.PgExecution) receipt(row).effectiveProfile().value().execution()).transactionDomainRef(),
                                "runId", row.uuid("delivery_run_id").toString())));
        body.put("observedCut",
                Map.of("scope", row.text("scope_ref"), "revision", Long.toString(revision), "observedAt",
                        WireScalars.microInstant(now)));
        return body;
    }

    private String retain(Connection c, Row row, String schema, Map<String, Object> body) throws SQLException {
        return PostgresSessionMaterials.retain(c, settings, row.text("scope_ref"), "COMMAND", row.text("command_id"),
                schema, PostgresSessionMaterials.canonical(body));
    }

    private void event(Connection c, Row row, long revision, String code, long delivery, String evidence)
            throws SQLException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("commandRef", Map.of("scope", row.text("scope_ref"), "commandId", row.text("command_id")));
        body.put("commandId", row.text("command_id"));
        body.put("code", code);
        body.put("deliveryNo", Long.toString(delivery));
        if (evidence != null) {
            body.put("evidenceRef", evidence);
        }
        byte[] bytes = PostgresSessionMaterials.canonical(body);
        update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?", revision,
                protocol.scope(), row.text("owner_session_id"));
        update(c,
                "INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_"
                + "bytes,fact_digest) VALUES(?,?,?,'CONTROL_OBSERVED',?,?)", protocol.scope(),
                row.text("owner_session_id"), revision, bytes, sha(bytes));
    }

    private boolean permitted(Connection c, Row row) throws SQLException {
        if ("RESPOND".equals(row.text("kind"))) {
            var target = InteractionRef.of(TurnRef.of(SessionRef.of(row.text(
                                            "scope_ref"), row.text("owner_session_id")), row.text("target_turn_id")),
                    row.text("target_interaction_id"));
            return interactions.permitted(actor(row), target, InteractionAction.DELIVER_RESPONSE);
        }
        if (PostgresSessionPauses.isPause(row.text("kind"))) {
            var original=PostgresSessionPauses.delivery(c,settings,protocol.scope(),row.text("command_id"));
            return settings.controls().permits(original.original().input().actor(),"sha256:"+row.text("owner_binding_ref"),TrustedOwner.Action.valueOf(row.text("kind")));
        }
        return settings
            .controls()
            .permits(actor(row), "sha256:" + row.text("owner_binding_ref"), TrustedOwner.Action.CANCEL_TURN);
    }

    private IntentActor actor(Row row) {
        if (!CommandIntentCodec.INTENT_VERSION.equals(row.text("intent_schema"))
                || !sha(row.bytes("intent_bytes")).equals(row.text("intent_digest"))) {
            throw integrity();
        }
        Map<?, ?> intent = JSON.readValue(row.bytes("intent_bytes"), Map.class);
        if (!row.text("intent_schema").equals(intent.get("intentVersion"))
                || !row.text("kind").equals(intent.get("kind"))) {
            throw integrity();
        }
        Map<?, ?> actor = (Map<?, ?>) intent.get("actor");
        if (!actor.keySet().equals(Set.of("issuerId", "subjectId", "kind"))) {
            throw integrity();
        }
        return new IntentActor((String) actor.get("issuerId"), (String) actor.get("subjectId"),
                ActorKind.valueOf((String) actor.get("kind")));
    }

    private EffectiveProfile.PgControlRecovery recovery(Row row) {
        return (EffectiveProfile.PgControlRecovery) receipt(row).effectiveProfile().value().controlRecovery();
    }

    private CommandReceipt receipt(Row row) {
        if (!sha(row.bytes("receipt_bytes")).equals(row.text("receipt_digest"))) {
            throw integrity();
        }
        CommandReceipt receipt = CommandReceiptReader.read(row.bytes("receipt_bytes"));
        if (!receipt.commandRef().commandId().equals(row.text("command_id"))
                || !receipt.commandRef().scope().equals(row.text("scope_ref"))) {
            throw integrity();
        }
        return receipt;
    }

    private static boolean known(Row row) {
        return "APPLIED".equals(row.text("application")) || "NOT_APPLIED".equals(row.text("application"));
    }

    private Row lock(Connection c, String id) throws SQLException {
        Row discovered = one(c,
                "SELECT owner_session_id FROM cfa_durable_command WHERE scope_id=? AND command_id=? AND "
                + "kind IN('CANCEL_TURN','RESPOND','PAUSE_TURN','RESUME_TURN')", protocol.scope(), id);
        protocol.lockHead(c, discovered.text("owner_session_id"));
        Row row = one(c,
                "SELECT c.*,h.owner_binding_ref,h.revision AS session_revision,h.visibility_revision,t."
                + "state AS turn_state,t.barrier_evidence_ref,t.run_id AS binding_run FROM cfa_durable_"
                + "command c JOIN cfa_durable_session_head h ON h.scope_id=c.scope_id AND h.session_id=c."
                + "owner_session_id JOIN cfa_durable_submission t ON t.scope_id=c.scope_id AND t.session_"
                + "id=c.owner_session_id AND t.turn_id=c.target_turn_id WHERE c.scope_id=? AND c.command_id=?"
                + " FOR UPDATE OF c", protocol.scope(), id);
        if (row.uuid("delivery_run_id") == null || !row.uuid("delivery_run_id").equals(row.uuid("binding_run"))) {
            throw integrity();
        }
        return row;
    }

    private static Row one(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw integrity();
                }
                Map<String, Object> values = new HashMap<>();
                for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                    values.put(r.getMetaData().getColumnLabel(i), r.getObject(i));
                }
                return new Row(values);
            }
        }
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            return s.executeUpdate();
        }
    }

    private static void bind(PreparedStatement s, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object v = args[i];
            if (v instanceof Instant t) {
                s.setTimestamp(i + 1, Timestamp.from(t));
            } else if (v instanceof byte[] b) {
                s.setBytes(i + 1, b);
            } else {
                s.setObject(i + 1, v);
            }
        }
    }

    private static String sha(byte[] bytes) {
        return EvidenceDigests.sha256(bytes);
    }

    private static SessionAuthorityException integrity() {
        return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
    }

    private enum DispatchCheck {
        READY,
        AUTHORITY_UNAVAILABLE,
        STALE
    }

    private record ScanCursor(Instant acceptedAt, String commandId) {}

    private record ScanCycle(ScanCursor end, Instant dueThrough) {}

    private record Claim(String commandId, String scope, String session, String turn, ProcessRunId run, long sequence,
            UUID owner, String kind) {}

    private record Row(Map<String, Object> values) {
        String text(String k) {
            Object v = values.get(k);
            return v == null ? null : v.toString();
        }

        long number(String k) {
            return ((Number) values.get(k)).longValue();
        }

        boolean bool(String k) {
            return (Boolean) values.get(k);
        }

        byte[] bytes(String k) {
            return (byte[]) values.get(k);
        }

        UUID uuid(String k) {
            return (UUID) values.get(k);
        }

        Instant instant(String k) {
            return values.get(k) == null ? null : ((Timestamp) values.get(k)).toInstant();
        }
    }
}
