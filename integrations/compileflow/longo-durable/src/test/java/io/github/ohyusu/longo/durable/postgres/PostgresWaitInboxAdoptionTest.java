package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

/** Controlled JDBC state transitions; the PostgreSQL conformance suite qualifies SQL execution. */
class PostgresWaitInboxAdoptionTest {
    private static final String REQUEST="00000000-0000-0000-0000-000000000007";
    private static final UUID EVENT=UUID.fromString("00000000-0000-0000-0000-000000000008");
    private static final Instant OBSERVED=Instant.parse("2026-11-16T00:00:00Z");

    @ParameterizedTest @ValueSource(strings={"context","child"})
    void delayedNotificationClosesWithOriginalPayloadFreeTimeoutAndRetryDoesNotResampleClock(String kind)throws Exception {
        var row=new Inbox(kind);
        var adopted=new DurableWaitObservation(REQUEST,WaitOutcome.TIMED_OUT,OBSERVED);
        row.close(adopted);
        assertThat(row.values.get("resolved")).isEqualTo(true);
        assertThat(row.values.get(kind+"_wake_observed_at")).isEqualTo(Timestamp.from(OBSERVED));
        assertThat(row.values.get(kind+"_wake_resolution")).isEqualTo("TIMED_OUT");
        row.close(adopted);
        assertThat(row.writes).isEqualTo(1);
        assertThatThrownBy(()->row.close(new DurableWaitObservation(REQUEST,WaitOutcome.TIMED_OUT,OBSERVED.plusSeconds(30))))
                .isInstanceOf(RuntimeException.class);
        assertThat(row.writes).isEqualTo(1);
    }

    @ParameterizedTest @ValueSource(strings={"context","child"})
    void aDifferentRequestCannotCloseOrReopenTheOriginalInbox(String kind)throws Exception {
        var row=new Inbox(kind);
        assertThatThrownBy(()->row.close(new DurableWaitObservation(UUID.randomUUID().toString(),WaitOutcome.TIMED_OUT,OBSERVED)))
                .isInstanceOf(RuntimeException.class);
        assertThat(row.writes).isZero();
        row.close(new DurableWaitObservation(REQUEST,WaitOutcome.TIMED_OUT,OBSERVED));
        assertThatThrownBy(()->row.close(new DurableWaitObservation(REQUEST,WaitOutcome.COMPLETED,OBSERVED)))
                .isInstanceOf(RuntimeException.class);
        assertThat(row.writes).isEqualTo(1);
    }

    @ParameterizedTest @ValueSource(strings={"context","child"})
    void committedCompletionIsNotRejudgedAtDelayedApplicationObservationTime(String kind)throws Exception {
        var row=new Inbox(kind);
        row.values.put(kind+"_deadline",Timestamp.from(OBSERVED.minusSeconds(60)));
        row.close(new DurableWaitObservation(REQUEST,WaitOutcome.COMPLETED,OBSERVED));
        assertThat(row.values.get(kind+"_wake_resolution")).isEqualTo("COMPLETED");
        assertThat(row.values.get(kind+"_wake_observed_at")).isEqualTo(Timestamp.from(OBSERVED));
    }

    private static final class Inbox {
        final String kind;final Map<String,Object> values=new LinkedHashMap<>();int writes;
        Inbox(String kind){this.kind=kind;values.put("event_id",EVENT);values.put("resolved",false);
            values.put(kind.equals("context")?"context_request_id":"child_wait_request_id",REQUEST);
            values.put(kind+"_wake_observed_at",null);values.put(kind+"_wake_resolution",null);}
        void close(DurableWaitObservation observation)throws Exception {
            if(kind.equals("context"))PostgresSessionContextWakes.close(connection(),"tenant",EVENT,observation);
            else PostgresSessionChildWakes.close(connection(),"tenant",EVENT,observation);
        }
        Connection connection(){return proxy(Connection.class,(method,args)->{
            if(method.equals("prepareStatement"))return statement((String)args[0]);return empty(method);});}
        PreparedStatement statement(String sql){var parameters=new HashMap<Integer,Object>();return proxy(PreparedStatement.class,(method,args)->{
            if(method.equals("setQueryTimeout"))return null;
            if(method.startsWith("set")){parameters.put((Integer)args[0],args[1]);return null;}
            if(method.equals("executeQuery"))return result();
            if(method.equals("executeUpdate")){
                assertThat(sql).contains("UPDATE cfa_durable_inbox SET resolved=true");
                values.put("resolved",true);values.put(kind+"_wake_observed_at",parameters.get(1));
                values.put(kind+"_wake_resolution",parameters.get(2));writes++;return 1;}
            return empty(method);});}
        ResultSet result(){var names=new ArrayList<>(values.keySet());int[] cursor={0};return proxy(ResultSet.class,(method,args)->{
            if(method.equals("next"))return cursor[0]++==0;
            if(method.equals("getMetaData"))return proxy(ResultSetMetaData.class,(name,params)->{
                if(name.equals("getColumnCount"))return names.size();
                if(name.equals("getColumnLabel"))return names.get((Integer)params[0]-1);return empty(name);});
            if(method.equals("getObject"))return values.get(args[0] instanceof Integer i?names.get(i-1):args[0]);
            return empty(method);});}
    }
    @FunctionalInterface interface Invocation {Object call(String method,Object[] args)throws Throwable;}
    @SuppressWarnings("unchecked") static <T>T proxy(Class<T> type,Invocation invocation){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(p,m,a)->invocation.call(m.getName(),a));}
    static Object empty(String method){if(Set.of("close","clearParameters").contains(method))return null;
        if(method.equals("toString"))return "controlled-jdbc";
        throw new AssertionError("Unexpected JDBC method: "+method);}
}
