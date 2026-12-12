package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.service.PublishedRelease;
import java.io.PrintWriter;
import java.sql.SQLFeatureNotSupportedException;
import java.util.logging.Logger;
import org.flywaydb.core.Flyway;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.TurnView;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import java.lang.reflect.*;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedReleaseCatalog;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import tools.jackson.databind.json.JsonMapper;

/** Original Longo command authority + real native PostgreSQL holds. No synthetic native result or second scheduler. */
@EnabledIfEnvironmentVariable(named="LONGO_MANAGED_TURN_PAUSE_TEST_URL", matches=".+")
@Execution(ExecutionMode.SAME_THREAD)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ManagedTurnPauseConformanceTest {
    private static final String DOMAIN="managed-turn-pause-execution-"+"domain".repeat(9);
    private static final String NAMESPACE="managed-turn-pause-storage";
    private static HikariDataSource database;
    private static DataSource runtimeDatabase;
    private static final AtomicBoolean loseNextHoldAck=new AtomicBoolean();
    private static ManagedV1Publication publication;
    private static ManagedReleaseCatalog catalog;
    private static String releaseRef;
    private static PublishedRelease published;
    private static EffectiveProfile v1;
    @BeforeAll static void prepare() throws Exception {
        var pool=new HikariConfig();pool.setDataSource(ManagedV1ConsumerConformanceTest.database("LONGO_MANAGED_TURN_PAUSE_TEST_URL"));
        pool.setMaximumPoolSize(16);pool.setMinimumIdle(2);pool.setConnectionTimeout(10000);database=new HikariDataSource(pool);
        runtimeDatabase=new CommitFault(database);
        DurablePostgresFixture.migrate(database);
        Flyway.configure().dataSource(database).table("cfa_session_schema_history").baselineOnMigrate(true).baselineVersion("0")
            .locations("classpath:db/longo/session").load().migrate();
        assertThat(number("SELECT count(*) FROM cfa_durable_command")).isZero();
        ManagedV1Fixture.seed(database,"PAUSE");publication=new ManagedV1Publication();published=publication.publish(new ManagedV1Fixture(database));
        catalog=ManagedReleaseCatalog.of(List.of(published));releaseRef=published.releaseRef();v1=profile();
    }
    @AfterAll static void closePool(){if(database!=null)database.close();}

    @Test @Order(1) void queuedCausesKeepFifoAndReservedReleaseSlotsAcrossANewApplication() throws Exception {
        Principal owner=principal();SessionRef session;TurnRef first,second;CommandReceipt pauseA,resumeA,pauseB,resumeB;String pauseKey=key(),resumeKey=key(),resumeBKey=key();
        try(var old=application(false,2)) {
            SessionRef v2=create(old.sessionAuthority(),owner);TurnRef turn=submit(old.sessionAuthority(),owner,v2,"original v2 remains supported");
            failure(()->pause(old.sessionAuthority(),owner,turn,key(),"unsupported"),Reason.UNSUPPORTED);
            cancel(old.sessionAuthority(),owner,turn);
        }
        try(var app=application(false,3)) {
            var authority=app.sessionAuthority();session=create(authority,owner);
            first=submit(authority,owner,session,"paused FIFO first");second=submit(authority,owner,session,"FIFO successor");
            var pool=Executors.newFixedThreadPool(8);
            try {
                List<Future<CommandReceipt>> replies=new ArrayList<>();
                for(int i=0;i<8;i++)replies.add(pool.submit(()->pause(authority,owner,first,pauseKey,"exact original reason")));
                pauseA=replies.get(0).get(10,TimeUnit.SECONDS);byte[] exact=CommandReceiptCodec.encode(pauseA).bytes();
                for(var reply:replies)assertThat(CommandReceiptCodec.encode(reply.get(10,TimeUnit.SECONDS)).bytes()).isEqualTo(exact);
            } finally {pool.shutdownNow();assertThat(pool.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
            pauseB=pause(authority,owner,first,key(),"second cause");
            assertThat(authority.pauseState(owner.owner(),first).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSED);
            assertThat(authority.pauseState(owner.owner(),first).activeCauses()).containsExactlyInAnyOrder(cause(pauseA),cause(pauseB));
            failure(()->pause(authority,owner,first,key(),"exceeds lifetime P"),Reason.CAPACITY_EXCEEDED);
            Principal other=new Principal(new IntentActor("other","subject",ActorKind.HUMAN),null);
            other=new Principal(other.actor(),new TrustedOwner(other.actor(),owner.owner().ownerBindingRef(),action->true));
            Principal unauthorized=other;
            failure(()->resume(authority,unauthorized,cause(pauseA),key()),Reason.UNAUTHORIZED);
            app.recoverOnce();assertThat(app.submissions().candidate(session.sessionId())).isEmpty();
            assertThat(number("SELECT count(*) FROM cf_durable_run")).isZero();assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isZero();
            resumeA=resume(authority,owner,cause(pauseA),resumeKey);assertThat(authority.pauseState(owner.owner(),first).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSED);
            failure(()->resume(authority,owner,cause(pauseA),key()),Reason.ALREADY_RELEASED);
            app.recoverOnce();assertThat(number("SELECT count(*) FROM cf_durable_run")).isZero();
            resumeB=resume(authority,owner,cause(pauseB),resumeBKey);assertThat(authority.pauseState(owner.owner(),first).gate()).isEqualTo(TurnPauseResponse.Gate.OPEN);
            assertThat(number("SELECT pause_revision FROM cfa_durable_submission WHERE turn_id=?",first.turnId())).isEqualTo(4);
            assertThat(number("SELECT count(*) FROM cfa_durable_command WHERE scope_ref=? AND kind IN('PAUSE_TURN','RESUME_TURN') AND application='APPLIED' AND claim_closed AND delivery_seq=0 AND delivery_run_id IS NULL",session.scope())).isEqualTo(4);
            assertThat(number("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND schema_id='cfa.turn-pause-application/1'",session.scope())).isEqualTo(4);
            oldWriterRejected(session);
        }
        try(var app=application(true,3)) {
            var authority=app.sessionAuthority();
            assertThat(CommandReceiptCodec.encode(pause(authority,owner,first,pauseKey,"exact original reason")).bytes()).isEqualTo(CommandReceiptCodec.encode(pauseA).bytes());
            assertThat(CommandReceiptCodec.encode(resume(authority,owner,cause(pauseA),resumeKey)).bytes()).isEqualTo(CommandReceiptCodec.encode(resumeA).bytes());
            app.start();awaitTerminal(app,first);awaitTerminal(app,second);
            assertCalls(first,2,1);assertCalls(second,2,1);
            assertThat(number("SELECT count(*) FROM cfa_durable_admission a JOIN cf_durable_run r USING(run_id) WHERE a.session_id=? AND r.hold_authority_id=? AND r.hold_max_causes=2",session.sessionId(),DOMAIN)).isEqualTo(2);
            boundary(authority,owner,session,false);boundary(authority,owner,session,true);
            assertThat(CommandReceiptCodec.encode(resume(authority,owner,cause(pauseB),resumeBKey)).bytes()).isEqualTo(CommandReceiptCodec.encode(resumeB).bytes());
        }
    }

    @Test @Order(2) void boundStateUsesNativeLeaseSettlementAndUserResumeCannotClearSystemOrStopping() throws Exception {
        var owner=principal();long calls=number("SELECT count(*) FROM managed_v1_test.calls");
        try(var app=application(false,3)) {
            var authority=app.sessionAuthority();SessionRef session=create(authority,owner);TurnRef turn=submit(authority,owner,session,"native holds before model");
            app.recoverOnce();ProcessRunId run=run(turn);var nativeStore=new PostgresDurableStore(database);
            var lease=nativeStore.claimRun(new DurableStore.RunClaimRequest("unbegun-original",Duration.ofMillis(20))).orElseThrow();assertThat(lease.lease().runId()).isEqualTo(run);
            CommandReceipt first=pause(authority,owner,turn,key(),"gate one");
            assertThat(authority.pauseState(owner.owner(),turn).gate()).isEqualTo(TurnPauseResponse.Gate.OPEN);
            app.recoverOnce();var issued=authority.pauseState(owner.owner(),turn);assertThat(issued.gate()).isEqualTo(TurnPauseResponse.Gate.PAUSE_REQUESTED);
            Thread.sleep(30);assertThat(authority.pauseState(owner.owner(),turn).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSE_REQUESTED);
            nativeStore.reclaimExpiredRuns(10);var settled=authority.pauseState(owner.owner(),turn);
            assertThat(settled.gate()).isEqualTo(TurnPauseResponse.Gate.PAUSED);assertThat(settled.source().causeRevision()).isEqualTo(issued.source().causeRevision());assertThat(settled.source().stateRef()).isNotEqualTo(issued.source().stateRef());
            CommandReceipt second=pause(authority,owner,turn,key(),"gate two");app.recoverOnce();
            resume(authority,owner,cause(first),key());app.recoverOnce();assertThat(authority.pauseState(owner.owner(),turn).activeCauses()).containsExactly(cause(second));
            nativeStore.control(new DurableStore.ControlCommand(run,0,DurableStore.ControlOperation.PAUSE,new AuditPrincipal("system"),"operator gate remains",null));
            resume(authority,owner,cause(second),key());app.recoverOnce();var system=authority.pauseState(owner.owner(),turn);
            assertThat(system.systemBlocked()).isTrue();assertThat(system.activeCauses()).isEmpty();assertThat(system.gate()).isEqualTo(TurnPauseResponse.Gate.PAUSED);
            long roots=number("SELECT count(*) FROM cfa_durable_material_root"),facts=number("SELECT count(*) FROM cfa_durable_session_revision_fact");
            for(int i=0;i<5;i++)assertThat(authority.pauseState(owner.owner(),turn).source().stateRef()).isEqualTo(system.source().stateRef());
            assertThat(number("SELECT count(*) FROM cfa_durable_material_root")).isEqualTo(roots);assertThat(number("SELECT count(*) FROM cfa_durable_session_revision_fact")).isEqualTo(facts);
            cancel(authority,owner,turn);app.recoverOnce();assertThat(authority.pauseState(owner.owner(),turn).gate()).isEqualTo(TurnPauseResponse.Gate.STOPPING);
            var cleanup=nativeStore.claimRun(new DurableStore.RunClaimRequest("original-bounded-cleanup",Duration.ofSeconds(10))).orElseThrow();assertThat(nativeStore.commitRunTermination(cleanup.lease())).isTrue();
            app.recoverOnce();assertThat(authority.pauseState(owner.owner(),turn).gate()).isEqualTo(TurnPauseResponse.Gate.TERMINAL);
            assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isEqualTo(calls);
        }
    }

    @Test @Order(3) void lostNativeAckRecoversOriginalResultAndReceiptFromANewApplication() throws Exception {
        var owner=principal();TurnRef turn;CommandReceipt original;String pauseKey=key();byte[] resultBytes;long calls=number("SELECT count(*) FROM managed_v1_test.calls");
        try(var app=application(false,3)) {
            var authority=app.sessionAuthority();var session=create(authority,owner);turn=submit(authority,owner,session,"lost hold ACK");app.recoverOnce();
            original=pause(authority,owner,turn,pauseKey,"original lost ACK");loseNextHoldAck.set(true);app.recoverOnce();assertThat(loseNextHoldAck).isFalse();
            assertThat(text("SELECT application FROM cfa_durable_command WHERE command_id=?",original.commandRef().commandId())).isEqualTo("UNKNOWN");
            assertThat(authority.pauseState(owner.owner(),turn).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSED);
            resultBytes=bytes("SELECT add_result_bytes FROM cf_durable_run_hold WHERE cause_id=?",original.commandRef().commandId());
            assertThat(number("SELECT count(*) FROM cf_durable_run_hold WHERE cause_id=?",original.commandRef().commandId())).isEqualTo(1);
        }
        try(var app=application(false,3)) {
            var authority=app.sessionAuthority();assertThat(CommandReceiptCodec.encode(pause(authority,owner,turn,pauseKey,"original lost ACK")).bytes()).isEqualTo(CommandReceiptCodec.encode(original).bytes());
            long end=System.nanoTime()+Duration.ofSeconds(5).toNanos();
            do {app.recoverOnce();if("APPLIED".equals(text("SELECT application FROM cfa_durable_command WHERE command_id=?",original.commandRef().commandId())))break;Thread.sleep(30);}while(System.nanoTime()<end);
            assertThat(text("SELECT application FROM cfa_durable_command WHERE command_id=?",original.commandRef().commandId())).isEqualTo("APPLIED");
            assertThat(text("SELECT ack_basis FROM cfa_durable_command WHERE command_id=?",original.commandRef().commandId())).isEqualTo("PAUSE_AUTHORITY_ACK");
            assertThat(number("SELECT delivery_seq FROM cfa_durable_command WHERE command_id=?",original.commandRef().commandId())).isEqualTo(2);
            assertThat(bytes("SELECT add_result_bytes FROM cf_durable_run_hold WHERE cause_id=?",original.commandRef().commandId())).isEqualTo(resultBytes);
            assertThat(number("SELECT hold_revision FROM cf_durable_run WHERE run_id=?::uuid",run(turn).value())).isEqualTo(1);
            cancel(authority,owner,turn);app.recoverOnce();var store=new PostgresDurableStore(database);var cleanup=store.claimRun(new DurableStore.RunClaimRequest("cleanup",Duration.ofSeconds(10))).orElseThrow();assertThat(store.commitRunTermination(cleanup.lease())).isTrue();app.recoverOnce();
            assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isEqualTo(calls);
        }
    }

    @Test @Order(4)
    void queuedExpiryClosesEveryExpiredTurnWithoutBindingOrChangingReceipts() throws Exception {
        var owner = principal();
        long calls = number("SELECT count(*) FROM managed_v1_test.calls");
        try (var app = application(false, 3)) {
            var authority = app.sessionAuthority();
            SessionRef session = create(authority, owner);
            var deadline = java.time.Instant.now().plusSeconds(2).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            List<String> keys = List.of(key(), key());
            List<byte[]> requests = new ArrayList<>();
            List<CommandReceipt> receipts = new ArrayList<>();
            var context = new CommandReadContext.Submit(session, owner.actor(), Optional.empty());
            for (int i = 0; i < keys.size(); i++) {
                byte[] request = json(Map.of("deadline", deadline.toString(), "input",
                        Map.of("content", List.of(Map.of("type", "text", "text", "queued-" + i + "x".repeat(64 * 1024))))));
                requests.add(request);
                receipts.add(authority.command(owner.owner(), keys.get(i), StrictJsonReader.read(request, 1_048_576), context));
            }
            long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (java.time.Instant.now().isBefore(deadline) && System.nanoTime() < end) Thread.sleep(20);
            assertThat(java.time.Instant.now()).isAfterOrEqualTo(deadline);
            app.recoverOnce();
            assertThat(app.lastDeliveryFailure()).isEmpty();
            assertThat(number("SELECT count(*) FROM cfa_durable_submission WHERE session_id=? AND state='TERMINAL' "
                    + "AND rejection_reason='DEADLINE_EXCEEDED' AND run_id IS NULL AND barrier_evidence_ref IS NOT NULL",
                    session.sessionId())).isEqualTo(2);
            assertThat(number("SELECT count(*) FROM cfa_durable_admission WHERE session_id=?", session.sessionId())).isZero();
            assertThat(number("SELECT head_position FROM cfa_durable_session_head WHERE session_id=?", session.sessionId())).isZero();
            assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isEqualTo(calls);
            for (int i = 0; i < keys.size(); i++) {
                CommandReceipt replay = authority.command(owner.owner(), keys.get(i),
                        StrictJsonReader.read(requests.get(i), 1_048_576), context);
                assertThat(CommandReceiptCodec.encode(replay).bytes()).isEqualTo(CommandReceiptCodec.encode(receipts.get(i)).bytes());
            }
        }
    }
    @Test @Order(5)
    void unpublishedRunPreventsPromotionButNotExpiryOrCapacityRecovery() throws Exception {
        var owner = principal();
        try (var app = application(false, 3)) {
            var authority = app.sessionAuthority();
            var creation = authority.command(owner.owner(), key(), StrictJsonReader.read(
                    json(Map.of("requestedLimits", Map.of("maxQueuedTurns", "1"))), 1_048_576),
                    new CommandReadContext.Create(authority.creationScope(owner.owner()).scope(), owner.actor(), Optional.empty()));
            var session = ((CommandReceipt.SessionCreated) creation.result()).sessionRef();
            submit(authority, owner, session, "hold this run");
            assertThatThrownBy(() -> app.protocol().readySessionHead(session.sessionId()))
                    .isInstanceOfSatisfying(DurableAgentProtocolException.class,
                            e -> assertThat(e.failure()).isEqualTo(DurableAgentProtocolException.Failure.QUEUE_PENDING));
            app.recoverOnce();
            var deadline = java.time.Instant.now().plusSeconds(2).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            var body = StrictJsonReader.read(json(Map.of("deadline", deadline.toString(), "input",
                    Map.of("content", List.of(Map.of("type", "text", "text", "expire behind the held run"))))), 1_048_576);
            var context = new CommandReadContext.Submit(session, owner.actor(), Optional.empty());
            var originalKey = key();
            var receipt = authority.command(owner.owner(), originalKey, body, context);
            var expired = ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
            failure(() -> submit(authority, owner, session, "over capacity"), Reason.CAPACITY_EXCEEDED);
            long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (java.time.Instant.now().isBefore(deadline) && System.nanoTime() < end) Thread.sleep(20);
            assertThat(java.time.Instant.now()).isAfterOrEqualTo(deadline);
            app.recoverOnce();
            app.recoverOnce();
            assertThat(app.lastDeliveryFailure()).isEmpty();
            assertThat(number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL' "
                    + "AND rejection_reason='DEADLINE_EXCEEDED' AND run_id IS NULL AND barrier_evidence_ref IS NOT NULL",
                    expired.turnId())).isOne();
            var next = submit(authority, owner, session, "can queue but cannot bind");
            app.recoverOnce();
            assertThat(number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='QUEUED' AND run_id IS NULL",
                    next.turnId())).isOne();
            assertThat(number("SELECT count(*) FROM cfa_durable_admission WHERE session_id=? AND publication_released_at IS NULL",
                    session.sessionId())).isOne();
            assertThat(CommandReceiptCodec.encode(authority.command(owner.owner(), originalKey, body, context)).bytes())
                    .isEqualTo(CommandReceiptCodec.encode(receipt).bytes());
        }
    }

    private static PauseCauseRef cause(CommandReceipt receipt){return ((CommandReceipt.PauseCauseTargeted)receipt.result()).causeRef();}
    private static CommandReceipt pause(PostgresSessionAuthority authority,Principal principal,TurnRef turn,String key,String reason){return authority.command(principal.owner(),key,StrictJsonReader.read(json(Map.of("reason",reason)),1_048_576),new CommandReadContext.PauseTurn(turn,principal.actor(),Optional.empty()));}
    private static CommandReceipt resume(PostgresSessionAuthority authority,Principal principal,PauseCauseRef cause,String key){return authority.command(principal.owner(),key,StrictJsonReader.read(json(Map.of("causeRef",Map.of("turnRef",Map.of("sessionRef",Map.of("scope",cause.turnRef().sessionRef().scope(),"sessionId",cause.turnRef().sessionRef().sessionId()),"turnId",cause.turnRef().turnId()),"pauseCommandRef",Map.of("scope",cause.pauseCommandRef().scope(),"commandId",cause.pauseCommandRef().commandId())))),1_048_576),new CommandReadContext.ResumeTurn(cause.turnRef(),principal.actor(),Optional.empty()));}
    private static void cancel(PostgresSessionAuthority authority,Principal principal,TurnRef turn){authority.command(principal.owner(),key(),StrictJsonReader.read(json(Map.of()),1_048_576),new CommandReadContext.Cancel(turn,principal.actor(),Optional.empty()));}
    private static ProcessRunId run(TurnRef turn)throws Exception{return new ProcessRunId(text("SELECT run_id::text FROM cfa_durable_submission WHERE turn_id=?",turn.turnId()));}
    private static String text(String sql,Object...values)throws Exception{try(var c=database.getConnection();var s=c.prepareStatement(sql)){for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);try(var r=s.executeQuery()){assertThat(r.next()).isTrue();return r.getString(1);}}}
    private static byte[] bytes(String sql,Object...values)throws Exception{try(var c=database.getConnection();var s=c.prepareStatement(sql)){for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);try(var r=s.executeQuery()){assertThat(r.next()).isTrue();return r.getBytes(1);}}}
    private static void oldWriterRejected(SessionRef session)throws Exception {
        try(var c=database.getConnection()){c.setAutoCommit(false);try(var s=c.createStatement()){s.execute("SELECT set_config('cfa.execution_protocol','1',true),set_config('cfa.execution_protocol_xid',pg_current_xact_id()::text,true)");}
            try(var q=c.prepareStatement("UPDATE cfa_durable_session_head SET revision=revision WHERE session_id=?")){q.setString(1,session.sessionId());assertThatThrownBy(q::executeUpdate).isInstanceOf(SQLException.class).hasMessageContaining("Original USER hold protocol is required");}finally{c.rollback();}}
    }
    /** Lose only a genuine committed native hold response. No source/native rows are fabricated. */
    private record CommitFault(DataSource delegate) implements DataSource {
        public Connection getConnection()throws SQLException{return wrap(delegate.getConnection());}
        public Connection getConnection(String user,String password)throws SQLException{return wrap(delegate.getConnection(user,password));}
        private Connection wrap(Connection actual){AtomicBoolean changed=new AtomicBoolean();return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
            try{
                if(method.getName().equals("prepareStatement")&&args!=null&&args[0] instanceof String sql && (sql.contains("INSERT INTO public.cf_durable_run_hold")||sql.contains("UPDATE public.cf_durable_run_hold")))changed.set(true);
                Object result=method.invoke(actual,args);
                if(method.getName().equals("commit")&&changed.get()&&loseNextHoldAck.compareAndSet(true,false))throw new SQLException("Injected native hold commit response loss","08006");
                if(method.getName().equals("commit")||method.getName().equals("rollback"))changed.set(false);
                return result;
            }catch(InvocationTargetException failure){throw failure.getCause();}
        });}
        public PrintWriter getLogWriter()throws SQLException{return delegate.getLogWriter();}
        public void setLogWriter(PrintWriter writer)throws SQLException{delegate.setLogWriter(writer);}
        public void setLoginTimeout(int seconds)throws SQLException{delegate.setLoginTimeout(seconds);}
        public int getLoginTimeout()throws SQLException{return delegate.getLoginTimeout();}
        public Logger getParentLogger()throws SQLFeatureNotSupportedException{return delegate.getParentLogger();}
        public <T>T unwrap(Class<T> type)throws SQLException{return delegate.unwrap(type);}
        public boolean isWrapperFor(Class<?> type)throws SQLException{return delegate.isWrapperFor(type);}
    }
    private record Principal(IntentActor actor, TrustedOwner owner) {}
    private static Principal principal() throws Exception {
        String subject=key(); var actor=new IntentActor("configuration-consumer", subject, ActorKind.HUMAN);
        return new Principal(actor,new TrustedOwner(actor,"sha256:"+sha(subject.getBytes(StandardCharsets.UTF_8)),action->true));
    }
    private static SessionRef create(PostgresSessionAuthority authority,Principal principal) {
        var receipt=authority.command(principal.owner(),key(),StrictJsonReader.read("{}".getBytes(StandardCharsets.UTF_8),1_048_576),
                new CommandReadContext.Create(authority.creationScope(principal.owner()).scope(),principal.actor(),Optional.empty()));
        return ((CommandReceipt.SessionCreated)receipt.result()).sessionRef();
    }
    private static TurnRef submit(PostgresSessionAuthority authority,Principal principal,SessionRef session,String text) {
        var receipt=authority.command(principal.owner(),key(),StrictJsonReader.read(json(Map.of("input",Map.of("content",List.of(Map.of("type","text","text",text))))),1_048_576),new CommandReadContext.Submit(session,principal.actor(),Optional.empty()));
        return ((CommandReceipt.TurnAccepted)receipt.result()).turnRef();
    }
    private static void boundary(PostgresSessionAuthority authority,Principal principal,SessionRef session,boolean seal) {
        authority.command(principal.owner(),key(),StrictJsonReader.read("{}".getBytes(StandardCharsets.UTF_8),1_048_576),seal
                ?new CommandReadContext.SealCommands(session,principal.actor(),Optional.empty())
                :new CommandReadContext.CloseNewWork(session,principal.actor(),Optional.empty()));
    }
    private static void assertCalls(TurnRef turn,long models,long tools) throws Exception {
        String sql="SELECT count(*) FROM managed_v1_test.calls c JOIN cfa_durable_submission t ON c.run_id=t.run_id::text WHERE t.turn_id=? AND c.kind=?";
        assertThat(number(sql,turn.turnId(),"MODEL")).isEqualTo(models);assertThat(number(sql,turn.turnId(),"TOOL")).isEqualTo(tools);
    }
    private static void awaitTerminal(PostgresDurableAgentApplication app,TurnRef turn) throws Exception {
        long end=System.nanoTime()+Duration.ofSeconds(30).toNanos();
        while(number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",turn.turnId())==0&&System.nanoTime()<end)Thread.sleep(25);
        assertThat(app.lastDeliveryFailure()).isEmpty();assertThat(number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",turn.turnId())).isEqualTo(1);
    }
    private static SessionContractSettings settings(int version) {
        var profile=version==1?v1:version==2?EffectiveProfile.withSessionUpdates(v1,4):EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(v1,4),2);
        return new SessionContractSettings(profile,releaseRef,NAMESPACE,2,8,8,catalog,(actor,owner,action)->true,
                ManagedV1Publication.sourceOwnerReads(published));
    }
    private static PostgresDurableAgentApplication application(boolean worker,int version) throws Exception {
        return new PostgresDurableAgentApplication(runtimeDatabase,DOMAIN,MessageDigest.getInstance("SHA-256").digest("configuration-inbox-key".getBytes(StandardCharsets.UTF_8)),catalog,publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100,32,8,Duration.ofMillis(20)),configuration->configuration.runtimeMode(ProcessRuntimeMode.INTERPRETED)
                .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(100),"configuration-test"))
                .worker(new DurableProcessEngineConfig.Worker(worker,null,Duration.ofSeconds(3),Duration.ofMillis(20),Duration.ofMillis(100),10000,32,1,1,1)),settings(version));
    }
    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile() throws Exception {
        Map<String,Object> value;
        try(InputStream input=ManagedTurnPauseConformanceTest.class.getResourceAsStream("/managed-v1/profile-template.value.json")) {value=JsonMapper.builder().build().readValue(input.readAllBytes(),Map.class);}
        Map<String,Object> execution=(Map<String,Object>)value.get("execution");execution.put("transactionDomainRef","managed-turn-pause-transaction");
        execution.put("qualificationRef","sha256:"+sha(json(Map.of("kind","TEST_INPUT_ONLY","releaseRef",releaseRef,"domain",DOMAIN))));
        return ProfileReaderV1.readEffective(json(Map.of("value",value,"digest","sha256:"+sha(json(value)))),1_048_576);
    }
    private static void failure(Runnable action,Reason reason) {assertThatThrownBy(action::run).isInstanceOfSatisfying(SessionAuthorityException.class,e->assertThat(e.reason()).isEqualTo(reason));}
    private static String key(){return "configuration-"+UUID.randomUUID();}
    private static byte[] json(Map<String,?> value){return ManagedV1Publication.canonical(value);}
    private static String sha(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    private static long number(String sql,Object...values)throws Exception{try(var c=database.getConnection();var s=c.prepareStatement(sql)){for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);try(var r=s.executeQuery()){assertThat(r.next()).isTrue();return r.getLong(1);}}}
    private static int execute(String sql,Object...values)throws Exception{try(var c=database.getConnection();var s=c.prepareStatement(sql)){for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);return s.executeUpdate();}}
}
