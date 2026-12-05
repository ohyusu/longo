package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.session.*;
import java.sql.*;
import java.util.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;

/** Original parent-command transaction participant. No command, Run or identity exists outside it. */
final class PostgresSessionForks {
    record Prepared(ForkSource source,PostgresForkHistory.Snapshot history,List<String> excludedCommands) {
        Prepared { excludedCommands=List.copyOf(excludedCommands); }
    }
    private PostgresSessionForks() {}

    static Prepared prepare(Connection c,String domain,SessionContractSettings settings,Row source,
            ForkSessionRequest request,EffectiveProfile target) throws SQLException {
        var limits=target.value().limits().forks().orElseThrow(()->fail(SessionAuthorityException.Reason.UNSUPPORTED));
        long retained;
        List<String> excluded=List.of();
        if(request.selection() instanceof ForkSessionRequest.Prefix prefix)retained=prefix.historyHead();
        else {
            var replace=(ForkSessionRequest.ReplaceTurn)request.selection();
            if(source.number("head_position")!=replace.expectedSourceHistoryHead()||source.number("revision")!=replace.expectedSourceRevision())throw precondition();
            Row turn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",domain,request.source().sessionId(),replace.turn().turnId());
            // Queued input has an original SUBMIT even though it has not produced an INPUT history fact.
            if(count(c,"SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND queue_sequence>?",domain,request.source().sessionId(),turn.number("queue_sequence"))!=0)throw precondition();
            if(!"TERMINAL".equals(turn.text("state"))||turn.value("input_position")==null||turn.value("barrier_evidence_ref")==null||turn.value("publication_history_head")==null
                    ||turn.number("publication_history_head")!=source.number("head_position"))throw precondition();
            requireSettled(c,domain,settings,request.source());
            retained=turn.number("input_position")-1;
            var actual=rows(c,"SELECT command_id,target_turn_id,kind FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND admitted_revision>=? ORDER BY admitted_revision,command_id",domain,request.source().sessionId(),turn.number("bound_revision"));
            var commands=new ArrayList<String>();commands.add(turn.text("submit_command_id"));
            for(Row command:actual) {
                if(!turn.text("turn_id").equals(command.text("target_turn_id")))throw precondition();
                if(!commands.contains(command.text("command_id")))commands.add(command.text("command_id"));
            }
            // Independent background adoption/notifications after A's original boundary must not disappear.
            if(count(c,"SELECT count(*) FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? AND origin_turn_id<>? AND (recorded_at>=? OR execution IN('QUEUED','RUNNING'))",domain,request.source().sessionId(),turn.text("turn_id"),turn.instant("bound_at"))!=0
                    ||count(c,"SELECT count(*) FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id<>? AND admitted_revision>=?",domain,request.source().sessionId(),turn.text("turn_id"),turn.number("bound_revision"))!=0)throw precondition();
            excluded=List.copyOf(commands);
        }
        if(retained>source.number("head_position"))throw fail(SessionAuthorityException.Reason.INVALID_HISTORY_HEAD);
        PostgresForkHistory.Snapshot snapshot=PostgresForkHistory.capture(c,domain,settings,request.source(),retained);
        if(snapshot.depth()>limits.maxDepth()||snapshot.facts().size()>limits.maxSourceFacts()||snapshot.messages().size()>limits.maxSourceMessages()||snapshot.bytes()>limits.maxSourceBytes())throw fail(SessionAuthorityException.Reason.CAPACITY_EXCEEDED);
        return new Prepared(ForkSource.of(request.source(),request.selection(),source.number("head_position"),source.number("revision"),retained),snapshot,excluded);
    }
    private static void requireSettled(Connection c,String domain,SessionContractSettings settings,SessionRef source)throws SQLException {
        if(count(c,"SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND state<>'TERMINAL'",domain,source.sessionId())!=0
                ||count(c,"SELECT count(*) FROM cfa_durable_admission WHERE scope_id=? AND session_id=? AND released_at IS NULL",domain,source.sessionId())!=0
                ||count(c,"SELECT count(*) FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? AND execution IN('QUEUED','RUNNING')",domain,source.sessionId())!=0
                ||count(c,"SELECT count(*) FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND adoption_ref IS NULL AND settlement_ref IS NULL AND closure_ref IS NULL",domain,source.sessionId())!=0
                ||count(c,"SELECT count(*) FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND NOT claim_closed",domain,source.sessionId())!=0
                ||count(c,"SELECT count(*) FROM cfa_durable_inbox WHERE tenant=? AND NOT resolved AND ((scope_id=? AND session_id=?) OR(context_scope_id=? AND context_session_id=?) OR(child_scope_id=? AND child_session_id=?))",settings.storageNamespaceRef(),domain,source.sessionId(),domain,source.sessionId(),domain,source.sessionId())!=0)throw precondition();
    }
    static void publish(Connection c,String domain,SessionContractSettings settings,SessionRef target,
            CommandReceipt receipt,CanonicalMaterial intent,Prepared prepared)throws SQLException {
        String history=PostgresForkHistory.retain(c,domain,settings,target,prepared.history());
        String manifest=PostgresSessionMaterials.retain(c,settings,target.scope(),"SESSION",target.sessionId(),PostgresForkHistory.SOURCE,
                PostgresForkHistory.sourceMaterial(prepared.source().viewRef(),history));
        byte[] payload=PostgresForkHistory.genesis(manifest);
        update(c,"INSERT INTO cfa_durable_session_fact(scope_id,session_id,position,origin_kind,request_id,canonical_intent,schema_id,payload,digest) VALUES(?,?,1,'MUTATION',?,?,?,?,?)",domain,target.sessionId(),receipt.commandRef().commandId(),intent.bytes(),PostgresForkHistory.GENESIS,payload,sha(payload));
        update(c,"UPDATE cfa_durable_session_head SET head_position=1 WHERE scope_id=? AND session_id=? AND head_position=0",domain,target.sessionId());
        var source=prepared.source();
        String view=PostgresSessionMaterials.retain(c,settings,target.scope(),"SESSION",target.sessionId(),"cfa.fork-source-view/1",io.github.ohyusu.longo.api.wire.ForkCodec.sourceView(source).bytes());
        if(!view.equals(source.viewRef()))throw fail(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
        String exclusion=PostgresSessionMaterials.retain(c,settings,target.scope(),"SESSION",target.sessionId(),"cfa.pg-fork-exclusion/1",PostgresSessionMaterials.canonical(Map.of("schema","cfa.pg-fork-exclusion/1","commandIds",prepared.excludedCommands())));
        update(c,"INSERT INTO cfa_durable_session_fork(scope_id,session_id,fork_command_id,source_scope_ref,source_session_id,source_history_head,source_revision,retained_history_head,manifest_ref,source_view_ref,exclusion_ref,depth) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",domain,target.sessionId(),receipt.commandRef().commandId(),source.source().scope(),source.source().sessionId(),source.sourceHistoryHead(),source.sourceRevision(),source.retainedHistoryHead(),manifest.substring(7),view.substring(7),exclusion.substring(7),prepared.history().depth());
        var originalSources=new LinkedHashSet<SessionRef>();originalSources.add(source.source());prepared.history().facts().forEach(f->originalSources.add(f.source()));
        for(SessionRef origin:originalSources) {
            Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=?",domain,origin.sessionId(),origin.scope());
            update(c,"INSERT INTO cfa_durable_fork_source_dependency(scope_id,session_id,source_scope_ref,source_session_id,source_release_ref) VALUES(?,?,?,?,?)",domain,target.sessionId(),origin.scope(),origin.sessionId(),head.text("release_ref"));
            retainOriginalRoots(c,domain,settings,target,origin,prepared.history());
        }
    }
    private static void retainOriginalRoots(Connection c,String domain,SessionContractSettings settings,SessionRef target,SessionRef origin,PostgresForkHistory.Snapshot history)throws SQLException {
        // Only retained original Runs contribute Turn evidence. Suffix Turns are not Fork dependencies.
        var runs=new LinkedHashSet<String>();history.facts().stream().filter(f->f.source().equals(origin)).forEach(f->runs.add(f.runId()));
        for(String run:runs)for(Row root:rows(c,"SELECT DISTINCT r.digest,r.schema_id FROM cfa_durable_material_root r JOIN cfa_durable_submission t ON t.turn_id=r.owner_id AND t.scope_id=? AND t.session_id=? AND t.run_id=? WHERE r.tenant=? AND r.scope_ref=? AND r.owner_kind='TURN' ORDER BY r.digest,r.schema_id",domain,origin.sessionId(),UUID.fromString(run),settings.storageNamespaceRef(),origin.scope())) {
            byte[] bytes=PostgresSessionMaterials.read(c,settings,"sha256:"+root.text("digest"),root.text("schema_id"));
            PostgresSessionMaterials.retain(c,settings,target.scope(),"SESSION",target.sessionId(),root.text("schema_id"),bytes);
        }
    }
    private static SessionAuthorityException precondition(){return fail(SessionAuthorityException.Reason.NOT_QUIESCENT);}
}
