package io.github.ohyusu.longo.durable.evidence;

import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence.AcceptedOutcome;
import io.github.ohyusu.longo.protocol.runtime.*;
import java.lang.reflect.*;
import java.security.MessageDigest;
import java.sql.*;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class PostgresManagedModelBudgetTest {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final Instant DEADLINE=Instant.parse("2026-01-01T00:00:00.123456789Z");
    private static final RunLimits LIMITS=RunLimits.defaults();
    private static final String BINDING="a".repeat(64), ADMISSION="11111111-1111-1111-1111-111111111111";
    @Test void existingLogicalAllowWinsBeforeClockCancellationOrNewPhysicalObservation() {
        var f=new Fixture();f.selected=true;
        var outcome=f.store.selectedOutcome(BINDING,context(DEADLINE,LIMITS));
        assertEquals(AgentMessage.assistant(MessageId.of("m"),"winner",List.of()),outcome.orElseThrow().response().orElseThrow().message());
        assertEquals(List.of("lock","budget","selected","commit"),f.events);
        var conflicting=new AcceptedOutcome(Optional.empty(),Optional.of("new-error"),DEADLINE.plusSeconds(10));
        assertEquals(outcome.orElseThrow(),f.store.selectOutcome(BINDING,context(DEADLINE,LIMITS),conflicting));
        assertEquals(0,f.clockReads);assertEquals(0,f.writes);
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, f.isolation, "Borrowed isolation is restored after both reads");
    }
    @Test void existingLogicalRefusalAlsoWinsAndRetainsOriginalUsageAndTime() {
        var f=new Fixture();f.selected=true;f.reason="budget.output-characters";
        var value=f.store.selectedOutcome(BINDING,context(DEADLINE,LIMITS)).orElseThrow();
        assertEquals(Optional.of(f.reason),value.failureCode());assertEquals(ModelUsage.tokens(2,3),value.usage());
        assertEquals(DEADLINE.minusSeconds(1).truncatedTo(ChronoUnit.MICROS),value.observedAt());
    }
    @Test void exactRequestBindingAndFullRunLimitsMustMatchEvenForRecovery() {
        var f=new Fixture();f.selected=true;
        assertThrows(IllegalStateException.class,()->f.store.selectedOutcome("b".repeat(64),context(DEADLINE,LIMITS)));
        var changed=RunLimits.builder().maxProviderTurns(LIMITS.maxProviderTurns()+1).build();
        assertThrows(IllegalStateException.class,()->f.store.selectedOutcome(BINDING,context(DEADLINE,changed)));
        assertThrows(IllegalStateException.class,()->f.store.selectedOutcome(BINDING,context(DEADLINE.plusNanos(1),LIMITS)));
    }
    @Test void originalNanosecondDeadlineIsNotRoundedByBudgetBinding() {
        var f=new Fixture();f.selected=true;
        assertTrue(f.store.selectedOutcome(BINDING,context(DEADLINE.minusNanos(1),LIMITS)).isPresent());
        assertEquals(DEADLINE.toString(),f.budget[3]);
    }
    @Test void missingOrCorruptBudgetCannotBecomeLegacyAdmission() {
        var f=new Fixture();f.missing=true;
        assertThrows(IllegalStateException.class,()->f.store.requireBoundRun(context(DEADLINE,LIMITS)));
        f.missing=false;f.budget[2]="f".repeat(64);
        assertThrows(IllegalStateException.class,()->f.store.requireBoundRun(context(DEADLINE,LIMITS)));
    }
    @Test void bindUsesCallerConnectionAndSameRunLockWithoutSecondConnection() throws Exception {
        var f=new Fixture();f.autoCommit=false;
        f.store.bindRun(f.connection(),"run",ADMISSION,LIMITS,DEADLINE);
        assertEquals(0,f.connections);assertEquals(List.of("lock","budget"),f.events);assertEquals(0,f.writes);
        assertThrows(IllegalStateException.class,()->f.store.bindRun(f.connection(),"run",ADMISSION,LIMITS,DEADLINE.plusNanos(1)));
        f.autoCommit=true;
        assertThrows(IllegalArgumentException.class,()->f.store.bindRun(f.connection(),"run",ADMISSION,LIMITS,DEADLINE));
    }
    @Test void onTimePhysicalWinnerCompletesPureSelectionAfterDeadlineWithoutConsultingCancellation() {
        var f=new Fixture();f.physical=true;
        var outcome=f.store.selectOutcome(BINDING,context(DEADLINE,LIMITS),
                new AcceptedOutcome(Optional.of(f.response()),Optional.empty(),f.physicalTime));
        assertTrue(outcome.response().isPresent());assertEquals(f.physicalTime,outcome.observedAt());
        assertEquals(1,f.writes);assertEquals(1,f.clockReads);
        assertEquals("ALLOW",f.inserted.get(9));
        assertEquals(Timestamp.from(DEADLINE.plusSeconds(10)),f.inserted.get(12));
    }
    @Test void genuinelyLatePhysicalWinnerIsRetainedButRejectedByOriginalObservedTime() {
        var f=new Fixture();f.physical=true;f.physicalTime=DEADLINE.plusSeconds(1).truncatedTo(ChronoUnit.MICROS);
        var outcome=f.store.selectOutcome(BINDING,context(DEADLINE,LIMITS),
                new AcceptedOutcome(Optional.of(f.response()),Optional.empty(),f.physicalTime));
        assertEquals(Optional.of("budget.duration"),outcome.failureCode());
        assertEquals(1,f.writes);assertNotNull(f.inserted.get(6));assertEquals("REJECT",f.inserted.get(9));
    }
    @Test void providerSelectedBudgetCodeDoesNotAcquireFrameworkBudgetProvenance() {
        var f=new Fixture();f.selected=true;f.reason="budget.cost";f.providerFailure=true;
        var provider=f.store.selectedOutcome(BINDING,context(DEADLINE,LIMITS)).orElseThrow();
        assertFalse(f.store.originalBudgetRejection(BINDING,context(DEADLINE,LIMITS),provider));
        assertFalse(f.store.isManagedBudgetFailure(BINDING,context(DEADLINE,LIMITS),
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,"budget.cost","Provider owns this code")));
        assertEquals(0,f.writes);assertEquals(0,f.clockReads);
    }
    @Test void committedLogicalBudgetRefusalRequiresOriginalResponseAndMatchingObservation() {
        var f=new Fixture();f.selected=true;f.reason="budget.cost";
        var gate=f.store.selectedOutcome(BINDING,context(DEADLINE,LIMITS)).orElseThrow();
        assertTrue(f.store.originalBudgetRejection(BINDING,context(DEADLINE,LIMITS),gate));
        assertTrue(f.store.isManagedBudgetFailure(BINDING,context(DEADLINE,LIMITS),
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,"budget.cost","Original gate restored")));
        assertFalse(f.store.originalBudgetRejection(BINDING,context(DEADLINE,LIMITS),
                new AcceptedOutcome(Optional.empty(),Optional.of("budget.cost"),gate.observedAt().plusSeconds(1))));
        assertFalse(f.store.isManagedBudgetFailure(BINDING,context(DEADLINE,LIMITS),
                new ModelExecutionException(ModelFailureKind.UNKNOWN,"budget.cost","Unknown is not a budget refusal")));
        assertEquals(0,f.writes);assertEquals(0,f.clockReads);
    }
    @Test void reservationBudgetCauseCannotBeReplacedByProviderCodeOrAnotherStore() throws Exception {
        var f=new Fixture();
        var policy=new ModelAttemptPolicy("original",ModelAttemptPolicy.CostMode.STRICT,true,Duration.ofSeconds(5),1,Set.of());
        var reservation=new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity("run","call",1),BINDING,policy,new ModelAttemptCost(BigDecimal.ONE,true),LIMITS.maxCost(),DEADLINE);
        var method=PostgresModelAttemptStore.class.getDeclaredMethod("refused",String.class,ModelAttemptStore.Reservation.class);
        method.setAccessible(true);
        var failure=(ModelExecutionException)method.invoke(f.store,"budget.provider-turns",reservation);
        assertTrue(f.store.isManagedBudgetFailure(BINDING,context(DEADLINE,LIMITS),failure));
        assertFalse(f.store.isManagedBudgetFailure(BINDING,context(DEADLINE,LIMITS),
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,"budget.cost","Different code",failure.getCause(),Optional.empty())));
        assertFalse(new Fixture().store.isManagedBudgetFailure(BINDING,context(DEADLINE,LIMITS),failure));
        assertFalse(f.store.isManagedBudgetFailure("b".repeat(64),context(DEADLINE,LIMITS),failure));
    }
    private static ModelCallContext context(Instant deadline,RunLimits limits) {
        return new ModelCallContext(RunId.of("run"),TurnId.of("call"),deadline,()->{throw new AssertionError("Original outcome precedes cancellation");},Optional.empty(),limits);
    }
    private static String digest(byte[] b)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));}
    private static <T>T proxy(Class<T> c,InvocationHandler h){return c.cast(Proxy.newProxyInstance(c.getClassLoader(),new Class<?>[]{c},h));}
    private static final class Fixture {
        final List<String> events=new ArrayList<>();final PostgresModelAttemptStore store;
        Object[] budget;boolean autoCommit=true,selected,missing,physical,providerFailure;String reason;int connections,writes,clockReads;
        int isolation = Connection.TRANSACTION_REPEATABLE_READ;
        Map<Integer,Object> inserted;
        Instant physicalTime=DEADLINE.minusSeconds(1).truncatedTo(ChronoUnit.MICROS);
        ModelResponse response(){return new ModelResponse(AgentMessage.assistant(MessageId.of("m"),"winner",List.of()),Optional.empty(),ModelResponseStatus.COMPLETE,"stop",ModelUsage.tokens(2,3),Map.of());}
        Object[] physicalRow() throws Exception {
            var policy=new ModelAttemptPolicy("original",ModelAttemptPolicy.CostMode.STRICT,true,Duration.ofSeconds(5),1,Set.of());
            var reservation=new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity("run","call",1),BINDING,policy,new ModelAttemptCost(BigDecimal.ONE,true),LIMITS.maxCost(),DEADLINE);
            var encode=PostgresModelAttemptStore.class.getDeclaredMethod("encode",ModelAttemptStore.Reservation.class);encode.setAccessible(true);
            return new Object[]{encode.invoke(store,reservation),"KNOWN_RESPONSE",JSON.writeValueAsBytes(AgentObservationCodec.encodeResponse(response())),BigDecimal.ONE,Timestamp.from(physicalTime),null,null,null,null,null,1};
        }
        Fixture(){
            try{var map=new LinkedHashMap<String,Object>();map.put("schema","cfa.model-run-budget/1");map.put("limits",new TreeMap<>(AgentRunLimitsCodec.encode(LIMITS)));var bytes=JSON.writeValueAsBytes(map);
                budget=new Object[]{ADMISSION,bytes,digest(bytes),DEADLINE.toString()};
            }catch(Exception e){throw new AssertionError(e);}
            store=PostgresModelAttemptStore.managed(proxy(DataSource.class,(p,m,a)->{if(!m.getName().equals("getConnection"))throw new AssertionError(m.getName());connections++;return connection();}),"tenant",7);
        }
        Connection connection(){return proxy(Connection.class,(p,m,a)->switch(m.getName()){
            case "getAutoCommit"->autoCommit;case "setAutoCommit"->{autoCommit=(boolean)a[0];yield null;}
            case "getTransactionIsolation" -> isolation;
            case "setTransactionIsolation" -> { assertTrue(autoCommit, "Isolation changes require a resolved transaction"); isolation=(int)a[0]; yield null; }
            case "prepareStatement"->statement((String)a[0]);case "commit"->{events.add("commit");yield null;}
            case "rollback","close"->null;default->throw new AssertionError(m.getName());});}
        PreparedStatement statement(String sql){var params=new HashMap<Integer,Object>();return proxy(PreparedStatement.class,(p,m,a)->switch(m.getName()){
            case "setQueryTimeout","close"->null;case "setFetchSize"->{assertEquals(128,a[0]);yield null;}case "setString","setBytes","setTimestamp","setLong","setInt"->{params.put((int)a[0],a[1]);yield null;}
            case "execute"->{if(sql.contains("advisory")){assertEquals("6:tenant:run",params.get(1));events.add("lock");}yield false;}
            case "executeUpdate"->{
                if(physical&&sql.startsWith("INSERT INTO cfa_model_logical_result")){writes++;inserted=Map.copyOf(params.entrySet().stream().filter(e->e.getValue()!=null).collect(Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue)));selected=true;yield 1;}
                writes++;throw new AssertionError("Unexpected mutation "+sql);
            }
            case "executeQuery"->{
                if(sql.contains("clock_timestamp")){clockReads++;yield rows(Collections.singletonList(new Object[]{Timestamp.from(DEADLINE.plusSeconds(10))}));}
                assertEquals("tenant",params.get(1));assertEquals("run",params.get(2));
                if(physical&&sql.startsWith("SELECT reservation"))yield rows(Collections.singletonList(physicalRow()));
                if(physical&&sql.startsWith("SELECT attempt_no,charge_id,usage")){byte[] usage=JSON.writeValueAsBytes(AgentObservationCodec.encodeUsage(response().usage()));yield rows(Collections.singletonList(new Object[]{1,"response",usage}));}
                if(physical&&sql.startsWith("SELECT call_id,attempt_no,reservation,outcome"))
                    yield rows(Collections.singletonList(new Object[]{"call",1,physicalRow()[0],"KNOWN_RESPONSE"}));
                if(physical&&sql.startsWith("SELECT call_id,attempt_no,charge_id,usage"))
                    yield rows(Collections.singletonList(new Object[]{"call",1,"response",
                            JSON.writeValueAsBytes(AgentObservationCodec.encodeUsage(response().usage()))}));
                if(physical&&sql.startsWith("SELECT call_id,output_characters"))yield rows(List.of());
                if(sql.startsWith("SELECT admission_ref")){events.add("budget");yield rows(missing?List.of():Collections.singletonList(budget));}
                if(sql.startsWith("SELECT request_binding")&&sql.endsWith("AND response IS NOT NULL")) {
                    events.add("classification");assertEquals("call",params.get(3));
                    if(!selected||providerFailure)yield rows(List.of());
                    yield rows(Collections.singletonList(new Object[]{BINDING,reason==null?"ALLOW":"REJECT",reason,"d".repeat(64),Timestamp.from(physicalTime)}));
                }
                if(sql.startsWith("SELECT request_binding")){events.add("selected");assertEquals("call",params.get(3));
                    if(!selected)yield rows(List.of());
                    if(inserted!=null)yield rows(Collections.singletonList(new Object[]{inserted.get(4),inserted.get(6),inserted.get(7),inserted.get(9),inserted.get(10),inserted.get(11),inserted.get(13),inserted.get(14)}));
                    var response=new ModelResponse(AgentMessage.assistant(MessageId.of("m"),"winner",List.of()),Optional.empty(),ModelResponseStatus.COMPLETE,"stop",ModelUsage.tokens(2,3),Map.of());
                    byte[] bytes=JSON.writeValueAsBytes(AgentObservationCodec.encodeResponse(response));
                    yield rows(Collections.singletonList(new Object[]{BINDING,providerFailure?null:bytes,providerFailure?null:digest(bytes),reason==null?"ALLOW":"REJECT",reason,Timestamp.from(DEADLINE.minusSeconds(1).truncatedTo(ChronoUnit.MICROS)),null,JSON.writeValueAsBytes(AgentObservationCodec.encodeUsage(response.usage()))}));}
                if(sql.contains("clock_timestamp"))clockReads++;
                throw new AssertionError("Unexpected read "+sql);
            }
            default->throw new AssertionError(m.getName());});}
        ResultSet rows(List<Object[]> values){int[] at={-1};return proxy(ResultSet.class,(p,m,a)->switch(m.getName()){
            case "next"->++at[0]<values.size();case "close"->null;
            case "getString","getBytes","getTimestamp","getInt","getLong","getBigDecimal"->values.get(at[0])[(int)a[0]-1];
            default->throw new AssertionError(m.getName());});}
    }
}
