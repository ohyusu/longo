package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.session.InteractionAuthorization;
import io.github.ohyusu.longo.durable.session.InteractionMaterialResolver;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.TurnView;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedReleaseCatalog;
import io.github.ohyusu.longo.service.PublishedRelease;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;

/** Actual Session reads on a one-connection pool; no simulated authority or external Provider. */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_CONNECTION_TEST_URL", matches = ".+")
class ManagedSessionConnectionConformanceTest {
    private static final String DOMAIN = "managed-connection-execution";
    private static final String NAMESPACE = "managed-connection-storage";
    private static HikariDataSource database;
    private static ManagedV1Publication publication;
    private static PublishedRelease published;
    private static ManagedReleaseCatalog catalog;
    private static EffectiveProfile profile;

    @BeforeAll
    static void prepare() throws Exception {
        var configuration = new HikariConfig();
        configuration.setDataSource(DurablePostgresFixture.fromEnvironment("LONGO_MANAGED_CONNECTION_TEST_URL"));
        configuration.setMaximumPoolSize(8);
        configuration.setMinimumIdle(0);
        configuration.setConnectionTimeout(1_000);
        database = new HikariDataSource(configuration);
        DurablePostgresFixture.migrate(database);
        Flyway.configure().dataSource(database).table("cfa_session_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo/session").load().migrate();
        ManagedV1Fixture.seed(database, "CONNECTION");
        publication = new ManagedV1Publication();
        published = publication.publish(new ManagedV1Fixture(database));
        catalog = ManagedReleaseCatalog.of(List.of(published));
        profile = profile();
    }

    @AfterAll
    static void closePool() {
        if (database != null) database.close();
    }

    @Test
    void publishedHistoryTurnAndSnapshotUseTheOriginalConnection() throws Exception {
        String subject = key();
        var actor = new IntentActor("connection-consumer", subject, ActorKind.HUMAN);
        var owner = new TrustedOwner(actor, "sha256:" + digest(subject.getBytes(StandardCharsets.UTF_8)), action -> true);
        SessionRef session;
        TurnRef turn;
        try (var application = application(true)) {
            var authority = application.sessionAuthority();
            var created = authority.command(owner, key(), document(Map.of()),
                    new CommandReadContext.Create(authority.creationScope(owner).scope(), actor, Optional.empty()));
            session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
            var submitted = authority.command(owner, key(),
                    document(Map.of("input", Map.of("content", List.of(Map.of("type", "text", "text", "read order"))))),
                    new CommandReadContext.Submit(session, actor, Optional.empty()));
            turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
            application.start();
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                    turn.turnId()) == 0 && System.nanoTime() < deadline) Thread.sleep(25);
            assertThat(application.lastDeliveryFailure()).isEmpty();
            assertThat(number("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                    turn.turnId())).isOne();
            assertThat(authority.turn(owner, turn).termination()).contains(TurnView.TerminationReason.COMPLETED);
        }

        // Execution has settled and the worker owner is closed. Only the three actual read paths run below.
        database.setMaximumPoolSize(1);
        database.getHikariPoolMXBean().softEvictConnections();
        long calls = number("SELECT count(*) FROM managed_v1_test.calls");
        long head = number("SELECT head_position FROM cfa_durable_session_head WHERE session_id=?", session.sessionId());
        try (var application = application(false)) {
            PostgresSessionAuthority authority = application.sessionAuthority();
            assertAll(
                    () -> assertThat(authority.history(owner, session, 16).messages()).hasSize(4),
                    () -> {
                        var view = authority.turn(owner, turn);
                        assertThat(view.state()).isEqualTo(TurnView.State.TERMINAL);
                        assertThat(view.termination()).contains(TurnView.TerminationReason.COMPLETED);
                        assertThat(view.result()).isPresent();
                        assertThat(view.sourceResult()).hasValueSatisfying(value ->
                                assertThat(value).isInstanceOf(DurableAgentResult.Completed.class));
                    },
                    () -> assertThat(authority.snapshot(owner, session)).isNotNull());
        }
        assertThat(number("SELECT count(*) FROM managed_v1_test.calls")).isEqualTo(calls);
        assertThat(number("SELECT head_position FROM cfa_durable_session_head WHERE session_id=?",
                session.sessionId())).isEqualTo(head);
        assertThat(database.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    private static PostgresDurableAgentApplication application(boolean worker) throws Exception {
        var settings = new SessionContractSettings(profile, published.releaseRef(), NAMESPACE, 2, 8, 8, catalog,
                (actor, owner, action) -> true, InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE,
                Optional.empty(), ManagedV1Publication.sourceOwnerReads(published));
        return new PostgresDurableAgentApplication(database, DOMAIN,
                MessageDigest.getInstance("SHA-256").digest("connection-inbox-key".getBytes(StandardCharsets.UTF_8)),
                catalog, publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                builder -> builder.runtimeMode(ProcessRuntimeMode.INTERPRETED)
                        .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(100), "connection-test"))
                        .worker(new DurableProcessEngineConfig.Worker(worker, null, Duration.ofSeconds(3),
                                Duration.ofMillis(20), Duration.ofMillis(100), 10_000, 32, 1, 1, 1)), settings);
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile() throws Exception {
        Map<String, Object> value;
        try (var input = ManagedSessionConnectionConformanceTest.class
                .getResourceAsStream("/managed-v1/profile-template.value.json")) {
            value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
        }
        var execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "managed-connection-transaction");
        execution.put("qualificationRef", "sha256:" + digest(json(Map.of("kind", "TEST_INPUT_ONLY",
                "releaseRef", published.releaseRef(), "domain", DOMAIN))));
        return ProfileReaderV1.readEffective(json(Map.of("value", value, "digest", "sha256:" + digest(json(value)))),
                1_048_576);
    }

    private static io.github.ohyusu.longo.protocol.json.RawJsonDocument document(Map<String, ?> value) {
        return StrictJsonReader.read(json(value), 1_048_576);
    }

    private static byte[] json(Object value) { return ManagedV1Publication.canonical(value); }

    private static String digest(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }

    private static String key() { return "connection-" + UUID.randomUUID(); }

    private static long number(String sql, Object... values) throws Exception {
        try (var connection = database.getConnection(); var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }
}
