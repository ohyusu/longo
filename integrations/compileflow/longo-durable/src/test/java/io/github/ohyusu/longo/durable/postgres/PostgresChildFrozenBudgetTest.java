package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentInteractions;
import io.github.ohyusu.longo.durable.protocol.DurableAgentOutcome;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Exercises the actual receipt queries after selectResult has verified the observed frame's original budget. */
class PostgresChildFrozenBudgetTest {
    private static final String RUN="6b36ad0e-4e41-4700-b0ae-7641fab651e6",REF="a".repeat(64);

    @Test void childOnlyParentWithoutConfigurationQueriesItsOriginalToolBudget() throws Exception {
        var selections=selections();
        for(int toolBound:List.of(1,7)) {
            var query=new Query("child-collect-prepare",0);
            var frame=frame(RunLimits.builder().maxToolCalls(toolBound).build(),false);
            assertEquals(List.of(),inherited(selections,query.connection(),frame));
            assertEquals(toolBound+1,query.limit.get());
            assertEquals(1,query.executions.get());
        }
    }

    @Test void extraChildReceiptsCannotExpandTheOriginalToolBudget() throws Exception {
        var selections=selections();
        var query=new Query("child-collect-prepare",2);
        var frame=frame(RunLimits.builder().maxToolCalls(1).build(),false);
        var failure=assertThrows(SessionAuthorityException.class,()->inherited(selections,query.connection(),frame));
        assertEquals(SessionAuthorityException.Reason.INTEGRITY_FAILURE,failure.reason());
        assertEquals(2,query.limit.get());
        assertEquals(1,query.executions.get());
    }

    @Test void compactedStepRecoveryCannotExpandTheOriginalProviderBudgetWithoutConfiguration() throws Exception {
        var selections=selections();
        var query=new Query("materialize:result",3);
        var frame=frame(RunLimits.builder().maxProviderTurns(2).build(),true);
        var failure=assertThrows(SessionAuthorityException.class,()->originalStep(selections,query.connection(),frame));
        assertEquals(SessionAuthorityException.Reason.INTEGRITY_FAILURE,failure.reason());
        assertEquals(3,query.limit.get());
        assertEquals(1,query.executions.get());
    }

    @Test void compactedStepWithoutAnOriginalSelectedReceiptRejects() throws Exception {
        var selections=selections();
        var query=new Query("materialize:result",0);
        var frame=frame(RunLimits.builder().maxProviderTurns(2).build(),true);
        var failure=assertThrows(SessionAuthorityException.class,()->originalStep(selections,query.connection(),frame));
        assertEquals(SessionAuthorityException.Reason.INTEGRITY_FAILURE,failure.reason());
        assertEquals(3,query.limit.get());
        assertEquals(1,query.executions.get());
    }

    private static PostgresChildSelections selections() throws Exception {
        EffectiveProfile base;
        try(var input=PostgresChildFrozenBudgetTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            assertNotNull(input);base=ProfileReaderV1.readEffective(input.readAllBytes(),65536);
        }
        var profile=EffectiveProfile.withManagedChildSessions(base,2,4);
        assertEquals(List.of(EffectiveProfile.Capability.CHILD_SESSIONS),profile.value().capabilities());
        assertEquals(0,profile.value().limits().session().maxSessionUpdates());
        assertFalse(profile.value().supports(EffectiveProfile.Capability.TURN_PUBLICATION));
        var settings=new SessionContractSettings(profile,"sha256:"+REF,"child-budget",1,4,4,
                release->Optional.empty(),(actor,owner,action)->false);
        return new PostgresChildSelections(null,settings,null);
    }

