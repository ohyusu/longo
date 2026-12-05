package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.alibaba.compileflow.durable.api.control.*;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Exact original command/cause joins; the existing command row is the only Longo cause authority. */
final class PostgresSessionPauses {
    static final String SCHEMA = "cfa.turn-pause-application/1";
    static final String ORIGIN_SCHEMA = "cfa.turn-pause-origin/1";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private PostgresSessionPauses() {}

    static boolean isPause(String kind) { return "PAUSE_TURN".equals(kind) || "RESUME_TURN".equals(kind); }
    static String digest(byte[] bytes) { return "sha256:" + EvidenceDigests.sha256(bytes); }
    static Map<String,Object> command(CommandRef ref) { return Map.of("scope",ref.scope(),"commandId",ref.commandId()); }
    static Map<String,Object> turn(TurnRef ref) { return Map.of("sessionRef",Map.of("scope",ref.sessionRef().scope(),"sessionId",ref.sessionRef().sessionId()),"turnId",ref.turnId()); }
    static Map<String,Object> cause(PauseCauseRef ref) { return Map.of("turnRef",turn(ref.turnRef()),"pauseCommandRef",command(ref.pauseCommandRef())); }
    static Map<String,Object> target(PauseCauseRef ref) { return Map.of("kind","PAUSE_CAUSE","turnRef",turn(ref.turnRef()),"causeRef",cause(ref)); }
    static byte[] origin(String executionScope, PauseCauseRef cause) {
        return PostgresSessionMaterials.canonical(Map.of("schema",ORIGIN_SCHEMA,"executionScope",executionScope,"causeRef",cause(cause)));
    }
    static ExecutionHoldPolicy policy(String scope,long maximum) {
        if(maximum<1 || maximum>1024) throw integrity();
        return new ExecutionHoldPolicy(scope,Math.toIntExact(maximum));
    }
    static boolean queuedBlocked(Connection c,String scope,String session,String requestId) throws SQLException {
        try(var s=c.prepareStatement("SELECT EXISTS(SELECT 1 FROM cfa_durable_command p JOIN cfa_durable_submission t ON t.scope_id=p.scope_id AND t.session_id=p.owner_session_id AND t.turn_id=p.target_turn_id WHERE t.scope_id=? AND t.session_id=? AND t.request_id=? AND p.kind='PAUSE_TURN' AND p.queued_pause_active)")) {
            s.setString(1,scope);s.setString(2,session);s.setString(3,requestId);
            try(var r=s.executeQuery()){r.next();return r.getBoolean(1);}
        }
    }
    static long queuedCount(Connection c,String scope,TurnRef turn) throws SQLException {
        Row row=one(c,"SELECT count(*) AS total FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND target_turn_id=? AND kind='PAUSE_TURN' AND queued_pause_active",scope,turn.sessionRef().sessionId(),turn.turnId());
        return row.number("total");
    }
    static IntentActor originalActor(Connection c,String scope,String commandId) throws SQLException {
        return original(c,scope,commandId).input().actor();
    }
    static Original original(Connection c,String scope,String id) throws SQLException {
        Row row=one(c,"SELECT c.*,h.max_session_pause_causes,h.command_scope_ref,t.run_id AS original_run_id FROM cfa_durable_command c JOIN cfa_durable_session_head h ON h.scope_id=c.scope_id AND h.session_id=c.owner_session_id JOIN cfa_durable_submission t ON t.scope_id=c.scope_id AND t.session_id=c.owner_session_id AND t.turn_id=c.target_turn_id WHERE c.scope_id=? AND c.command_id=?",scope,id);
        try {
            if(!isPause(row.text("kind")) || !CommandIntentCodec.INTENT_VERSION.equals(row.text("intent_schema"))
                || !EvidenceDigests.sha256(row.bytes("intent_bytes")).equals(row.text("intent_digest"))
                || !EvidenceDigests.sha256(row.bytes("receipt_bytes")).equals(row.text("receipt_digest"))) throw integrity();
            CommandReceipt receipt=CommandReceiptReader.read(row.bytes("receipt_bytes"));
            if(!(receipt.result() instanceof CommandReceipt.PauseCauseTargeted targeted)
                || !receipt.commandRef().equals(CommandRef.of(row.text("scope_ref"),id))
                || !receipt.kind().name().equals(row.text("kind")) || receipt.admittedRevision()!=row.number("admitted_revision")
                || !receipt.acceptedAt().equals(row.instant("accepted_at")) || !receipt.intentFingerprint().digest().equals("sha256:"+row.text("intent_digest"))
                || !receipt.effectiveProfile().digest().equals("sha256:"+row.text("profile_ref"))
                || !ManagedProfileCapabilities.pause(receipt.effectiveProfile())
                || receipt.effectiveProfile().value().limits().session().maxSessionPauseCauses()!=row.number("max_session_pause_causes")) throw integrity();
            PauseCauseRef cause=targeted.causeRef();
            if(!targeted.turnRef().equals(cause.turnRef()) || !cause.turnRef().equals(TurnRef.of(SessionRef.of(row.text("scope_ref"),row.text("owner_session_id")),row.text("target_turn_id")))
                || !cause.pauseCommandRef().commandId().equals(row.text("pause_cause_command_id")) || !row.text("scope_ref").equals(row.text("command_scope_ref"))) throw integrity();
            Map<?,?> parsed=JSON.readValue(row.bytes("intent_bytes"),Map.class);
            Map<?,?> actor=(Map<?,?>)parsed.get("actor");
            IntentActor identity=new IntentActor((String)actor.get("issuerId"),(String)actor.get("subjectId"),ActorKind.valueOf((String)actor.get("kind")));
            Map<?,?> request=(Map<?,?>)parsed.get("request");
            CommandIntentInput input="PAUSE_TURN".equals(row.text("kind"))
                ? new PauseTurn(cause.turnRef(),identity,new PauseTurnRequest((String)request.get("reason")),Optional.empty())
                : new ResumeTurn(cause.turnRef(),identity,new ResumeTurnRequest(cause),Optional.empty());
            if(!Arrays.equals(CommandIntentCodec.encode(input).bytes(),row.bytes("intent_bytes"))) throw integrity();
            byte[] origin=origin(scope,cause);
            if(!digest(origin).equals("sha256:"+row.text("pause_origin_ref"))) throw integrity();
            return new Original(row,receipt,input,cause,origin,policy(scope,row.number("max_session_pause_causes")));
        } catch(SessionAuthorityException failure) { throw failure; }
        catch(RuntimeException malformed) { throw integrity(); }
    }
    static NativeDelivery delivery(Connection c,SessionContractSettings settings,String scope,String id) throws SQLException {
        Original original=original(c,scope,id);
        Original pause=original.receipt().kind()==CommandReceipt.Kind.PAUSE_TURN ? original : original(c,scope,original.cause().pauseCommandRef().commandId());
        if(pause.receipt().kind()!=CommandReceipt.Kind.PAUSE_TURN || !pause.cause().equals(original.cause())
            || !pause.input().actor().equals(original.input().actor())
            || !Objects.equals(original.row().uuid("delivery_run_id"),original.row().uuid("original_run_id"))
            || !Objects.equals(pause.row().uuid("delivery_run_id"),original.row().uuid("delivery_run_id"))
            || original.row().uuid("delivery_run_id")==null
            || original.receipt().kind()==CommandReceipt.Kind.RESUME_TURN && !id.equals(pause.row().text("pause_release_command_id"))) throw integrity();
        verifyRetained(c,settings,original);
        if(original!=pause) verifyRetained(c,settings,pause);
        var hold=new RunHoldRef(new ProcessRunId(original.row().uuid("delivery_run_id").toString()),scope,
            new ExternalControlRef(original.cause().pauseCommandRef().scope(),original.cause().pauseCommandRef().commandId()));
        IntentActor actor=original.input().actor();
        byte[] actorBytes=PostgresSessionMaterials.canonical(Map.of("issuerId",actor.issuerId(),"subjectId",actor.subjectId(),"kind",actor.kind().name()));
        RunHoldCommand request=new RunHoldCommand(hold,new ExternalControlRef(original.receipt().commandRef().scope(),id),
            original.input() instanceof PauseTurn ? RunHoldCommand.Operation.ADD : RunHoldCommand.Operation.RELEASE,
            digest(original.origin()),new AuditPrincipal("cfa."+EvidenceDigests.sha256(actorBytes)),
            original.input() instanceof PauseTurn add ? add.request().reason() : "Release original USER pause cause");
        return new NativeDelivery(original,request);
    }
    private static void verifyRetained(Connection c,SessionContractSettings settings,Original original) throws SQLException {
        requireRoot(c,settings,original.receipt().commandRef(),CommandIntentCodec.INTENT_VERSION,original.row().bytes("intent_bytes"));
        requireRoot(c,settings,original.receipt().commandRef(),"cfa.command-receipt/1",original.row().bytes("receipt_bytes"));
        requireRoot(c,settings,original.receipt().commandRef(),ORIGIN_SCHEMA,original.origin());
    }
    private static void requireRoot(Connection c,SessionContractSettings settings,CommandRef command,String schema,byte[] bytes) throws SQLException {
        String ref=digest(bytes);
        Row row=one(c,"SELECT count(*) AS total FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? AND owner_kind='COMMAND' AND owner_id=? AND digest=? AND schema_id=?",settings.storageNamespaceRef(),command.scope(),command.commandId(),ref.substring(7),schema);
        if(row.number("total")!=1 || !Arrays.equals(bytes,PostgresSessionMaterials.read(c,settings,ref,schema))) throw integrity();
    }
    static TurnPauseResponse state(Connection c,PostgresDurableAgentApplication application,String scope,TurnRef turn,ReadCut cut,long maximum) throws SQLException {
        Row row=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",scope,turn.sessionRef().sessionId(),turn.turnId());
        if(row.uuid("run_id")!=null) {
            RunHoldState state;
            try { state=application.sessionHoldState(c,new ProcessRunId(row.uuid("run_id").toString())); }
            catch(RuntimeException | SQLException unavailable) { throw new SessionAuthorityException(SessionAuthorityException.Reason.OBSERVATION_UNAVAILABLE); }
            if(!state.policy().equals(policy(scope,maximum))) throw integrity();
            List<PauseCauseRef> causes=new ArrayList<>();
            for(RunHoldRef nativeCause:state.activeCauses()) {
                if(!nativeCause.runId().equals(state.runId()) || !nativeCause.authorityId().equals(scope) || !nativeCause.cause().scope().equals(turn.sessionRef().scope())) throw integrity();
                Original original=original(c,scope,nativeCause.cause().commandId());
                if(original.receipt().kind()!=CommandReceipt.Kind.PAUSE_TURN || !original.cause().turnRef().equals(turn)
                    || !row.uuid("run_id").equals(original.row().uuid("delivery_run_id"))) throw integrity();
                causes.add(original.cause());
            }
            return new TurnPauseResponse(cut,turn,TurnPauseResponse.Gate.valueOf(state.gate().name()),causes,state.systemBlocked(),
                new TurnPauseResponse.Source(TurnPauseResponse.Source.Kind.CF_RUN,state.causeRevision(),state.observedAt(),state.stateRef(),Optional.of(TurnView.ExecutionRef.durable(state.runId().value()))));
        }
        List<PauseCauseRef> causes=new ArrayList<>();
        try(var s=c.prepareStatement("SELECT command_id FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND target_turn_id=? AND kind='PAUSE_TURN' AND queued_pause_active ORDER BY command_id")) {
            s.setString(1,scope);s.setString(2,turn.sessionRef().sessionId());s.setString(3,turn.turnId());
            try(var r=s.executeQuery()){while(r.next()) causes.add(original(c,scope,r.getString(1)).cause());}
        }
        TurnPauseResponse.Gate gate="TERMINAL".equals(row.text("state")) ? TurnPauseResponse.Gate.TERMINAL : causes.isEmpty() ? TurnPauseResponse.Gate.OPEN : TurnPauseResponse.Gate.PAUSED;
        Map<String,Object> body=new LinkedHashMap<>();
        body.put("schema","cfa.queued-turn-pause-state/1");body.put("executionScope",scope);body.put("turnRef",turn(turn));
        body.put("policyRef",policy(scope,maximum).reference());body.put("causeRevision",Long.toString(row.number("pause_revision")));
        body.put("systemControlRevision","0");body.put("systemBlocked",false);body.put("gate",gate.name());body.put("activeCauses",causes.stream().map(PostgresSessionPauses::cause).toList());
        body.put("ordinaryRunInFlight","0");body.put("ordinaryDispatches","0");
        if(gate==TurnPauseResponse.Gate.TERMINAL) {
            body.put("terminalKind",row.text("rejection_reason"));body.put("terminalAt",WireScalars.microInstant(row.instant("terminal_barrier_at")));
        }
        String ref=digest(PostgresSessionMaterials.canonical(body));
        return new TurnPauseResponse(cut,turn,gate,causes,false,new TurnPauseResponse.Source(TurnPauseResponse.Source.Kind.SESSION_AUTHORITY,row.number("pause_revision"),PostgresSessionAuthority.now(c),ref,Optional.empty()));
    }
    record Original(Row row,CommandReceipt receipt,CommandIntentInput input,PauseCauseRef cause,byte[] origin,ExecutionHoldPolicy policy) {}
    record NativeDelivery(Original original,RunHoldCommand request) {
        void verify(RunHoldResult result) {
            if(!result.hold().equals(request.hold()) || !result.command().equals(request.command()) || result.operation()!=request.operation()
                || !result.intentDigest().equals(request.intentDigest())) throw integrity();
        }
    }
    record Row(Map<String,Object> values) {
        String text(String name){Object value=values.get(name);return value==null?null:value.toString();}
        long number(String name){return ((Number)values.get(name)).longValue();}
        byte[] bytes(String name){return (byte[])values.get(name);}
        UUID uuid(String name){return (UUID)values.get(name);}
        Instant instant(String name){Object value=values.get(name);return value==null?null:((Timestamp)value).toInstant();}
    }
    private static Row one(Connection c,String sql,Object...args) throws SQLException {
        try(var s=c.prepareStatement(sql)){s.setQueryTimeout(10);for(int i=0;i<args.length;i++) s.setObject(i+1,args[i]);try(var r=s.executeQuery()){
            if(!r.next()) throw integrity();Map<String,Object> values=new HashMap<>();for(int i=1;i<=r.getMetaData().getColumnCount();i++) values.put(r.getMetaData().getColumnLabel(i),r.getObject(i));
            if(r.next()) throw integrity();return new Row(values);
        }}
    }
    static SessionAuthorityException integrity(){return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
}
