package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.service.PublishedRelease;
import java.sql.SQLException;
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
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.TurnView;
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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Consumer;
import javax.crypto.spec.SecretKeySpec;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.material.MaterialEnvelope;
import io.github.ohyusu.longo.durable.material.MaterialProtection;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionConfigurations;
import io.github.ohyusu.longo.durable.session.InteractionAuthorization;
import io.github.ohyusu.longo.durable.session.InteractionMaterialResolver;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.SessionConfigurationReader;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import tools.jackson.databind.json.JsonMapper;

/** Real source PostgreSQL and native execution; instance recovery is not a separate-JVM qualification. */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_SESSION_UPDATE_TEST_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
class ManagedSessionUpdateConformanceTest {
    private static final String DOMAIN = "managed-session-update-execution";
    private static final String NAMESPACE = "managed-session-update-storage";
    private static HikariDataSource database;
    private static ManagedV1Publication publication;
    private static ManagedReleaseCatalog catalog;
    private static String releaseRef;
    private static PublishedRelease published;
    private static EffectiveProfile v1;

    @BeforeAll
    static void prepare() throws Exception {
        var pool = new HikariConfig();
        pool.setDataSource(ManagedV1ConsumerConformanceTest.database("LONGO_MANAGED_SESSION_UPDATE_TEST_URL"));
        pool.setMaximumPoolSize(16); pool.setMinimumIdle(2); pool.setConnectionTimeout(10_000);
        database = new HikariDataSource(pool);
        DurablePostgresFixture.migrate(database);
        Flyway.configure().dataSource(database).table("cfa_session_schema_history")
                .baselineOnMigrate(true).baselineVersion("0").locations("classpath:db/longo/session")
                .load().migrate();
        assertThat(number("SELECT count(*) FROM cfa_durable_command")).isZero();
        ManagedV1Fixture.seed(database, "CONFIGURATION");
        publication = new ManagedV1Publication();
        var release = publication.publish(new ManagedV1Fixture(database));
        published = release;
        catalog = ManagedReleaseCatalog.of(List.of(release)); releaseRef = release.releaseRef();
        v1 = profile();
    }

    @AfterAll
    static void closePool() { if (database != null) database.close(); }

