package io.github.ohyusu.longo.durable.conformance;

import org.flywaydb.core.Flyway;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.session.ControlView;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.TurnView;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedReleaseCatalog;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunTermination;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real provider consumer with explicit existing recovery sweeps; no worker or replacement executor.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_CONTROL_TEST_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
class ManagedControlRecoveryConformanceTest {
    private static final String SCOPE = "managed-control-execution";

    @Test
    void currentStableAuthorityDenialsDoNotStarveLaterControlsAndOriginalCommandsResumeOnSameRuns() throws Exception {
        DataSource database = ManagedV1ConsumerConformanceTest.database("LONGO_MANAGED_CONTROL_TEST_URL");
        DurablePostgresFixture.migrate(database);
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_session_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo/session")
            .load()
            .migrate();
        assertThat(count(database, "SELECT count(*) FROM cfa_durable_command"))
            .as("this test requires its own fresh execution database")
            .isZero();
        ManagedV1Fixture.seed(database, "CONTROL");
        ManagedV1Fixture fixture = new ManagedV1Fixture(database);
        ManagedV1Publication publication = new ManagedV1Publication();
        var release = publication.publish(fixture);
        var catalog = ManagedReleaseCatalog.of(List.of(release));
        List<Principal> principals = new ArrayList<>();
        Map<IntentActor, Principal> currentPrincipals = new HashMap<>();
        for (int i = 0; i < 3; i++) {
            String subject = "control-subject-" + i;
            Principal principal = new Principal(new IntentActor("control-issuer", subject, ActorKind.HUMAN),
                    "sha256:" + hex(subject), new AtomicBoolean(true), new AtomicInteger());
            principals.add(principal);
            currentPrincipals.put(principal.actor(), principal);
        }
        SessionContractSettings settings = new SessionContractSettings(profile(release.releaseRef()),
                release.releaseRef(), "m" + "anaged-control-storage", 2, 8, 8, catalog,
                (actor, ownerBinding, action) -> {
                    Principal current = currentPrincipals.get(actor);
                    if (current == null || !current.ownerBinding().equals(ownerBinding)
                    || action != TrustedOwner.Action.CANCEL_TURN) {
                        return false;
                    }
                    current.recoveryChecks().incrementAndGet();
                    return current.cancelAllowed().get();
                }, ManagedV1Publication.sourceOwnerReads(release));
        try (var application = new PostgresDurableAgentApplication(database, SCOPE,
                MessageDigest.getInstance("SHA-256").digest("control-inbox-key".getBytes(StandardCharsets.UTF_8)),
                catalog, publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100, 32, 2, Duration.ofMillis(20)),
                configuration -> configuration
                    .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                    .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(1), "control-test"))
                    .worker(
                            new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1)), settings)) {
            PostgresSessionAuthority authority = application.sessionAuthority();
            List<Pending> pending = new ArrayList<>();
            for (Principal principal : principals) {
                TrustedOwner owner = principal.owner();
                String parent = authority.creationScope(owner).scope();
                var created = authority.command(owner, key(), raw("{}"),
                        new CommandReadContext.Create(parent, principal.actor(), Optional.empty()));
                SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                var submitted = authority.command(owner, key(),
                        raw("{\"input\":{\"content\":[{\"type\":\"text\",\"text\":\"" + "cancel before model\"}]}}"),
                        new CommandReadContext.Submit(session, principal.actor(), Optional.empty()));
                TurnRef turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                pending.add(new Pending(principal, turn, key(), null, null));
            }
            // Three distinct Sessions exceed batch=2. Binding and control both use original recovery.
            application.recoverOnce();
            application.recoverOnce();
            assertThat(application.lastDeliveryFailure()).isEmpty();
            for (int i = 0; i < pending.size(); i++) {
                Pending candidate = pending.get(i);
                TurnView bound = authority.turn(candidate.principal().owner(), candidate.turn());
                assertThat(bound.state()).isEqualTo(TurnView.State.RUNNING);
                String run = bound.binding().orElseThrow().executionId();
                CommandReceipt accepted = authority.command(candidate.principal().owner(), candidate.key(), raw("{}"),
                        new CommandReadContext.Cancel(candidate.turn(), candidate.principal().actor(), Optional.empty()));
                pending.set(i, new Pending(candidate.principal(), candidate.turn(), candidate.key(), accepted, run));
            }
            pending = acceptedOrder(database, pending);
            Pending first = pending.get(0), second = pending.get(1), third = pending.get(2);
            Map<String, byte[]> originalBytes = new HashMap<>();
            for (Pending candidate : pending) {
                originalBytes.put(candidate.receipt().commandRef().commandId(), fact(database, candidate)
                            .receiptBytes());
            }
            first.principal().cancelAllowed().set(false);
            second.principal().cancelAllowed().set(false);

            application.recoverOnce();
            assertThat(application.lastDeliveryFailure()).isEmpty();
            for (Pending candidate : pending) {
                assertPending(authority, database, candidate, originalBytes);
            }
            assertThat(first.principal().recoveryChecks()).hasValue(1);
            assertThat(second.principal().recoveryChecks()).hasValue(1);
            assertThat(third.principal().recoveryChecks()).hasValue(0);

            application.recoverOnce();
            assertThat(application.lastDeliveryFailure()).isEmpty();
            assertApplied(authority, database, third, originalBytes);
            assertPending(authority, database, first, originalBytes);
            assertPending(authority, database, second, originalBytes);
            assertThat(third.principal().recoveryChecks().get()).isGreaterThanOrEqualTo(2);

            first.principal().cancelAllowed().set(true);
            second.principal().cancelAllowed().set(true);
            for (Pending candidate : List.of(first, second)) {
                assertThat(authority.command(candidate.principal().owner(), candidate.key(), raw("{}"),
                        new CommandReadContext.Cancel(candidate.turn(), candidate.principal().actor(), Optional.empty())))
                    .isEqualTo(candidate.receipt());
                assertPending(authority, database, candidate, originalBytes);
            }
            application.recoverOnce();
            assertThat(application.lastDeliveryFailure()).isEmpty();
            for (Pending candidate : pending) {
                assertApplied(authority, database, candidate, originalBytes);
            }
            assertThat(count(database, "SELECT count(*) FROM cf_durable_run")).isEqualTo(3);
            assertThat(count(database, "SELECT count(*) FROM managed_v1_test.calls")).isZero();
        }
    }

    private static void assertPending(PostgresSessionAuthority authority, DataSource database, Pending candidate,
            Map<String, byte[]> originalBytes) throws Exception {
        var lookup = authority.lookup(candidate.principal().owner(), candidate.turn().sessionRef(), candidate.key());
        assertThat(lookup.receipt()).contains(candidate.receipt());
        assertThat(lookup.control().orElseThrow().application()).isEqualTo(ControlView.Application.PENDING);
        Fact fact = fact(database, candidate);
        assertThat(fact.sequence()).isZero();
        assertThat(fact.closed()).isFalse();
        assertThat(fact.run()).isEqualTo(candidate.run());
        assertThat(fact.receiptBytes()).isEqualTo(originalBytes.get(candidate.receipt().commandRef().commandId()));
    }

    private static void assertApplied(PostgresSessionAuthority authority, DataSource database, Pending candidate,
            Map<String, byte[]> originalBytes) throws Exception {
        var lookup = authority.lookup(candidate.principal().owner(), candidate.turn().sessionRef(), candidate.key());
        assertThat(lookup.receipt()).contains(candidate.receipt());
        var control = lookup.control().orElseThrow();
        assertThat(control.application()).isEqualTo(ControlView.Application.APPLIED);
        assertThat(control.basis()).contains("CONTROL_AUTHORITY_ACK");
        assertThat(control.evidenceRef()).isPresent();
        Fact fact = fact(database, candidate);
        assertThat(fact.sequence()).isEqualTo(1);
        assertThat(fact.closed()).isTrue();
        assertThat(fact.run()).isEqualTo(candidate.run());
        assertThat(fact.receiptBytes()).isEqualTo(originalBytes.get(candidate.receipt().commandRef().commandId()));
        var actualRun = new PostgresDurableStore(database).findRun(new ProcessRunId(candidate.run())).orElseThrow();
        assertThat(actualRun.termination()).isNotNull();
        assertThat(actualRun.termination().kind()).isEqualTo(ProcessRunTermination.Kind.CANCELLED);
        assertThat(actualRun.termination().intentId()).isNotNull();
    }

    private static Fact fact(DataSource database, Pending candidate) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT delivery_seq,claim_closed,delivery_run_id,receipt_bytes FROM cfa_durable_command WHERE command_id=?")) {
            query.setString(1, candidate.receipt().commandRef().commandId());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return new Fact(rows.getLong(1), rows.getBoolean(2), rows.getObject(3, UUID.class).toString(),
                        rows.getBytes(4));
            }
        }
    }

    private static List<Pending> acceptedOrder(DataSource database, List<Pending> values) throws Exception {
        Map<String, Pending> byId = new HashMap<>();
        values.forEach(value -> byId.put(value.receipt().commandRef().commandId(), value));
        List<Pending> ordered = new ArrayList<>();
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT command_id FROM cfa_durable_command WHERE scope_id=? AND kind='CANCEL_TURN' ORDER BY accepted_at,command_id")) {
            query.setString(1, SCOPE);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    ordered.add(byId.get(rows.getString(1)));
                }
            }
        }
        assertThat(ordered).hasSize(3).doesNotContainNull();
        return ordered;
    }

    private static long count(DataSource database, String sql) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows = query.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String releaseRef) throws Exception {
        Map<String, Object> value;
        try (InputStream input =
                ManagedControlRecoveryConformanceTest.class
            .getResourceAsStream("/managed-v1/profile-template.value.json")) {
            if (input == null) {
                throw new IllegalStateException("Missing existing prospective profile input");
            }
            value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
        }
        Map<String, Object> execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "managed-control-transaction");
        // Prospective test input only. This is not a deployment qualification certificate.
        byte[] declaration = ManagedV1Publication.canonical(Map.of("kind", "INTEGRATION_CONFORMANCE_INPUT", "releaseRef",
                releaseRef, "javaRuntime", System.getProperty("java.runtime.version"), "javaVendor",
                System.getProperty("java.vendor"), "domain", SCOPE));
        execution.put("qualificationRef",
                "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(declaration)));
        byte[] bytes = ManagedV1Publication.canonical(value);
        return ProfileReaderV1.readEffective(ManagedV1Publication.canonical(Map.of("value", value, "digest",
                        "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))),
                1_048_576);
    }

    private static RawJsonDocument raw(String json) {
        return StrictJsonReader.read(json.getBytes(StandardCharsets.UTF_8), 1_048_576);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String hex(String value) throws Exception {
        return HexFormat
            .of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private record Principal(IntentActor actor, String ownerBinding, AtomicBoolean cancelAllowed,
            AtomicInteger recoveryChecks) {
        TrustedOwner owner() {
            return new TrustedOwner(actor, ownerBinding, action -> action != TrustedOwner.Action.CANCEL_TURN
                    || cancelAllowed.get());
        }
    }

    private record Pending(Principal principal, TurnRef turn, String key, CommandReceipt receipt, String run) {}

    private record Fact(long sequence, boolean closed, String run, byte[] receiptBytes) {}
}
