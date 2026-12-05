package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.session.SessionViewCodec;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import io.github.ohyusu.longo.service.PublishedRelease;
import java.io.PrintWriter;
import java.sql.SQLFeatureNotSupportedException;
import java.util.logging.Logger;
import org.flywaydb.core.Flyway;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.postgres.DurableAgentEmissionSource;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.TurnView;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedReleaseCatalog;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

/**
 * Original Session authority and native PostgreSQL publication regression.
 *
 * <p>Requires an explicitly supplied, isolated database. The fixture deliberately drives native
 * Store commits with real accepted Agent facts so writer publication can be tested independently
 * from completion of the Context graph. It never writes publication, history, or terminal facts
 * directly.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_TURN_PUBLICATION_TEST_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ManagedPublicationConformanceTest {
    private static final String DOMAIN = "managed-publication-execution";
    private static final String NAMESPACE = "managed-publication-storage";
    private static DataSource database, runtimeDatabase;
    private static ManagedV1Publication publication;
    private static ManagedReleaseCatalog catalog;
    private static String releaseRef;
    private static PublishedRelease published;
    private static EffectiveProfile v1;

    @BeforeAll
    static void prepare() throws Exception {
        database = DurablePostgresFixture.fromEnvironment("LONGO_MANAGED_TURN_PUBLICATION_TEST_URL");
        runtimeDatabase = new CommitFault(database);
        DurablePostgresFixture.migrate(database);
        Flyway.configure()
                .dataSource(database)
                .table("cfa_session_schema_history")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .locations("classpath:db/longo/session")
                .load()
                .migrate();
        ManagedV1Fixture.seed(database, "T3");
        publication = new ManagedV1Publication();
        published = publication.publish(new ManagedV1Fixture(database));
        catalog = ManagedReleaseCatalog.of(List.of(published));
        releaseRef = published.releaseRef();
        v1 = profile();
        // Verify the current publication constraints rather than a historical
        // migration number. The initial schema can install the same guarantees.
        assertThat(number("""
                SELECT count(*) FROM pg_trigger
                WHERE tgenabled IN ('O', 'A')
                  AND ((tgrelid = 'public.cfa_durable_admission'::regclass
                        AND tgname = 'cfa_admission_publication_immutable'
                        AND NOT tgdeferrable)
                    OR (tgrelid = 'public.cfa_durable_admission'::regclass
                        AND tgname = 'cfa_admission_publication_matches'
                        AND tgdeferrable AND tginitdeferred)
                    OR (tgrelid = 'public.cfa_durable_submission'::regclass
                        AND tgname = 'cfa_submission_publication_immutable'
                        AND NOT tgdeferrable)
                    OR (tgrelid = 'public.cfa_durable_submission'::regclass
                        AND tgname = 'cfa_submission_publication_matches'
                        AND tgdeferrable AND tginitdeferred))
                """))
                .isEqualTo(4L);
        assertThat(number("""
                SELECT count(*) FROM pg_index
                WHERE indexrelid = 'public.idx_cfa_durable_session_gate'::regclass
                  AND indrelid = 'public.cfa_durable_admission'::regclass
                  AND indisunique AND indisvalid AND indpred IS NOT NULL
                """))
                .isOne();
    }

    @Test
    @Order(1)
    void earlyPublicationReleasesWriterWhileOldNativeEffectStillOwnsSettlement() throws Exception {
        Principal owner = principal();
        try (var app = application(false, 5)) {
            var authority = app.sessionAuthority();
            var session = create(authority, owner);
            var first = submit(authority, owner, session, "old foreground");
            app.recoverOnce();
            var oldRun = run(first);
            var store = new PostgresDurableStore(database);
            var lease = claim(store, oldRun);
            var facts = accepted(oldRun, lease.rootProcess().processId());
            var occurrence =
                    new DurableStore.OccurrenceKey(
                            DurableStore.OccurrenceKind.EFFECT, UUID.randomUUID());
            var effect =
                    new DurableStore.EffectCommit(
                            occurrence,
                            lease.occurrenceSequence() + 1,
                            lease.rootProcess().processId(),
                            0,
                            "context",
                            "read",
                            EffectRecoveryPlan.manual(),
                            new DurableStore.Envelope("query".getBytes(StandardCharsets.UTF_8)));
            assertThat(
                            store.commitTurn(
                                    lease.lease(),
                                    new DurableStore.TurnCommit(
                                            List.of(),
                                            List.of(effect),
                                            new DurableStore.WaitingTurn(lease.continuation()),
                                            facts,
                                            true)))
                    .isTrue();
            long inputHead =
                    number(
                            "SELECT head_position FROM cfa_durable_session_head WHERE session_id=?",
                            session.sessionId());
            assertThatThrownBy(() -> app.history().atSnapshot(session.sessionId(), inputHead, 16))
                    .isInstanceOfSatisfying(
                            io.github.ohyusu.longo.durable.admission
                                    .DurableAgentProtocolException.class,
                            e ->
                                    assertThat(e.failure())
                                            .isEqualTo(
                                                    io.github.ohyusu.longo.durable.admission
                                                            .DurableAgentProtocolException.Failure
                                                            .SESSION_BUSY));
            rejectPublicationCommit.set(true);
            assertThatThrownBy(() -> app.protocol().project(oldRun, 256))
                    .isInstanceOfSatisfying(
                            SessionAuthorityException.class,
                            e -> assertThat(e.reason()).isEqualTo(Reason.OUTCOME_UNKNOWN));
            assertThat(rejectPublicationCommit).isFalse();
            assertThat(
                            number(
                                    "SELECT head_position FROM cfa_durable_session_head WHERE"
                                        + " session_id=?",
                                    session.sessionId()))
                    .isEqualTo(inputHead);
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_session_fact WHERE"
                                        + " run_id=?::uuid AND origin_kind='EMISSION'",
                                    oldRun.value()))
                    .isZero();
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_admission WHERE"
                                        + " run_id=?::uuid AND publication_released_at IS NULL AND"
                                        + " projected_seq=0",
                                    oldRun.value()))
                    .isOne();
            app.protocol().project(oldRun, 256);
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_admission WHERE"
                                        + " run_id=?::uuid AND publication_released_at IS NOT NULL"
                                        + " AND released_at IS NULL",
                                    oldRun.value()))
                    .isOne();
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_submission WHERE turn_id=?"
                                        + " AND state='BOUND'",
                                    first.turnId()))
                    .isOne();
            assertThat(app.protocol().pendingProjection(256)).contains(oldRun);
            assertThat(store.acknowledgeEmissions(oldRun, 1)).isFalse();
            var observed = authority.turn(owner.owner(), first);
            assertThat(observed.state()).isEqualTo(TurnView.State.RUNNING);
            assertThat(observed.waitingInteractions()).isEmpty();
            var consumer =
                    ObservationReader.turn(
                            SessionViewCodec.encode(
                                    Map.of(
                                            "apiVersion",
                                            "1",
                                            "readCut",
                                            io.github.ohyusu.longo.durable.session
                                                    .SessionViewCodec.cut(observed.readCut()),
                                            "turn",
                                            io.github.ohyusu.longo.durable.session
                                                    .SessionViewCodec.turnValue(observed))));
            var originalPublication =
                    (io.github.ohyusu.longo.api.session.TurnView.Publication.Sealed)
                            consumer.turn().publication().orElseThrow();
            assertThat(originalPublication.foregroundResult().reason())
                    .isEqualTo(
                            io.github.ohyusu.longo.api.session.TurnView.Publication.Reason
                                    .COMPLETED);
            long cut =
                    number(
                            "SELECT publication_history_head FROM cfa_durable_admission WHERE"
                                + " run_id=?::uuid",
                            oldRun.value());
            assertThat(app.history().atSnapshot(session.sessionId(), cut, 16)).isNotNull();
            assertThatThrownBy(() -> app.history().atSnapshot(session.sessionId(), inputHead, 16))
                    .isInstanceOf(
                            io.github.ohyusu.longo.durable.postgres
                                    .PostgresDurableAgentHistory.InvalidHistoryHeadException.class);
            byte[] proof =
                    bytes(
                            "SELECT content FROM cfa_durable_content WHERE tenant=? AND"
                                + " digest=(SELECT publication_barrier_ref FROM"
                                + " cfa_durable_admission WHERE run_id=?::uuid)",
                            NAMESPACE,
                            oldRun.value());
            var next = submit(authority, owner, session, "successor advances canonical history");
            app.recoverOnce();
            assertThat(app.lastDeliveryFailure()).isEmpty();
            assertThat(
                            text(
                                    "SELECT state FROM cfa_durable_submission WHERE turn_id=?",
                                    next.turnId()))
                    .isEqualTo("BOUND");
            var nextRun = run(next);
            assertThat(nextRun).isNotEqualTo(oldRun);
            long successorInput =
                    number(
                            "SELECT head_position FROM cfa_durable_session_head WHERE session_id=?",
                            session.sessionId());
            assertThat(successorInput).isGreaterThan(cut);
            var successor = claim(store, nextRun);
            assertThat(
                            store.commitTurn(
                                    successor.lease(),
                                    new DurableStore.TurnCommit(
                                            List.of(),
                                            List.of(),
                                            new DurableStore.FailedTurn(
                                                    "T3_CONTROLLED_TERMINAL",
                                                    "Controlled native terminal for publication"
                                                        + " fixture"),
                                            accepted(nextRun, successor.rootProcess().processId()),
                                            true)))
                    .isTrue();
            settleNative(store, nextRun);
            app.protocol().project(nextRun, 256);
            long head =
                    number(
                            "SELECT head_position FROM cfa_durable_session_head WHERE session_id=?",
                            session.sessionId());
            assertThat(head).isEqualTo(successorInput + 1);
            var dispatch =
                    store.claimEffect(
                                    new DurableStore.EffectClaimRequest(
                                            "t3-effect",
                                            DurableStore.EffectOperation.DISPATCH,
                                            Duration.ofSeconds(30)))
                            .orElseThrow();
            assertThat(dispatch.lease().runId()).isEqualTo(oldRun);
            assertThat(store.beginEffectInvocation(dispatch.lease())).isTrue();
            assertThat(
                            store.recordEffectResult(
                                    dispatch,
                                    new DurableStore.Envelope(
                                            "observed".getBytes(StandardCharsets.UTF_8))))
                    .isEqualTo(DurableStore.EffectResultReceipt.ACCEPTED);
            var old = claim(store, oldRun);
            assertThat(
                            store.commitTurn(
                                    old.lease(),
                                    new DurableStore.TurnCommit(
                                            List.of(occurrence),
                                            List.of(),
                                            new DurableStore.FailedTurn(
                                                    "T3_CONTROLLED_TERMINAL",
                                                    "Controlled native terminal after Context"
                                                        + " Effect"))))
                    .isTrue();
            settleNative(store, oldRun);
            app.protocol().project(oldRun, 256);
            app.protocol().project(oldRun, 256);
            assertThat(
                            number(
                                    "SELECT head_position FROM cfa_durable_session_head WHERE"
                                        + " session_id=?",
                                    session.sessionId()))
                    .isEqualTo(head);
            assertThat(
                            number(
                                    "SELECT publication_history_head FROM cfa_durable_admission"
                                        + " WHERE run_id=?::uuid",
                                    oldRun.value()))
                    .isEqualTo(cut);
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_admission WHERE"
                                        + " run_id=?::uuid AND released_at IS NOT NULL",
                                    oldRun.value()))
                    .isOne();
            assertThat(app.protocol().pendingProjection(256)).doesNotContain(oldRun);
            assertThat(
                            bytes(
                                    "SELECT content FROM cfa_durable_content WHERE tenant=? AND"
                                        + " digest=(SELECT publication_barrier_ref FROM"
                                        + " cfa_durable_admission WHERE run_id=?::uuid)",
                                    NAMESPACE,
                                    oldRun.value()))
                    .isEqualTo(proof);
            var barrier =
                    JsonMapper.builder()
                            .build()
                            .readTree(
                                    bytes(
                                            "SELECT content FROM cfa_durable_content WHERE tenant=?"
                                                + " AND digest=(SELECT release_barrier_ref FROM"
                                                + " cfa_durable_admission WHERE run_id=?::uuid)",
                                            NAMESPACE,
                                            oldRun.value()));
            assertThat(barrier.path("adoptedTranscriptHead").asString())
                    .isEqualTo(Long.toString(cut));
            var terminal = authority.turn(owner.owner(), first);
            assertThat(terminal.state()).isEqualTo(TurnView.State.TERMINAL);
            assertThat(terminal.termination()).contains(TurnView.TerminationReason.FAILED);
            assertThat(terminal.publication()).contains(originalPublication);
            assertThat(store.acknowledgeEmissions(oldRun, 1)).isTrue();
        }
    }

    @Test
    @Order(2)
    void oldProfileKeepsWriterUntilOriginalNativeSettlement() throws Exception {
        var owner = principal();
        try (var app = application(false, 3)) {
            var authority = app.sessionAuthority();
            var session = create(authority, owner);
            var first = submit(authority, owner, session, "legacy foreground");
            app.recoverOnce();
            var run = run(first);
            var store = new PostgresDurableStore(database);
            var claim = claim(store, run);
            assertThat(
                            store.commitTurn(
                                    claim.lease(),
                                    new DurableStore.TurnCommit(
                                            List.of(),
                                            List.of(),
                                            new DurableStore.RunnableTurn(claim.continuation()),
                                            accepted(run, claim.rootProcess().processId()),
                                            true)))
                    .isTrue();
            app.protocol().project(run, 256);
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_admission WHERE"
                                        + " run_id=?::uuid AND publication_released_at IS NULL AND"
                                        + " released_at IS NULL",
                                    run.value()))
                    .isOne();
            var second = submit(authority, owner, session, "legacy queued successor");
            app.recoverOnce();
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_submission WHERE turn_id=?"
                                        + " AND state='QUEUED' AND run_id IS NULL",
                                    second.turnId()))
                    .isOne();
            var last = claim(store, run);
            assertThat(
                            store.commitTurn(
                                    last.lease(),
                                    new DurableStore.TurnCommit(
                                            List.of(),
                                            List.of(),
                                            new DurableStore.FailedTurn(
                                                    "T3_CONTROLLED_TERMINAL",
                                                    "Controlled native terminal for legacy"
                                                        + " profile"))))
                    .isTrue();
            settleNative(store, run);
            app.protocol().project(run, 256);
            app.recoverOnce();
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_admission WHERE"
                                        + " run_id=?::uuid AND publication_released_at IS NOT NULL"
                                        + " AND released_at IS NOT NULL",
                                    run.value()))
                    .isOne();
            assertThat(
                            number(
                                    "SELECT count(*) FROM cfa_durable_submission WHERE turn_id=?"
                                        + " AND state='BOUND' AND run_id IS NOT NULL",
                                    second.turnId()))
                    .isOne();
            var successor = claim(store, run(second));
            assertThat(
                            store.commitTurn(
                                    successor.lease(),
                                    new DurableStore.TurnCommit(
                                            List.of(),
                                            List.of(),
                                            new DurableStore.FailedTurn(
                                                    "T3_CONTROLLED_TERMINAL",
                                                    "Cleanup native successor"))))
                    .isTrue();
            settleNative(store, run(second));
            app.protocol().project(run(second), 256);
        }
    }

    private static void settleNative(PostgresDurableStore store, ProcessRunId run)
            throws Exception {
        var cleanup = claim(store, run);
        assertThat(cleanup.terminationRequested()).isTrue();
        assertThat(store.commitRunTermination(cleanup.lease())).isTrue();
        assertThat(text("SELECT status FROM cf_durable_run WHERE run_id=?::uuid", run.value()))
                .isEqualTo("FAILED");
    }

    private static DurableStore.RunClaim claim(PostgresDurableStore store, ProcessRunId run) {
        var claimed =
                store.claimRun(
                                new DurableStore.RunClaimRequest(
                                        "t3-native-authority", Duration.ofSeconds(30)))
                        .orElseThrow();
        assertThat(claimed.lease().runId()).isEqualTo(run);
        return claimed;
    }

    private static List<DurableStore.Emission> accepted(ProcessRunId run, UUID process) {
        var now = Instant.parse("2026-10-28T00:00:00Z");
        var evidence = new PostgresDurableEvidenceStore(database, NAMESPACE, 10);
        var model =
                new ScriptedModel("model")
                        .enqueue(
                                ModelResponse.completed(
                                        AgentMessage.assistant(
                                                MessageId.of("answer"), "done", List.of())));
        var agent =
                Agent.builder()
                        .id("t3-controlled")
                        .version("1")
                        .instructions("Answer")
                        .model(model)
                        .build();
        var deployment =
                new DurableAgentDeployment(
                        agent,
                        AgentHarness.builder().clock(Clock.fixed(now, ZoneOffset.UTC)).build(),
                        "0".repeat(64),
                        List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))),
                        List.of(),
                        new DurableAgentHostPolicy(
                                Optional.empty(), Optional.empty(), "c".repeat(64)));
        var actions =
                new DurableAgentProcessActions(
                        digest -> Optional.of(deployment),
                        evidence,
                        Clock.fixed(now, ZoneOffset.UTC));
        var initial =
                actions.initial(
                        DurableAgentProcess.initialFrame(
                                deployment, AgentRequest.text("go"), RunId.of(run.value()), now));
        var provider = actions.materialize(initial, "materialize");
        var reply = actions.provider(provider, "provider");
        var done = reply.done() ? reply : actions.finalization(reply, "final");
        var source = new DurableAgentEmissionSource(evidence);
        var before =
                List.<Map<String, Object>>of(
                        Map.of("publicationOwner", true, "continuation", initial));
        var after =
                List.<Map<String, Object>>of(
                        Map.of("publicationOwner", true, "continuation", done));
        assertThat(source.shouldSealEmissions(run, process, before, after, Map.of())).isTrue();
        var facts = source.deriveEmissions(run, process, before, after, Map.of());
        assertThat(facts).hasSize(1);
        return facts;
    }

    private static ProcessRunId run(TurnRef turn) throws Exception {
        return new ProcessRunId(
                text(
                        "SELECT run_id::text FROM cfa_durable_submission WHERE turn_id=?",
                        turn.turnId()));
    }

    private static String text(String sql, Object... values) throws Exception {
        try (var c = database.getConnection();
                var s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                return r.getString(1);
            }
        }
    }

    private static byte[] bytes(String sql, Object... values) throws Exception {
        try (var c = database.getConnection();
                var s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                return r.getBytes(1);
            }
        }
    }

    private record Principal(IntentActor actor, TrustedOwner owner) {}

    private static Principal principal() throws Exception {
        String subject = key();
        var actor = new IntentActor("configuration-consumer", subject, ActorKind.HUMAN);
        return new Principal(
                actor,
                new TrustedOwner(
                        actor,
                        "sha256:" + sha(subject.getBytes(StandardCharsets.UTF_8)),
                        action -> true));
    }

    private static SessionRef create(PostgresSessionAuthority authority, Principal principal) {
        var receipt =
                authority.command(
                        principal.owner(),
                        key(),
                        StrictJsonReader.read("{}".getBytes(StandardCharsets.UTF_8), 1_048_576),
                        new CommandReadContext.Create(
                                authority.creationScope(principal.owner()).scope(),
                                principal.actor(),
                                Optional.empty()));
        return ((CommandReceipt.SessionCreated) receipt.result()).sessionRef();
    }

    private static TurnRef submit(
            PostgresSessionAuthority authority,
            Principal principal,
            SessionRef session,
            String text) {
        var receipt =
                authority.command(
                        principal.owner(),
                        key(),
                        StrictJsonReader.read(
                                json(
                                        Map.of(
                                                "input",
                                                Map.of(
                                                        "content",
                                                        List.of(
                                                                Map.of(
                                                                        "type", "text", "text",
                                                                        text))))),
                                1_048_576),
                        new CommandReadContext.Submit(
                                session, principal.actor(), Optional.empty()));
        return ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
    }

    private static SessionContractSettings settings(int version) {
        var pg3 =
                EffectiveProfile.withTurnPauseControls(
                        EffectiveProfile.withSessionUpdates(v1, 4), 2);
        var profile = version == 5 ? EffectiveProfile.withTurnPublication(pg3) : pg3;
        return new SessionContractSettings(
                profile,
                releaseRef,
                NAMESPACE,
                2,
                8,
                8,
                catalog,
                (actor, owner, action) -> true,
                ManagedV1Publication.sourceOwnerReads(published));
    }

    private static PostgresDurableAgentApplication application(boolean worker, int version)
            throws Exception {
        return new PostgresDurableAgentApplication(
                runtimeDatabase,
                DOMAIN,
                MessageDigest.getInstance("SHA-256")
                        .digest("configuration-inbox-key".getBytes(StandardCharsets.UTF_8)),
                catalog,
                publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                configuration ->
                        configuration
                                .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                                .stopPolicy(
                                        ProcessStopPolicy.boundedDrain(
                                                Duration.ofMillis(100), "configuration-test"))
                                .worker(
                                        new DurableProcessEngineConfig.Worker(
                                                worker,
                                                null,
                                                Duration.ofSeconds(3),
                                                Duration.ofMillis(20),
                                                Duration.ofMillis(100),
                                                10000,
                                                32,
                                                1,
                                                1,
                                                1)),
                settings(version));
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile() throws Exception {
        Map<String, Object> value;
        try (InputStream input =
                ManagedPublicationConformanceTest.class.getResourceAsStream(
                        "/managed-v1/profile-template.value.json")) {
            value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
        }
        Map<String, Object> execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "managed-publication-transaction");
        execution.put(
                "qualificationRef",
                "sha256:"
                        + sha(
                                json(
                                        Map.of(
                                                "kind",
                                                "TEST_INPUT_ONLY",
                                                "releaseRef",
                                                releaseRef,
                                                "domain",
                                                DOMAIN))));
        return ProfileReaderV1.readEffective(
                json(Map.of("value", value, "digest", "sha256:" + sha(json(value)))), 1_048_576);
    }

    private static String key() {
        return "configuration-" + UUID.randomUUID();
    }

    private static byte[] json(Map<String, ?> value) {
        return ManagedV1Publication.canonical(value);
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static long number(String sql, Object... values) throws Exception {
        try (var c = database.getConnection();
                var s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                return r.getLong(1);
            }
        }
    }

    private static final AtomicBoolean rejectPublicationCommit = new AtomicBoolean();

    private record CommitFault(DataSource delegate) implements DataSource {
        public Connection getConnection() throws SQLException {
            return wrap(delegate.getConnection());
        }

        public Connection getConnection(String user, String password) throws SQLException {
            return wrap(delegate.getConnection(user, password));
        }

        private Connection wrap(Connection actual) {
            AtomicBoolean changed = new AtomicBoolean();
            return (Connection)
                    Proxy.newProxyInstance(
                            Connection.class.getClassLoader(),
                            new Class<?>[] {Connection.class},
                            (proxy, method, args) -> {
                                try {
                                    if (method.getName().equals("prepareStatement")
                                            && args != null
                                            && args[0] instanceof String sql
                                            && sql.contains(
                                                    "UPDATE cfa_durable_admission SET"
                                                        + " projected_seq=?,publication_seq="))
                                        changed.set(true);
                                    if (method.getName().equals("commit")
                                            && changed.get()
                                            && rejectPublicationCommit.compareAndSet(true, false))
                                        throw new SQLException(
                                                "Injected publication transaction abort before"
                                                    + " commit",
                                                "40001");
                                    Object result = method.invoke(actual, args);
                                    if (method.getName().equals("commit")
                                            || method.getName().equals("rollback"))
                                        changed.set(false);
                                    return result;
                                } catch (InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
        }

        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        public void setLogWriter(PrintWriter writer) throws SQLException {
            delegate.setLogWriter(writer);
        }

        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        public Logger getParentLogger()
                throws SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }

        public <T> T unwrap(Class<T> type) throws SQLException {
            return delegate.unwrap(type);
        }

        public boolean isWrapperFor(Class<?> type) throws SQLException {
            return delegate.isWrapperFor(type);
        }
    }
}
