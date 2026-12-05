package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.runtime.*;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises Fork admission through the real evidence codec and deterministic original JDBC facts. */
final class PostgresContextProvenanceRetentionTest {
    static final String RUN="3feb524a-7a88-4a36-b61b-e3252b58199f", REF="a".repeat(64);
    static final Instant AT=Instant.parse("2026-11-17T00:00:00Z");
    static final int COUNT=48;
    static final class Store implements DurableEvidenceStore {
        final Map<String,byte[]> blocks=new HashMap<>();
        public void put(String ref,byte[] bytes){EvidenceDigests.verify(ref,bytes);blocks.putIfAbsent(ref,bytes.clone());}
        public byte[] get(String ref){return Objects.requireNonNull(blocks.get(ref)).clone();}
        public Optional<String> receipt(String run,String effect,String operation,String request){throw new AssertionError();}
        public void confirm(String run,String effect,String operation,String request,String result){throw new AssertionError();}
    }
    @Test void forkSourceAdmissionRetainsOnlyTheRequiredStepIndexWithinAFixedHeap(@TempDir Path directory)throws Exception {
        Path profile=profile(directory),log=directory.resolve("context-provenance.log");
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx192m","-cp",classpath,getClass().getName(),profile.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            boolean finished=process.waitFor(180,TimeUnit.SECONDS);
            if(!finished){process.destroyForcibly();process.waitFor(10,TimeUnit.SECONDS);}
            String output=Files.readString(log);
            assertTrue(finished,output);
            assertEquals(0,process.exitValue(),output);
            assertTrue(output.contains("PASS originals=48 proofs=96"),output);
        } finally {if(process.isAlive())process.destroyForcibly();}
    }
    @Test void laterMalformedOriginalReceiptCannotHideBehindEarlierValidSteps(@TempDir Path directory)throws Exception {
        var fixture=new Fixture(profile(directory),1,COUNT);
        var last=fixture.receipts.get(COUNT-1);
        last.put("request_digest",REF);
        var failure=assertThrows(IllegalStateException.class,fixture::admit);
        assertEquals("Context original provenance mismatch",failure.getMessage());
        assertEquals(COUNT,fixture.proofReads);
    }
    @Test void aNewerSelectedReceiptDoesNotReplaceTheFrozenSourceIndex(@TempDir Path directory)throws Exception {
        var fixture=new Fixture(profile(directory),1,2);
        var original=new ArrayList<>(fixture.receipts);
        fixture.addStep(3,List.of(AgentMessage.system(MessageId.of("later"),"later fact")));
        Map<String,Object> later=fixture.receipts.remove(fixture.receipts.size()-1);
        fixture.afterIndex=()->fixture.receipts.add(later);
        fixture.admit();
        assertEquals(4,fixture.proofReads);
        assertEquals(3,fixture.receipts.size());
        assertEquals(original,fixture.receipts.subList(0,2));
    }
    private static Path profile(Path directory)throws Exception {
        Path target=directory.resolve("profile.json");
        try(var input=PostgresContextProvenanceRetentionTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")){
            Files.write(target,Objects.requireNonNull(input).readAllBytes());
        }
        return target;
    }
    public static void main(String[] args)throws Exception {
        var fixture=new Fixture(Path.of(args[0]),128,COUNT);
        System.out.println("fixtureReady count="+COUNT+" historyChars="+(128*32768)+" encodedBlockBytes="+
                fixture.store.blocks.values().stream().mapToLong(v->v.length).sum());
        fixture.admit();
        if(fixture.proofReads!=COUNT*2)throw new AssertionError("Original proof coverage changed: "+fixture.proofReads);
        System.out.println("PASS originals="+COUNT+" proofs="+fixture.proofReads+" materialReads="+fixture.materialReads+
                " maxHeap="+Runtime.getRuntime().maxMemory());
    }
    static final class Fixture {
        final Store store=new Store();
        final EvidenceDocuments docs=new EvidenceDocuments(store);
        final List<Map<String,Object>> receipts=new ArrayList<>();
        final Map<String,Map<String,Object>> byProof=new HashMap<>(),observations=new HashMap<>();
        final Map<String,Object> head=Map.of("scope_id","domain","session_id","session","command_scope_ref","scope",
                "create_command_id","create","profile_ref",REF);
        final EffectiveProfile profile;
        final SessionContractSettings settings;
        final byte[] create=PostgresSessionMaterials.canonical(Map.of("actor",
                Map.of("issuerId","users","subjectId","owner","kind","HUMAN")));
        int proofReads,materialReads;
        Runnable afterIndex;
        Fixture(Path profilePath,int historyChunks,int count)throws Exception {
            profile=ProfileReaderV1.readEffective(Files.readAllBytes(profilePath),65536);
            settings=new SessionContractSettings(profile,"sha256:"+REF,"context-provenance",1,4,4,
                    release->Optional.empty(),(actor,owner,action)->false);
            var history=new ArrayList<AgentMessage>();
            history.add(AgentMessage.system(MessageId.of("system"),"system"));
            for(int i=0;i<historyChunks;i++)
                history.add(AgentMessage.user(MessageId.of("input-"+i),String.format("%04d",i)+"x".repeat(32764)));
            for(int i=1;i<=count;i++) {
                addStep(i,history);
                history.add(AgentMessage.assistant(MessageId.of("answer-"+i),"answer-"+i,List.of()));
            }
        }
        void addStep(int turn,List<AgentMessage> history) {
            String effect=String.format("00000000-0000-0000-0000-%012d",turn);
            var step=new DurableStepEvidence(1,turn,1,REF,REF,ContributionIdentity.of("provider","1"),"model",
                    Map.of(),AgentObservationCodec.encodeMessages(history),List.of(),List.of(),StepSourceEvidence.NONE);
            String inputRef=docs.save(frame(history,Map.of()));
            var observed=frame(history,step.encode());
            String sourceRef=docs.save(observed);
            String observationRef=docs.save(new DurableAgentProcessActions.Observation(observed,AT));
            String resultRef=docs.save(new DurableAgentContinuation(RUN,sourceRef,DurableAgentContinuation.Route.STEP,
                    EffectRecoveryPlan.manual(),Map.of()));
            String proof=docs.save(new PostgresContextAdoptions.ResultProof(1,PostgresContextAdoptions.SCHEMA,
                    "session","turn",RUN,effect,"materialize",inputRef,observationRef,resultRef,sourceRef,null,true,null));
            var receipt=new HashMap<String,Object>(Map.of("run_id",RUN,"effect_id",effect,"request_digest",inputRef,
                    "result_digest",resultRef,"adoption_ref",proof));
            receipts.add(receipt);byProof.put(proof,receipt);
            observations.put(effect,Map.of("request_digest",inputRef,"result_digest",observationRef));
        }
        void admit()throws Exception {
            var source=SessionRef.of("scope","session");
            var snapshot=new PostgresForkHistory.Snapshot(1,List.of(new PostgresForkHistory.Fact("scope","session",1,
                    RUN,1L,"EMISSION","accepted","sha256:"+REF,5,1)),List.of(),5);
            var owner=new TrustedOwner(new IntentActor("users","owner",ActorKind.HUMAN),"sha256:"+REF,action->true);
            new PostgresContextAdoptions("domain",settings,null).requireForkSources(connection(),
                    new PostgresSessionAuthority.Row(head),snapshot,profile,owner);
        }
        static DurableAgentFrame frame(List<AgentMessage> history,Map<String,Object> step) {
            return new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION,REF,
                    Map.of("messages",AgentObservationCodec.encodeMessages(history)),RUN,"2026-11-17T00:05:00.000000Z",
                    AgentRunLimitsCodec.encode(RunLimits.builder().maxProviderTurns(COUNT).maxInputCharacters(268_435_456).build()),Map.of(),step,Map.of(),Map.of(),Map.of(),
                    false,false,0,Map.of(),0,Map.of(),Map.of(),List.of(),DurableAgentOutcome.active(),
                    new DurableAgentInvocationHistory.Descriptor("session",0,0),"2026-11-17T00:00:00.000000Z",
                    new DurableAgentInteractions(0,Map.of()));
        }
        Connection connection() {
            return proxy(Connection.class,(object,method,args)->{
                if(method.getName().equals("getAutoCommit")||method.getName().equals("isReadOnly"))return false;
                if(!method.getName().equals("prepareStatement"))throw new AssertionError("Connection "+method.getName());
                String sql=(String)args[0];var parameters=new HashMap<Integer,Object>();
                return proxy(PreparedStatement.class,(statement,call,values)->{
                    if(Set.of("setObject","setString","setInt","setLong").contains(call.getName())){
                        parameters.put((Integer)values[0],values[1]);return null;
                    }
                    if(call.getName().equals("close")||call.getName().equals("setQueryTimeout"))return null;
                    if(!call.getName().equals("executeQuery"))throw new AssertionError("Statement "+call.getName());
                    List<Map<String,Object>> rows;
                    if(sql.contains("FROM cfa_durable_content")) {
                        materialReads++;var row=new LinkedHashMap<String,Object>();
                        row.put("content",Objects.requireNonNull(store.blocks.get(parameters.get(2))));
                        row.put("storage_format",PostgresMaterialStorage.PLAINTEXT);row.put("plaintext_schema",null);rows=List.of(row);
                    } else if(sql.startsWith("SELECT intent_bytes,intent_digest")) {
                        rows=List.of(Map.of("intent_bytes",create,"intent_digest",PostgresSessionAuthority.sha(create)));
                    } else if(sql.contains("operation='materialize:result' ORDER BY effect_id")) {
                        if(!Objects.equals(parameters.get(3),4097))throw new AssertionError("Original Step bound changed");
                        rows=new ArrayList<>(receipts);
                    } else if(sql.contains("adoption_ref=? AND operation='materialize:result'")) {
                        proofReads++;
                        if(afterIndex!=null&&proofReads==3){Runnable action=afterIndex;afterIndex=null;action.run();}
                        rows=List.of(Objects.requireNonNull(byProof.get(parameters.get(2))));
                    } else if(sql.contains("operation='materialize'")) {
                        rows=List.of(Objects.requireNonNull(observations.get(parameters.get(3))));
                    } else if(sql.startsWith("SELECT t.turn_id,h.profile_ref")) {
                        rows=List.of(Map.of("turn_id","turn","profile_ref",REF));
                    } else if(sql.startsWith("SELECT turn_id FROM cfa_durable_submission")) {
                        rows=List.of(Map.of("turn_id","turn"));
                    } else if(sql.contains("FROM cfa_durable_session_head"))rows=List.of(head);
                    else throw new AssertionError("Unexpected SQL "+sql);
                    return resultSet(rows);
                });
            });
        }
    }
    static ResultSet resultSet(List<Map<String,Object>> rows) {
        int[] index={-1};var columns=new ArrayList<>(rows.get(0).keySet());
        var metadata=proxy(ResultSetMetaData.class,(object,method,args)->switch(method.getName()){
            case "getColumnCount"->columns.size();
            case "getColumnLabel"->columns.get((Integer)args[0]-1);
            default->throw new AssertionError(method.getName());
        });
        return proxy(ResultSet.class,(object,method,args)->switch(method.getName()){
            case "next"->++index[0]<rows.size();
            case "getMetaData"->metadata;
            case "getObject","getBytes","getString"->rows.get(index[0]).get(args[0] instanceof Integer n?columns.get(n-1):args[0]);
            case "close"->null;
            default->throw new AssertionError(method.getName());
        });
    }
    @SuppressWarnings("unchecked") static <T>T proxy(Class<T> type,InvocationHandler handler) {
        return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler);
    }
}