    @Test
    void originalV1AndQueuedConfigurationsSurviveUpdatesAndANewApplication() throws Exception {
        var principal = principal();
        SessionRef legacy;
        try (var app = application(false, false)) { legacy = create(app.sessionAuthority(), principal); }
        SessionRef session;
        TurnRef first, second, limited, restored;
        SessionConfiguration initial, firstUpdate;
        CommandReceipt updateReceipt;
        String updateKey = key();
        byte[] updateBody = json(Map.of("expectedRevision", "0", "maxToolCalls", "0"));
        try (var app = application(false, true)) {
            var authority = app.sessionAuthority();
            failure(() -> update(authority, principal, legacy, key(), updateBody), Reason.UNSUPPORTED);
            assertThat(number("SELECT count(*) FROM cfa_durable_session_head WHERE session_id=? AND configuration_ref IS NULL AND max_session_updates=0", legacy.sessionId())).isEqualTo(1);
            session = create(authority, principal);
            initial = authority.configuration(principal.owner(), session).configuration();
            first = submit(authority, principal, session, "first original configuration");
            second = submit(authority, principal, session, "second queued original configuration");
            var pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<CommandReceipt>> replies = new ArrayList<>();
                for (int i = 0; i < 8; i++) replies.add(pool.submit(() -> update(authority, principal, session, updateKey, updateBody)));
                updateReceipt = replies.get(0).get(10, TimeUnit.SECONDS);
                byte[] exact = CommandReceiptCodec.encode(updateReceipt).bytes();
                for (var reply : replies) assertThat(CommandReceiptCodec.encode(reply.get(10, TimeUnit.SECONDS)).bytes()).isEqualTo(exact);
            } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
            firstUpdate = ((CommandReceipt.SessionUpdated) updateReceipt.result()).configuration();
            assertThat(firstUpdate.revision()).isEqualTo(1);
            assertThat(firstUpdate.runLimits().maxToolCalls()).isZero();
            assertThat(number("SELECT count(*) FROM cfa_durable_command WHERE scope_ref=? AND kind='UPDATE_SESSION'", session.scope())).isEqualTo(1);
            failure(() -> update(authority, principal, session, key(), updateBody), Reason.CONFIG_REVISION_CONFLICT);
            failure(() -> update(authority, principal, session, key(), json(Map.of("expectedRevision", "1", "maxProviderTurns", "4096"))), Reason.CONFIGURATION_LIMIT_EXCEEDED);
            limited = submit(authority, principal, session, "new configuration forbids actual tool entry");
            var reset = update(authority, principal, session, key(), json(Map.of("expectedRevision", "1", "resetFields", List.of("maxToolCalls"))));
            var resetConfiguration = ((CommandReceipt.SessionUpdated) reset.result()).configuration();
            assertThat(SessionConfigurationCodec.limits(resetConfiguration.runLimits())).isEqualTo(SessionConfigurationCodec.limits(initial.runLimits()));
            restored = submit(authority, principal, session, "reset uses original creation ceiling");
            assertOriginalConfiguration(first, initial);
            assertOriginalConfiguration(second, initial);
            assertOriginalConfiguration(limited, firstUpdate);
            assertOriginalConfiguration(restored, resetConfiguration);
            assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isZero();
            assertThat(number("SELECT count(*) FROM cf_durable_run")).isZero();
            // A previous original root must not be recreated from current defaults or a later receipt.
            int removed = execute("DELETE FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? AND owner_kind='SESSION' AND owner_id=? AND digest=?", NAMESPACE, session.scope(), session.sessionId(), firstUpdate.digest().substring(7));
            assertThat(removed).isEqualTo(1);
            try {
                failure(() -> authority.configuration(principal.owner(), session), Reason.INTEGRITY_FAILURE);
                assertThat(number("SELECT count(*) FROM cfa_durable_content WHERE tenant=? AND digest=?", NAMESPACE, firstUpdate.digest().substring(7))).isEqualTo(1);
            } finally {
                execute("INSERT INTO cfa_durable_material_root(scope_ref,owner_kind,owner_id,tenant,digest,schema_id) VALUES(?,'SESSION',?,?,?,?)", session.scope(), session.sessionId(), NAMESPACE, firstUpdate.digest().substring(7), SessionConfiguration.SCHEMA);
            }
            assertThat(authority.configuration(principal.owner(), session).configuration()).isEqualTo(resetConfiguration);
        }
        try (var app = application(true, true)) {
            var authority = app.sessionAuthority();
            assertThat(CommandReceiptCodec.encode(update(authority, principal, session, updateKey, updateBody)).bytes())
                    .isEqualTo(CommandReceiptCodec.encode(updateReceipt).bytes());
            app.start();
            for (var turn : List.of(first, second, limited, restored)) awaitTerminal(app, turn);
            assertThat(authority.turn(principal.owner(), first).termination()).contains(TurnView.TerminationReason.COMPLETED);
            assertThat(authority.turn(principal.owner(), second).termination()).contains(TurnView.TerminationReason.COMPLETED);
            assertThat(authority.turn(principal.owner(), limited).termination()).contains(TurnView.TerminationReason.FAILED);
            assertThat(authority.turn(principal.owner(), restored).termination()).contains(TurnView.TerminationReason.COMPLETED);
            assertCalls(first, 2, 1); assertCalls(second, 2, 1); assertCalls(limited, 1, 0); assertCalls(restored, 2, 1);
            for (var turn : List.of(first, second, limited, restored)) {
                assertThat(number("SELECT count(*) FROM cfa_durable_submission t JOIN cfa_durable_admission a USING(scope_id,request_id) JOIN cfa_durable_command c ON c.command_id=t.submit_command_id WHERE t.turn_id=? AND t.configuration_ref=a.configuration_ref AND t.configuration_ref=c.configuration_ref", turn.turnId())).isEqualTo(1);
            }
        }
        long beforeHistoricalRead = number("SELECT count(*) FROM managed_v1_test.calls");
        assertHistoricalRunConfiguration(first, initial);
        assertHistoricalRunConfiguration(second, initial);
        assertHistoricalRunConfiguration(limited, firstUpdate);
        // A historical Run keeps its original prefix even when a later configuration is unavailable.
        SessionConfiguration later = readConfiguration(session, 4, new QueryProbe());
        removeRoot(session, "SESSION", session.sessionId(), later);
        try {
            assertHistoricalRunConfiguration(limited, firstUpdate);
            assertThatThrownBy(() -> readConfiguration(session, 4, new QueryProbe()))
                    .isInstanceOfSatisfying(SessionAuthorityException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INTEGRITY_FAILURE));
        } finally { restoreRoot(session, "SESSION", session.sessionId(), later); }
        assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isEqualTo(beforeHistoricalRead);
    }

    @Test
    void revisionCompetitionQuotaAndSealingKeepOriginalReceiptsAndControlSlots() throws Exception {
        var principal = principal();
        long callsBefore = number("SELECT count(*) FROM managed_v1_test.calls");
        try (var app = application(false, true)) {
            var authority = app.sessionAuthority(); SessionRef session = create(authority, principal);
            TurnRef queued = submit(authority, principal, session, "cancel without dispatch after update quota");
            String key = key(); byte[] body = json(Map.of("expectedRevision", "0", "maxToolCalls", "0"));
            var executor = Executors.newFixedThreadPool(2);
            List<Future<Object>> replies = new ArrayList<>();
            try {
                for (int i = 0; i < 2; i++) replies.add(executor.submit(() -> {
                    try { return update(authority, principal, session, key(), body); }
                    catch (SessionAuthorityException failure) { return failure.reason(); }
                }));
                List<Object> results = List.of(replies.get(0).get(10, TimeUnit.SECONDS), replies.get(1).get(10, TimeUnit.SECONDS));
                assertThat(results.stream().filter(CommandReceipt.class::isInstance).count()).isEqualTo(1);
                assertThat(results.stream().filter(Reason.CONFIG_REVISION_CONFLICT::equals).count()).isEqualTo(1);
            } finally { executor.shutdownNow(); assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
            CommandReceipt original = update(authority, principal, session, key, json(Map.of("expectedRevision", "1", "maxToolCalls", "0")));
            for (int revision = 2; revision < 4; revision++) update(authority, principal, session, key(), json(Map.of("expectedRevision", Integer.toString(revision), "maxToolCalls", "0")));
            failure(() -> update(authority, principal, session, key(), json(Map.of("expectedRevision", "4", "maxToolCalls", "0"))), Reason.CAPACITY_EXCEEDED);
            authority.command(principal.owner(), key(), StrictJsonReader.read("{}".getBytes(StandardCharsets.UTF_8), 1_048_576), new CommandReadContext.Cancel(queued, principal.actor(), Optional.empty()));
            boundary(authority, principal, session, false); boundary(authority, principal, session, true);
            assertThat(CommandReceiptCodec.encode(update(authority, principal, session, key, json(Map.of("expectedRevision", "1", "maxToolCalls", "0")))).bytes())
                    .isEqualTo(CommandReceiptCodec.encode(original).bytes());
            failure(() -> update(authority, principal, session, key(), json(Map.of("expectedRevision", "4", "maxToolCalls", "0"))), Reason.COMMANDS_SEALED);
            assertThat(number("SELECT count(*) FROM cfa_durable_session_head WHERE session_id=? AND accepted_update_count=4 AND configuration_revision=4 AND lifecycle='SEALED'", session.sessionId())).isEqualTo(1);
            assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isEqualTo(callsBefore);
            assertThat(number("SELECT count(*) FROM cfa_durable_admission WHERE session_id=?", session.sessionId())).isZero();
        }
    }

    @Test
    void configurationHistorySqlCountDoesNotGrowWithItsOriginalRevision() throws Exception {
        var principal = principal();
        List<Integer> counts = new ArrayList<>();
        try (var app = application(false, 64)) {
            SessionRef session = create(app.sessionAuthority(), principal);
            for (int revision = 0; revision < 64; revision++) {
                CommandReceipt accepted = update(app.sessionAuthority(), principal, session, key(),
                        json(Map.of("expectedRevision", Integer.toString(revision), "maxToolCalls", "0")));
                if (revision == 0 || revision == 7 || revision == 63) {
                    QueryProbe probe = new QueryProbe();
                    SessionConfiguration observed = readConfiguration(session, 64, probe);
                    assertThat(observed).isEqualTo(((CommandReceipt.SessionUpdated) accepted.result()).configuration());
                    counts.add(probe.queries);
                }
            }
        }
        System.out.println("configuration-history: protected=" + configuredProtection().isPresent()
                + ", revisions=[1,8,64], SELECT executions=" + counts);
        assertThat(counts).hasSize(3).containsOnly(counts.get(0));
        assertThat(counts.get(0)).isLessThanOrEqualTo(4);
    }

    @Test
    void configurationHistoryRejectsMissingRootsAndMalformedOriginalEvidence() throws Exception {
        var principal = principal();
        try (var app = application(false, true)) {
            SessionRef session = create(app.sessionAuthority(), principal);
            SessionConfiguration ancestor = null;
            for (int revision = 0; revision < 3; revision++) {
                var accepted = update(app.sessionAuthority(), principal, session, key(),
                        json(Map.of("expectedRevision", Integer.toString(revision), "maxToolCalls", "0")));
                if (revision == 0) ancestor = ((CommandReceipt.SessionUpdated) accepted.result()).configuration();
            }
            SessionConfiguration original = Objects.requireNonNull(ancestor);
            SessionConfiguration expected = readConfiguration(session, 4, new QueryProbe());
            for (String kind : List.of("SESSION", "COMMAND")) {
                String owner = kind.equals("SESSION") ? session.sessionId() : original.commandRef().orElseThrow().commandId();
                removeRoot(session, kind, owner, original);
                try { rejectedHistory(session, new QueryProbe()); }
                finally { restoreRoot(session, kind, owner, original); }
                assertThat(readConfiguration(session, 4, new QueryProbe())).isEqualTo(expected);
            }
            byte[] retained;
            try (var c = database.getConnection(); var q = c.prepareStatement("SELECT content FROM cfa_durable_content WHERE tenant=? AND digest=?")) {
                q.setString(1, NAMESPACE); q.setString(2, original.digest().substring(7));
                try (var rows = q.executeQuery()) { assertThat(rows.next()).isTrue(); retained = rows.getBytes(1); }
            }
            byte[] damaged = retained.clone(); damaged[damaged.length - 1] ^= 1;
            assertThat(execute("UPDATE cfa_durable_content SET content=? WHERE tenant=? AND digest=?",
                    damaged, NAMESPACE, original.digest().substring(7))).isOne();
            try { rejectedHistory(session, new QueryProbe()); }
            finally {
                assertThat(execute("UPDATE cfa_durable_content SET content=? WHERE tenant=? AND digest=?",
                        retained, NAMESPACE, original.digest().substring(7))).isOne();
            }
            List<Consumer<List<Map<String,Object>>>> faults = List.of(
                    rows -> damageBytes(rows.get(1), "intent_bytes"),
                    rows -> damageBytes(rows.get(1), "receipt_bytes"),
                    rows -> wrongPreviousReference(rows.get(1)),
                    rows -> rows.remove(1),
                    rows -> rows.add(1, new LinkedHashMap<>(rows.get(1))),
                    rows -> Collections.swap(rows, 1, 2));
            for (var fault : faults) {
                QueryProbe probe = new QueryProbe(); probe.mutation = fault;
                rejectedHistory(session, probe);
                assertThat(probe.mutated).as("The actual prefix result must receive the fault").isTrue();
            }
            assertThat(readConfiguration(session, 4, new QueryProbe())).isEqualTo(expected);
        }
    }

    private static SessionConfiguration readConfiguration(SessionRef session, int maximum, QueryProbe probe) throws Exception {
        try (var c = database.getConnection()) {
            c.setAutoCommit(false);
            try {
                return PostgresSessionConfigurations.current(traced(c, probe), settings(maximum), DOMAIN, session).orElseThrow();
            } finally { c.rollback(); }
        }
    }

    private static void rejectedHistory(SessionRef session, QueryProbe probe) {
        assertThatThrownBy(() -> readConfiguration(session, 4, probe))
                .isInstanceOfSatisfying(SessionAuthorityException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INTEGRITY_FAILURE));
    }

    private static void removeRoot(SessionRef session, String kind, String owner, SessionConfiguration value) throws Exception {
        assertThat(execute("DELETE FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? AND owner_kind=? AND owner_id=? AND digest=? AND schema_id=?",
                NAMESPACE, session.scope(), kind, owner, value.digest().substring(7), SessionConfiguration.SCHEMA)).isOne();
    }

    private static void restoreRoot(SessionRef session, String kind, String owner, SessionConfiguration value) throws Exception {
        assertThat(execute("INSERT INTO cfa_durable_material_root(tenant,scope_ref,owner_kind,owner_id,digest,schema_id) VALUES(?,?,?,?,?,?)",
                NAMESPACE, session.scope(), kind, owner, value.digest().substring(7), SessionConfiguration.SCHEMA)).isOne();
    }

    private static void damageBytes(Map<String,Object> row, String field) {
        byte[] value = ((byte[]) row.get(field)).clone(); value[value.length - 1] ^= 1; row.put(field, value);
    }

    private static void wrongPreviousReference(Map<String,Object> row) {
        String ref = (String) row.get("configuration_ref");
        byte[] bytes = PostgresMaterialStorage.decodeStored(NAMESPACE, configuredProtection(), ref, SessionConfiguration.SCHEMA,
                (byte[]) row.get("content"), (String) row.get("storage_format"), (String) row.get("plaintext_schema"));
        SessionConfiguration original = SessionConfigurationReader.read(bytes, "sha256:" + ref);
        SessionConfiguration wrong = SessionConfiguration.of(original.sessionRef(), original.revision(), original.commandRef(),
                Optional.of(original.digest()), original.effectiveAfterCommandRevision(), original.runLimits(), original.ceiling());
        assertThat(SessionConfigurationReader.read(wrong.bytes(), wrong.digest())).isEqualTo(wrong);
        CommandReceipt accepted = CommandReceiptReader.read((byte[]) row.get("receipt_bytes"));
        CommandReceipt altered = CommandReceipt.of(accepted.commandRef(), accepted.kind(), accepted.intentFingerprint(),
                accepted.admittedRevision(), accepted.acceptedAt(), accepted.effectiveProfile(), CommandReceipt.SessionUpdated.of(wrong));
        byte[] receipt = CommandReceiptCodec.encode(altered).bytes();
        row.put("configuration_ref", wrong.digest().substring(7));
        row.put("session_root", wrong.digest().substring(7)); row.put("command_root", wrong.digest().substring(7));
        row.put("content", configuredProtection().map(p -> MaterialEnvelope.seal(wrong.bytes(), SessionConfiguration.SCHEMA, p.identity(), p.writeKey())).orElseGet(wrong::bytes));
        row.put("receipt_bytes", receipt); row.put("receipt_digest", EvidenceDigests.sha256(receipt));
    }

    private static final class QueryProbe {
        int queries;
        boolean mutated;
        Consumer<List<Map<String,Object>>> mutation;
    }

    private static Connection traced(Connection original, QueryProbe probe) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    Object result = invoke(original, method, args);
                    if (!method.getName().equals("prepareStatement") || !(result instanceof PreparedStatement statement)) return result;
                    String sql = (String) args[0];
                    return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                            (ignored, operation, values) -> {
                                if (!operation.getName().equals("executeQuery")) return invoke(statement, operation, values);
                                probe.queries++;
                                ResultSet rows = (ResultSet) invoke(statement, operation, values);
                                if (probe.mutation == null || !sql.startsWith("WITH configuration_prefix AS ")) return rows;
                                // Fault injection changes only the returned projection, never immutable command rows.
                                List<Map<String,Object>> projected = new ArrayList<>();
                                var metadata = rows.getMetaData();
                                try (rows) {
                                    while (rows.next()) {
                                        Map<String,Object> row = new LinkedHashMap<>();
                                        for (int column = 1; column <= metadata.getColumnCount(); column++)
                                            row.put(metadata.getColumnLabel(column), rows.getObject(column));
                                        projected.add(row);
                                    }
                                }
                                probe.mutation.accept(projected); probe.mutated = true;
                                return projectedRows(projected);
                            });
                });
    }

    private static ResultSet projectedRows(List<Map<String,Object>> rows) {
        int[] position = {-1};
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("next")) return ++position[0] < rows.size();
                    if (method.getName().equals("close")) return null;
                    if (method.getName().equals("isClosed")) return false;
                    if (args == null || args.length != 1 || !(args[0] instanceof String column))
                        throw new UnsupportedOperationException(method.getName());
                    Map<String,Object> row = rows.get(position[0]);
                    if (!row.containsKey(column)) throw new SQLException("Unknown projected column");
                    Object value = row.get(column);
                    return switch (method.getName()) {
                        case "getString" -> value == null ? null : value.toString();
                        case "getLong" -> value == null ? 0L : ((Number) value).longValue();
                        case "getBytes", "getTimestamp", "getObject" -> value;
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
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
    private static CommandReceipt update(PostgresSessionAuthority authority,Principal principal,SessionRef session,String key,byte[] body) {
        return authority.command(principal.owner(),key,StrictJsonReader.read(body,1_048_576),new CommandReadContext.UpdateSession(session,principal.actor(),Optional.empty()));
    }
    private static void boundary(PostgresSessionAuthority authority,Principal principal,SessionRef session,boolean seal) {
        authority.command(principal.owner(),key(),StrictJsonReader.read("{}".getBytes(StandardCharsets.UTF_8),1_048_576),seal
                ?new CommandReadContext.SealCommands(session,principal.actor(),Optional.empty())
                :new CommandReadContext.CloseNewWork(session,principal.actor(),Optional.empty()));
    }
    private static void assertOriginalConfiguration(TurnRef turn,SessionConfiguration expected) throws Exception {
        try(var c=database.getConnection();var s=c.prepareStatement("SELECT t.configuration_ref,t.request_payload,c.configuration_ref FROM cfa_durable_submission t JOIN cfa_durable_command c ON c.command_id=t.submit_command_id WHERE t.turn_id=?")) {
            s.setString(1,turn.turnId());try(var r=s.executeQuery()) {assertThat(r.next()).isTrue();assertThat(r.getString(1)).isEqualTo(expected.digest().substring(7));assertThat(r.getString(3)).isEqualTo(r.getString(1));assertThat(SessionConfigurationCodec.limits(DurableAgentCommand.decode(r.getBytes(2)).request().limits())).isEqualTo(SessionConfigurationCodec.limits(expected.runLimits()));assertThat(r.next()).isFalse();}
        }
    }
    private static void assertHistoricalRunConfiguration(TurnRef turn, SessionConfiguration expected) throws Exception {
        // Consume an actual original native materialization request from a new evidence reader.
        // No original Run, frame, receipt or authority record is constructed by the test.
        try (var c=database.getConnection()) {
            c.setAutoCommit(false);
            try (var statement=c.prepareStatement("SELECT r.request_digest FROM cfa_durable_receipt r JOIN cfa_durable_admission a ON r.run_id=a.run_id::text WHERE a.scope_id=? AND a.turn_id=? AND r.tenant=? AND r.operation='materialize' ORDER BY r.effect_id LIMIT 1")) {
                statement.setString(1,DOMAIN);statement.setString(2,turn.turnId());statement.setString(3,NAMESPACE);
                try(var rows=statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    var documents=new EvidenceDocuments(
                            new PostgresDurableEvidenceStore(database,NAMESPACE,10,configuredProtection()));
                    var frame=documents.read(rows.getString(1),DurableAgentFrame.class);
                    var original=PostgresSessionConfigurations.verifyRun(c,settings(true),DOMAIN,frame);
                    assertThat(original).contains(expected);
                }
            } finally { c.rollback(); }
        }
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
    private static SessionContractSettings settings(boolean updates) { return settings(updates ? 4 : 0); }
    private static SessionContractSettings settings(int maximum) {
        var profile=maximum>0?EffectiveProfile.withSessionUpdates(v1,maximum):v1;
        return new SessionContractSettings(profile,releaseRef,NAMESPACE,2,8,8,catalog,(actor,owner,action)->true,
                InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE, configuredProtection(),
                ManagedV1Publication.sourceOwnerReads(published));
    }
    private static Optional<MaterialProtection> configuredProtection() {
        if (!"true".equals(System.getenv("LONGO_MANAGED_SESSION_UPDATE_PROTECTED"))) return Optional.empty();
        byte[] bytes = new byte[32]; Arrays.fill(bytes, (byte) 73);
        var key = new MaterialEnvelope.KeyMaterial("configuration-test-key-authority", "configuration-test-key",
                new SecretKeySpec(bytes, "AES"));
        return Optional.of(new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE,
                new ScopeContext("configuration-test-authority", "configuration-test-tenant", "configuration-test-app")),
                key, MaterialEnvelope.KeyRing.of(key)));
    }
    private static PostgresDurableAgentApplication application(boolean worker,boolean updates) throws Exception {
        return application(worker, updates ? 4 : 0);
    }
    private static PostgresDurableAgentApplication application(boolean worker,int maximum) throws Exception {
        return new PostgresDurableAgentApplication(database,DOMAIN,MessageDigest.getInstance("SHA-256").digest("configuration-inbox-key".getBytes(StandardCharsets.UTF_8)),catalog,publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100,32,8,Duration.ofMillis(20)),configuration->configuration.runtimeMode(ProcessRuntimeMode.INTERPRETED)
                .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(100),"configuration-test"))
                .worker(new DurableProcessEngineConfig.Worker(worker,null,Duration.ofSeconds(3),Duration.ofMillis(20),Duration.ofMillis(100),10000,32,1,1,1)),settings(maximum));
    }
    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile() throws Exception {
        Map<String,Object> value;
        try(InputStream input=ManagedSessionUpdateConformanceTest.class.getResourceAsStream("/managed-v1/profile-template.value.json")) {value=JsonMapper.builder().build().readValue(input.readAllBytes(),Map.class);}
        Map<String,Object> execution=(Map<String,Object>)value.get("execution");execution.put("transactionDomainRef","managed-session-update-transaction");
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