    @SuppressWarnings("unchecked")
    private static DurableAgentFrame frame(RunLimits limits,boolean compacted) throws Exception {
        Map<String,Object> step;
        List<Map<String,Object>> originalMessages;
        try(var input=PostgresChildFrozenBudgetTest.class.getResourceAsStream("/child/run05-compacted-steps.json")) {
            assertNotNull(input);
            var vector=JsonMapper.builder().build().readValue(input,Map.class);
            var entries=(List<Map<String,Object>>)vector.get("entries");
            var original=(Map<String,Object>)entries.stream().filter(e->"materialize:result".equals(e.get("operation"))).findFirst().orElseThrow().get("currentStep");
            // A compacted Step still retains the original nonempty committed Run transcript.
            originalMessages=AgentObservationCodec.encodeMessages(AgentObservationCodec.decodeMessages(original.get("conversation")));
            String operation=compacted?"provider:result":"materialize:result";
            step=(Map<String,Object>)entries.stream().filter(e->operation.equals(e.get("operation"))).findFirst().orElseThrow().get("currentStep");
        }
        return new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION,REF,Map.of("messages",originalMessages),
                RUN,"2026-10-29T00:05:00.000000Z",AgentRunLimitsCodec.encode(limits),Map.of(),step,
                Map.of(),Map.of(),Map.of(),false,false,0,Map.of(),0,Map.of(),Map.of(),List.of(),
                DurableAgentOutcome.active(),new DurableAgentInvocationHistory.Descriptor("session",0,0),
                "2026-10-29T00:00:00.000000Z",new DurableAgentInteractions(0,Map.of()));
    }

    private static Object inherited(PostgresChildSelections selections,Connection c,DurableAgentFrame frame) throws Exception {
        var method=PostgresChildSelections.class.getDeclaredMethod("inherited",Connection.class,
                PostgresSessionChildren.LockedOrigin.class,EvidenceDocuments.class,PostgresManagedRuntime.Origin.class,
                DurableAgentFrame.class,DurableAgentFrame.class);
        method.setAccessible(true);
        return invoke(method,selections,c,lockedOrigin(frame),null,withoutConfiguration(),frame,frame);
    }

    private static Object originalStep(PostgresChildSelections selections,Connection c,DurableAgentFrame frame) throws Exception {
        var method=PostgresChildSelections.class.getDeclaredMethod("originalStep",Connection.class,
                PostgresSessionChildren.LockedOrigin.class,EvidenceDocuments.class,PostgresManagedRuntime.Origin.class,
                DurableAgentFrame.class);
        method.setAccessible(true);
        return invoke(method,selections,c,lockedOrigin(frame),null,withoutConfiguration(),frame);
    }

    private static PostgresSessionChildren.LockedOrigin lockedOrigin(DurableAgentFrame frame) {
        var session=io.github.ohyusu.longo.api.session.SessionRef.of("child-budget-scope",frame.invocationHistory().sessionId());
        var parent=io.github.ohyusu.longo.api.session.TurnRef.of(session,"parent-turn");
        var identity=new LinkedHashMap<String,Object>();
        identity.put("scope_id","child-budget-domain");
        identity.put("session_id",session.sessionId());
        identity.put("turn_id",parent.turnId());
        identity.put("run_id",UUID.fromString(frame.agentRunId()));
        identity.put("request_id","parent-request");
        identity.put("submit_command_id","parent-submit");
        identity.put("definition_id",frame.bindingDigest());
        var turn=new LinkedHashMap<>(identity);turn.put("state","BOUND");
        var head=new PostgresSessionAuthority.Row(Map.of("scope_id","child-budget-domain",
                "session_id",session.sessionId(),"command_scope_ref",session.scope(),"definition_digest",frame.bindingDigest()));
        return new PostgresSessionChildren.LockedOrigin(parent,head,
                new PostgresSessionAuthority.Row(Map.copyOf(turn)),new PostgresSessionAuthority.Row(Map.copyOf(identity)));
    }

    private static PostgresManagedRuntime.Origin withoutConfiguration() {
        // The upstream origin join has already verified the frame; a Child-only Session has no configuration.
        return new PostgresManagedRuntime.Origin(null,null,"sha256:" + "a".repeat(64),null,null,null,Optional.empty());
    }

    private static Object invoke(java.lang.reflect.Method method,Object target,Object...args) throws Exception {
        try{return method.invoke(target,args);}
        catch(InvocationTargetException failure){if(failure.getCause() instanceof Exception cause)throw cause;throw failure;}
    }

    private static final class Query {
        final String operation;final int rowCount;
        final AtomicInteger limit=new AtomicInteger(),executions=new AtomicInteger();
        Query(String operation,int rowCount){this.operation=operation;this.rowCount=rowCount;}
        Connection connection() {
            return proxy(Connection.class,(object,method,args)->{
                if(!method.getName().equals("prepareStatement"))throw new AssertionError("Unexpected connection call "+method.getName());
                String sql=(String)args[0];
                assertTrue(sql.contains("operation='"+operation+"'"));
                assertTrue(sql.endsWith("ORDER BY effect_id LIMIT ?"));
                return proxy(PreparedStatement.class,(statement,call,parameters)->{
                    if(call.getName().equals("setObject")) {
                        if((Integer)parameters[0]==2)assertEquals(RUN,parameters[1]);
                        if((Integer)parameters[0]==3)limit.set(((Number)parameters[1]).intValue());
                        return null;
                    }
                    if(call.getName().equals("setQueryTimeout")||call.getName().equals("close"))return null;
                    if(!call.getName().equals("executeQuery"))throw new AssertionError("Unexpected statement call "+call.getName());
                    executions.incrementAndGet();assertTrue(limit.get()>0);
                    var index=new AtomicInteger();
                    var metadata=proxy(ResultSetMetaData.class,(unused,read,keys)->switch(read.getName()){
                        case "getColumnCount"->1;case "getColumnLabel"->"result_digest";
                        default->throw new AssertionError("Unexpected metadata call "+read.getName());
                    });
                    return proxy(ResultSet.class,(cursor,read,keys)->switch(read.getName()){
                        case "next"->index.getAndIncrement()<rowCount;case "getMetaData"->metadata;
                        case "getObject"->REF;case "close"->null;
                        default->throw new AssertionError("Unexpected cursor call "+read.getName());
                    });
                });
            });
        }
    }

    private static <T>T proxy(Class<T> type,InvocationHandler handler){
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler));
    }
}
