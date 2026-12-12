package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.admission.PostgresDurableAgentInbox;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.effect.*;
import io.github.ohyusu.longo.durable.evidence.*;
import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunResult;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.*;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import com.alibaba.compileflow.engine.*;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.spec.SecretKeySpec;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.*;

/**
 * Real native Wait -> PostgreSQL application receipt -> delayed encrypted Inbox closure.
 * The fixed fixture selects WAIT; this does not qualify full managed Session authorization.
 */
@EnabledIfEnvironmentVariable(named="LONGO_DURABLE_TEST_URL",matches=".+")
class PostgresLateWaitNotificationConformanceTest {
    private static PGSimpleDataSource admin;
    private static HikariDataSource database;
    private static String ownedDatabase;

    @BeforeAll static void schema() throws SQLException {
        admin = configuredDataSource();
        String name = "longo_late_wait_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + name + " TEMPLATE template0");
            ownedDatabase = name;
        }
        var source = configuredDataSource();
        source.setDatabaseName(name);
        source.setCurrentSchema("public");
        Flyway.configure().dataSource(source).schemas("public").defaultSchema("public")
                .locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        String schema = "longo_wait_evidence";
        source.setCurrentSchema(schema + ",public");
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .table("cfa_evidence_schema_history").locations("classpath:db/longo/durable").load().migrate();
        // Reuse physical connections for worker and observer polls. Each borrow still
        // owns its transaction, and the pool closes before the fixture drops its database.
        var pool = new HikariConfig();
        pool.setDataSource(source);
        pool.setMaximumPoolSize(16);
        pool.setMinimumIdle(2);
        database = new HikariDataSource(pool);
        // Only the columns consumed by the production Inbox closure participant are needed here.
        try(var c=database.getConnection();var s=c.createStatement()) {
            s.execute("ALTER TABLE cfa_durable_inbox ADD context_request_id varchar(160), ADD context_wake_observed_at timestamptz, ADD context_wake_resolution varchar(16)");
        }
    }

    private static PGSimpleDataSource configuredDataSource() {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("LONGO_DURABLE_TEST_URL"));
        source.setUser(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        return source;
    }

    @AfterAll static void dropOwnedDatabase() throws SQLException {
        if (database != null) database.close();
        if (ownedDatabase == null) return;
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP DATABASE " + ownedDatabase);
            ownedDatabase = null;
        }
    }

    static Stream<Arguments> timeoutCases(){return Arrays.stream(ProcessRuntimeMode.values()).flatMap(mode->Stream.of(Arguments.of(mode,true),Arguments.of(mode,false)));}

    @ParameterizedTest(name="{0}: immediate expiry={1}") @MethodSource("timeoutCases")
    void timeoutReceiptPrecedesNotificationAndSurvivesWaitCleanup(ProcessRuntimeMode mode,boolean immediate)throws Exception {
        String tenant=UUID.randomUUID().toString();String run=UUID.randomUUID().toString();
        var evidence=new PostgresDurableEvidenceStore(database,tenant,5);var documents=new EvidenceDocuments(evidence);
        // The application timestamp must remain independent of the native timeout.
        Instant observed = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);
        Origin origin;
        var inputFrame=new AtomicReference<String>();var prepared=new AtomicReference<DurableContextContinuation>();
        var effectId=new AtomicReference<String>();var events=new CopyOnWriteArrayList<OutboundEvent>();
        DurableContextControllerAuthority authority=new DurableContextControllerAuthority() {
            public Selection load(Origin value,String input,DurableEffectContext effect){inputFrame.set(input);return new Selection(SelectionKind.WAIT,null,null);}
            public Observation dispatch(Origin o,Work w,DurableEffectContext e){throw new AssertionError();}
            public void record(Origin o,Work w,String id,String ref,DurableEffectContext e){throw new AssertionError();}
            public void wakeAccepted(Origin o,DurableWaitObservation observation,Wake wake,DurableEffectContext effect) {
                assertThat(wake).isNull();assertThat(observation.outcome()).isEqualTo(WaitOutcome.TIMED_OUT);
                assertThat(observation.observedAt()).isEqualTo(observed);assertThat(inboxCount(tenant)).isZero();
                var request=documents.read(evidence.receipt(run,observation.requestId(),"context-load:result",inputFrame.get()).orElseThrow(),DurableContextContinuation.class);
                assertThat(request.waitRequestId()).isEqualTo(observation.requestId());prepared.set(request);effectId.set(effect.effectId());
                evidence.confirm(run,observation.requestId(),"context-wait",request.frameRef(),documents.save(new DurableContextProcessActions.WakeObservation(observation,wake)));
            }
        };
        var actions=new DurableContextProcessActions(authority,evidence,Clock.fixed(observed,ZoneOffset.UTC));
        var resolver=new ProcessComponentResolver(){public <T>T resolve(String name,Class<T> type){return type.cast(actions);}};
        var resources=ExtensionResources.builder().bind(DurableEvidenceStore.class,evidence)
                .bind(DurableAgentPublication.class,DurableAgentPublication.NONE)
                .bind(DurableAgentEventDestination.class,events::add).build();
        var config=DurableProcessEngineConfig.builder(new PostgresDurableStore(database)).runtimeMode(mode)
                .extensionResources(resources).shutdownTimeout(Duration.ofSeconds(5)).build();
        ProcessRunId id=new ProcessRunId(run);DurableContextContinuation result;
        try(var engine=DurableProcessEngineFactory.create(config,resolver)) {
            // The wait uses database time. Start its budget only once the engine is ready.
            Instant deadline;
            try (var connection = database.getConnection(); var statement = connection.createStatement();
                    var row = statement.executeQuery("SELECT clock_timestamp()")) {
                assertThat(row.next()).isTrue();
                deadline = row.getTimestamp(1).toInstant().plusSeconds(immediate ? -1 : 10)
                        .truncatedTo(ChronoUnit.MILLIS);
            }
            origin = new Origin(1, run, "a".repeat(64), deadline);
            engine.start(id,ProcessDefinition.inline(ProcessModelType.TBBPM,DurableManagedProcess.DEFINITION.code(),definition()),
                    Map.of("contextController",actions.initial(origin),"contextDeadline",deadline));
            engine.startWorkers();long end=System.nanoTime()+Duration.ofSeconds(30).toNanos();
            while(!(engine.getRunResult(id) instanceof ProcessRunResult.Succeeded)&&System.nanoTime()<end)Thread.sleep(20);
            assertThat(engine.getRunResult(id)).isInstanceOf(ProcessRunResult.Succeeded.class);
            result=(DurableContextContinuation)((ProcessRunResult.Succeeded)engine.getRunResult(id)).output().get("result");
            if(!immediate)while(events.stream().noneMatch(e->e.runId().equals(id)&&e.eventType().equals("WAIT_COMMITTED"))&&System.nanoTime()<end)Thread.sleep(20);
        }
        var notification=events.stream().filter(e->e.runId().equals(id)&&e.eventType().equals("WAIT_COMMITTED")).findFirst();
        if(immediate)assertThat(notification).isEmpty();else assertThat(notification).isPresent();
        var pending=prepared.get();assertThat(pending).isNotNull();assertThat(inboxCount(tenant)).isZero();
        String original=evidence.receipt(run,pending.waitRequestId(),"context-wait",pending.frameRef()).orElseThrow();
        var retained=documents.read(original,DurableContextProcessActions.WakeObservation.class);
        try(var c=database.getConnection();var s=c.prepareStatement("DELETE FROM public.cf_durable_wait WHERE run_id=?")) {
            s.setObject(1,UUID.fromString(run));assertThat(s.executeUpdate()).isEqualTo(1);
        }
        var reopened=new DurableContextProcessActions(authority,new PostgresDurableEvidenceStore(database,tenant,5),Clock.fixed(observed.plusSeconds(600),ZoneOffset.UTC));
        assertThat(reopened.wake(pending,null,null,effectId.get())).isEqualTo(result);
        assertThat(evidence.receipt(run,pending.waitRequestId(),"context-wait",pending.frameRef())).contains(original);
        if(immediate)return; // The native kernel emits no token notification for an already expired Wait.
        var event=notification.orElseThrow();
        var inbox=new PostgresDurableAgentInbox(database,tenant,new SecretKeySpec(new byte[32],"AES"));
        for(int attempt=0;attempt<2;attempt++) {
            inbox.deliver(event);
            try(var c=database.getConnection()) {
                c.setAutoCommit(false);
                var source=PostgresSessionContextWakes.source(inbox.read(c,event.eventId()),origin,documents);
                assertThat(source.requestId()).isEqualTo(pending.waitRequestId());assertThat(source.frameRef()).isEqualTo(pending.frameRef());
                try(var bind=c.prepareStatement("UPDATE cfa_durable_inbox SET context_request_id=? WHERE tenant=? AND event_id=? AND context_request_id IS NULL")) {
                    bind.setString(1,source.requestId());bind.setString(2,tenant);bind.setObject(3,event.eventId());bind.executeUpdate();
                }
                PostgresSessionContextWakes.close(c,tenant,event.eventId(),retained.waitObservation());c.commit();
            }
        }
        try(var c=database.getConnection();var s=c.prepareStatement("SELECT resolved,context_wake_resolution,context_wake_observed_at FROM cfa_durable_inbox WHERE tenant=? AND event_id=?")) {
            s.setString(1,tenant);s.setObject(2,event.eventId());try(var rows=s.executeQuery()) {
                assertThat(rows.next()).isTrue();assertThat(rows.getBoolean(1)).isTrue();assertThat(rows.getString(2)).isEqualTo("TIMED_OUT");
                assertThat(rows.getTimestamp(3).toInstant()).isEqualTo(observed);assertThat(rows.next()).isFalse();
            }
        }
    }
    private static long inboxCount(String tenant) {
        try(var c=database.getConnection();var s=c.prepareStatement("SELECT count(*) FROM cfa_durable_inbox WHERE tenant=?")) {
            s.setString(1,tenant);try(var rows=s.executeQuery()){rows.next();return rows.getLong(1);}
        }catch(SQLException failure){throw new IllegalStateException(failure);}
    }
    private static String definition(){return """
      <bpm code="durable-agent-managed-v1" name="late notification fixture">
        <var name="contextController" dataType="io.github.ohyusu.longo.durable.context.DurableContextContinuation" inOutType="param"/>
        <var name="contextDeadline" dataType="java.time.Instant" inOutType="param"/>
        <var name="contextWake" dataType="io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority$Wake" inOutType="inner"/>
        <var name="contextWait" dataType="com.alibaba.compileflow.durable.api.wait.WaitOutcome" inOutType="inner"/>
        <var name="result" dataType="io.github.ohyusu.longo.durable.context.DurableContextContinuation" inOutType="return"/>
        <start id="start"><transition to="contextLoad"/></start>
        <autoTask id="contextLoad"><action type="bean" execution="effect" bean="compileflowDurableContextActions" class="io.github.ohyusu.longo.durable.context.DurableContextProcessActions" method="load">
          <input source="contextController" target="input" dataType="io.github.ohyusu.longo.durable.context.DurableContextContinuation"/>
          <input metadata="effectId" target="effectId" dataType="java.lang.String"/>
          <output target="contextController" dataType="io.github.ohyusu.longo.durable.context.DurableContextContinuation"/>
          <effectPolicy recovery="retry" maxAttempts="3" recoveryDelay="PT0.1S" maxRecoveryDuration="PT30S"/>
        </action><transition to="contextControllerWait"/></autoTask>
        <waitTask id="contextControllerWait" event="contextChanged" deadlineAtExpression="contextDeadline" outcomeVariable="contextWait"><output source="contextWake" target="contextWake"/><transition to="contextAcceptWake"/></waitTask>
        <autoTask id="contextAcceptWake"><action type="bean" execution="effect" bean="compileflowDurableContextActions" class="io.github.ohyusu.longo.durable.context.DurableContextProcessActions" method="wake">
          <input source="contextController" target="input" dataType="io.github.ohyusu.longo.durable.context.DurableContextContinuation"/>
          <input source="contextWake" target="wake" dataType="io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority$Wake"/>
          <input source="contextWait" target="waitOutcome" dataType="com.alibaba.compileflow.durable.api.wait.WaitOutcome"/>
          <input metadata="effectId" target="effectId" dataType="java.lang.String"/>
          <output target="result" dataType="io.github.ohyusu.longo.durable.context.DurableContextContinuation"/>
          <effectPolicy recovery="retry" maxAttempts="3" recoveryDelay="PT0.1S" maxRecoveryDuration="PT30S"/>
        </action><transition to="end"/></autoTask><end id="end"/>
      </bpm>
      """;}
}
