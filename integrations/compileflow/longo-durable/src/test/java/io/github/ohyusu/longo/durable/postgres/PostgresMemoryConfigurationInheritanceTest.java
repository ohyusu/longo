package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises actual configuration head/current decisions over exact retained CREATE receipt rows. */
class PostgresMemoryConfigurationInheritanceTest {
    private static final SessionRef SESSION=SessionRef.of("session-scope","session");
    private static final String REF="a".repeat(64);
    @Test void baseOneAndMemoryFromBaseOneHaveNoImplicitConfigurationMaterialRead() throws Exception {
        var base=base();
        for(var profile:List.of(base,EffectiveProfile.withManagedMemory(base))) {
            var queries=new AtomicInteger();
            assertTrue(PostgresSessionConfigurations.current(connection(row(profile,null,null,0,0),queries),null,"execution",SESSION).isEmpty());
            assertEquals(1,queries.get(),"no capability must stop after the original CREATE head");
        }
    }
    @Test void baseTwoAndMemoryFromBaseTwoKeepRequiredOriginalPointersAndAllowance() throws Exception {
        var two=EffectiveProfile.withSessionUpdates(base(),4);
        for(var profile:List.of(two,EffectiveProfile.withManagedMemory(two))) {
            assertNotNull(head(connection(row(profile,REF,REF,0,4),new AtomicInteger())));
            rejected(()->head(connection(row(profile,null,null,0,4),new AtomicInteger())));
            rejected(()->head(connection(row(profile,REF,REF,0,0),new AtomicInteger())));
        }
    }
    @Test void memoryFromBaseOneRejectsInventedConfigurationWithoutAddingControls() throws Exception {
        var memory=EffectiveProfile.withManagedMemory(base());
        rejected(()->head(connection(row(memory,REF,REF,0,0),new AtomicInteger())));
        rejected(()->head(connection(row(memory,null,null,1,0),new AtomicInteger())));
        assertFalse(memory.value().execution().actions().contains(EffectiveProfile.Action.UPDATE_SESSION));
        assertEquals(0,memory.value().limits().session().maxSessionUpdates());
    }
    @Test void capabilityInheritanceDoesNotRelaxOriginalReceiptDigestAndInitialPointerChecks() throws Exception {
        var memory=EffectiveProfile.withManagedMemory(EffectiveProfile.withSessionUpdates(base(),4));
        var corrupt=row(memory,REF,REF,0,4);corrupt.put("6","b".repeat(64));
        rejected(()->head(connection(corrupt,new AtomicInteger())));
        var mismatched=row(memory,REF,REF,0,4);mismatched.put("create_configuration_ref","b".repeat(64));
        rejected(()->head(connection(mismatched,new AtomicInteger())));
    }
    private static Object head(Connection c)throws Exception {
        Method method=PostgresSessionConfigurations.class.getDeclaredMethod("head",Connection.class,String.class,SessionRef.class);method.setAccessible(true);
        try{return method.invoke(null,c,"execution",SESSION);}catch(InvocationTargetException failure){if(failure.getCause() instanceof Exception cause)throw cause;throw failure;}
    }
    private static EffectiveProfile base()throws Exception {
        try(var input=PostgresMemoryConfigurationInheritanceTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            assertNotNull(input);return ProfileReaderV1.readEffective(input.readAllBytes(),65536);
        }
    }
    private static Map<String,Object> row(EffectiveProfile profile,String current,String initial,long revision,long allowance) {
        var receipt=CommandReceipt.of(CommandRef.of("parent","create"),CommandReceipt.Kind.CREATE_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,"sha256:"+"b".repeat(64)),1,
                Instant.parse("2026-10-28T00:00:00Z"),profile,CommandReceipt.SessionCreated.of(SESSION));
        var bytes=CommandReceiptCodec.encode(receipt);var result=new HashMap<String,Object>();
        result.put("1",current);result.put("2",initial);result.put("3",revision);result.put("4",allowance);result.put("5",bytes.bytes());
        result.put("6",bytes.digest().substring(7));result.put("7",profile.digest().substring(7));result.put("8",revision);result.put("create_configuration_ref",initial);return result;
    }
    private static Connection connection(Map<String,Object> row,AtomicInteger queries) {
        return proxy(Connection.class,(object,method,args)->{
            if(method.getName().equals("prepareStatement")) {
                assertTrue(((String)args[0]).startsWith("SELECT h.configuration_ref"));queries.incrementAndGet();
                return proxy(PreparedStatement.class,(statement,call,parameters)->{
                    if(call.getName().equals("executeQuery")) {
                        var next=new AtomicInteger();return proxy(ResultSet.class,(cursor,read,keys)->{
                            if(read.getName().equals("next"))return next.getAndIncrement()==0;
                            if(read.getName().equals("close"))return null;
                            if(read.getName().equals("getString")||read.getName().equals("getBytes"))return row.get(String.valueOf(keys[0]));
                            if(read.getName().equals("getLong"))return ((Number)row.get(String.valueOf(keys[0]))).longValue();
                            throw new AssertionError("Unexpected cursor call "+read.getName());
                        });
                    }
                    if(call.getName().startsWith("set")||call.getName().equals("close"))return null;
                    throw new AssertionError("Unexpected statement call "+call.getName());
                });
            }
            if(method.getName().equals("close"))return null;
            throw new AssertionError("Unexpected connection call "+method.getName());
        });
    }
    private static <T>T proxy(Class<T> type,InvocationHandler handler){return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler));}
    private interface Work {void run()throws Exception;}
    private static void rejected(Work work){assertEquals(SessionAuthorityException.Reason.INTEGRITY_FAILURE,assertThrows(SessionAuthorityException.class,work::run).reason());}
}
