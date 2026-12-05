package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.runtime.*;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Fixed-size real evidence decoding probe; JDBC is a deterministic original-receipt fixture. */
final class PostgresChildProvenanceStreamingTest {
    static final String RUN="6b36ad0e-4e41-4700-b0ae-7641fab651e6",REF="a".repeat(64);
    static final Instant AT=Instant.parse("2026-10-29T00:00:00Z");
    static final int COUNT=32;
    static final class Store implements DurableEvidenceStore {
        final Map<String,byte[]> blocks=new HashMap<>();
        public void put(String ref,byte[] bytes){EvidenceDigests.verify(ref,bytes);blocks.putIfAbsent(ref,bytes.clone());}
        public byte[] get(String ref){return Objects.requireNonNull(blocks.get(ref)).clone();}
        public Optional<String> receipt(String r,String e,String o,String q){throw new AssertionError();}
        public void confirm(String r,String e,String o,String q,String v){throw new AssertionError();}
    }
    @Test void longOriginalCollectionHistoryRecoversWithinAFixedHeap(@TempDir Path directory)throws Exception {
        Path profile=profile(directory),log=directory.resolve("child-provenance.log");
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx192m","-cp",classpath,getClass().getName(),profile.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            boolean finished=process.waitFor(120,TimeUnit.SECONDS);
            if(!finished){process.destroyForcibly();process.waitFor(10,TimeUnit.SECONDS);}
            String output=Files.readString(log);
            assertTrue(finished,output);
            assertEquals(0,process.exitValue(),output);
            assertTrue(output.contains("PASS originals=32 queries=65"),output);
        } finally {if(process.isAlive())process.destroyForcibly();}
    }
    @Test void earlierValidCollectionsDoNotHideALaterMalformedReceipt(@TempDir Path directory)throws Exception {
        var fixture=new PostgresChildProvenanceStreamingTest();fixture.prepare(profile(directory),1);
        var corrupted=new HashMap<>(fixture.choices.get(COUNT-1));corrupted.put("request_digest",REF);
        fixture.choices.set(COUNT-1,corrupted);
        var visited=new ArrayList<String>();
        assertThrows(SessionAuthorityException.class,()->fixture.scan(visited));
        assertEquals(COUNT-1,visited.size());
        assertEquals("result-0",visited.get(0));
        assertEquals("result-30",visited.get(visited.size()-1));
    }
    private static Path profile(Path directory)throws Exception {
        Path target=directory.resolve("profile.json");
        try(var input=PostgresChildProvenanceStreamingTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            Files.write(target,Objects.requireNonNull(input).readAllBytes());
        }
        return target;
    }
    public static void main(String[] args)throws Exception {
        var fixture=new PostgresChildProvenanceStreamingTest();fixture.prepare(Path.of(args[0]),128);
        System.out.println("fixtureReady count="+COUNT+" historyChars="+(128*32768)+" encodedBlockBytes="+
                fixture.store.blocks.values().stream().mapToLong(v->v.length).sum());
        var messages=new ArrayList<String>();fixture.scan(messages);
        var expected=new ArrayList<String>();for(int i=0;i<COUNT;i++)expected.add("result-"+i);
        if(!messages.equals(expected))throw new AssertionError("Different original-message order: "+messages);
        if(fixture.queries!=COUNT*2+1)throw new AssertionError("Different receipt traversal: "+fixture.queries);
        System.out.println("PASS originals="+messages.size()+" queries="+fixture.queries+" maxHeap="+Runtime.getRuntime().maxMemory());
    }
    void scan(List<String> messages)throws Exception {
        var consumer=Class.forName("io.github.ohyusu.longo.durable.postgres.PostgresChildSelections$CollectedToolConsumer");
        var method=PostgresChildSelections.class.getDeclaredMethod("visitCollectedTools",Connection.class,
                SessionContractSettings.class,PostgresSessionChildren.LockedOrigin.class,EvidenceDocuments.class,int.class,consumer);
        method.setAccessible(true);
        Object visitor=Proxy.newProxyInstance(consumer.getClassLoader(),new Class<?>[]{consumer},(object,call,values)->{
            messages.add(message(values[0]).id().value());return null;
        });
        invoke(method,null,connection(),settings,parent,new EvidenceDocuments(store),COUNT,visitor);
    }
    static AgentMessage message(Object entry)throws Exception {
        var getter=entry.getClass().getDeclaredMethod("message");getter.setAccessible(true);return (AgentMessage)getter.invoke(entry);
    }
    static Object invoke(Method method,Object receiver,Object...args)throws Exception {
        try{return method.invoke(receiver,args);}catch(InvocationTargetException failure){
            if(failure.getCause() instanceof Error error)throw error;
            if(failure.getCause() instanceof Exception exception)throw exception;
            throw failure;
        }
    }
    final Store store=new Store();
    final List<Map<String,Object>> choices=new ArrayList<>();
    final Map<String,Map<String,Object>> selected=new HashMap<>(),observations=new HashMap<>();
    SessionContractSettings settings;
    PostgresSessionChildren.LockedOrigin parent;
    int queries;
    void prepare(Path profilePath,int historyChunks)throws Exception {
        var profile=EffectiveProfile.withManagedChildSessions(ProfileReaderV1.readEffective(Files.readAllBytes(profilePath),65536),2,4);
        settings=new SessionContractSettings(profile,"sha256:"+REF,"child-budget",1,4,4,
                release->Optional.empty(),(actor,owner,action)->false);
        var session=SessionRef.of("child-budget-scope","session");var turn=TurnRef.of(session,"parent-turn");
        var identity=Map.<String,Object>of("scope_id","child-budget-domain","session_id","session","turn_id","parent-turn",
                "run_id",UUID.fromString(RUN),"definition_id",REF);
        var row=new PostgresSessionAuthority.Row(identity);
        parent=new PostgresSessionChildren.LockedOrigin(turn,row,row,row);
        var docs=new EvidenceDocuments(store);
        var history=new ArrayList<AgentMessage>();history.add(AgentMessage.system(MessageId.of("system"),"system"));
        for(int i=0;i<historyChunks;i++)history.add(AgentMessage.user(MessageId.of("input-"+i),String.format("%04d",i)+"x".repeat(32764)));
        for(int i=0;i<COUNT;i++) {
            String effect=String.format("00000000-0000-0000-0000-%012d",i+1);
            var call=new ToolCall(ToolCallId.of("collect-"+i),"child_collect","{}");
            history.add(AgentMessage.assistant(MessageId.of("assistant-"+i),"",List.of(call)));
            var input=frame(history,call,null);String inputRef=docs.save(input);
            var work=new Work(CommandRef.of(session.scope(),"work-"+i),CommandRef.of(session.scope(),"link-"+i),1,REF,AT.plusSeconds(300),WorkAction.OBSERVE);
            var request=new PostgresChildController.CollectRequest(1,new Origin(1,RUN,inputRef,AT.plusSeconds(300)),work,inputRef,effect,call.id().value(),REF,REF,REF);
            var prepared=new PreparedCollect(1,RUN,inputRef,effect,docs.save(request),AT.plusSeconds(300));
            String choiceRef=docs.save(new CollectChoice(prepared));
            var result=ToolResult.successStructured("original-child-"+i,"{\"value\":"+i+"}");
            var observed=frame(history,call,result);
            String observationRef=docs.save(new DurableAgentProcessActions.Observation(observed,AT));
            var message=AgentMessage.tool(MessageId.of("result-"+i),call.id(),result.payload(),ToolResultFact.from("child_collect",result),Map.of());
            history.add(message);
            String selectedFrame=docs.save(frame(history,call,result));
            String continuation=docs.save(new DurableAgentContinuation(RUN,selectedFrame,DurableAgentContinuation.Route.STEP,EffectRecoveryPlan.reconcile(1,3,java.time.Duration.ofMillis(100),java.time.Duration.ofSeconds(30)),Map.of()));
            String proof=docs.save(new PostgresContextAdoptions.ResultProof(1,"cfa.context-result-adoption/1","session","parent-turn",RUN,effect,"tool",inputRef,observationRef,continuation,null,null,true,null));
            choices.add(Map.of("effect_id",effect,"request_digest",inputRef,"result_digest",choiceRef));
            selected.put(effect,Map.of("result_digest",continuation,"adoption_ref",proof));
            observations.put(effect,Map.of("result_digest",observationRef));
        }
    }
    static DurableAgentFrame frame(List<AgentMessage> messages,ToolCall call,ToolResult result) {
        return new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION,REF,Map.of("messages",AgentObservationCodec.encodeMessages(messages)),
                RUN,"2026-10-29T00:05:00.000000Z",AgentRunLimitsCodec.encode(RunLimits.builder().maxToolCalls(COUNT).build()),Map.of(),Map.of(),
                Map.of(),Map.of(),Map.of(),false,false,0,Map.of(),0,AgentObservationCodec.encodeToolCall(call),
                result==null?Map.of():AgentObservationCodec.encodeToolResult(result),List.of(),DurableAgentOutcome.active(),
                new DurableAgentInvocationHistory.Descriptor("session",0,0),"2026-10-29T00:00:00.000000Z",new DurableAgentInteractions(0,Map.of()));
    }
    Connection connection() {
        return proxy(Connection.class,(object,method,args)->{
            if(!method.getName().equals("prepareStatement"))throw new AssertionError("Connection "+method.getName());
            String sql=(String)args[0];var parameters=new HashMap<Integer,Object>();
            return proxy(PreparedStatement.class,(statement,call,values)->{
                switch(call.getName()) {
                    case "setObject": parameters.put((Integer)values[0],values[1]);return null;
                    case "setQueryTimeout": case "close": return null;
                    case "executeQuery":
                        queries++;List<Map<String,Object>> rows;
                        if(sql.contains("operation='child-collect-prepare'")) {
                            if(!Objects.equals(parameters.get(3),COUNT+1))throw new AssertionError("Original bound changed");
                            rows=choices;
                        } else if(sql.contains("operation='tool:result'"))rows=List.of(Objects.requireNonNull(selected.get(parameters.get(3))));
                        else if(sql.contains("operation='tool'"))rows=List.of(Objects.requireNonNull(observations.get(parameters.get(3))));
                        else throw new AssertionError("Unexpected SQL "+sql);
                        return resultSet(rows);
                    default: throw new AssertionError("Statement "+call.getName());
                }
            });
        });
    }
    static ResultSet resultSet(List<Map<String,Object>> rows) {
        int[] index={-1};
        var columns=new ArrayList<>(rows.get(0).keySet());
        var metadata=proxy(ResultSetMetaData.class,(object,method,args)->switch(method.getName()) {
            case "getColumnCount" -> columns.size();
            case "getColumnLabel" -> columns.get((Integer)args[0]-1);
            default -> throw new AssertionError(method.getName());
        });
        return proxy(ResultSet.class,(object,method,args)->switch(method.getName()) {
            case "next" -> ++index[0]<rows.size();
            case "getMetaData" -> metadata;
            case "getObject" -> rows.get(index[0]).get(args[0] instanceof Integer n?columns.get(n-1):args[0]);
            case "close" -> null;
            default -> throw new AssertionError(method.getName());
        });
    }
    @SuppressWarnings("unchecked") static <T>T proxy(Class<T> type,InvocationHandler handler) {
        return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler);
    }
}
