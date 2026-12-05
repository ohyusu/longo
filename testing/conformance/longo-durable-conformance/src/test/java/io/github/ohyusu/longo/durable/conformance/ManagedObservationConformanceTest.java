package io.github.ohyusu.longo.durable.conformance;

import java.sql.SQLException;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.session.SessionEvent;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import com.alibaba.compileflow.durable.api.command.EffectResolutionDecision;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.flywaydb.core.Flyway;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.session.ObservationDocument;
import io.github.ohyusu.longo.durable.session.OutputPage;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.TurnView;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ContentMaterials;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedReleaseCatalog;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL observation consumer; fault injection never creates execution authority.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_OBSERVATION_TEST_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ManagedObservationConformanceTest {
    private static final String DOMAIN = "managed-observation-execution";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static DataSource database;
    private static HikariDataSource connections;
    private static ManagedV1Publication publication;
    private static ManagedReleaseCatalog catalog;
    private static SessionContractSettings settings;
    private static final AtomicReference<NativeReadGate> NATIVE_READ_GATE = new AtomicReference<>();

    @BeforeAll
    static void prepareFreshDomain() throws Exception {
        HikariConfig pool = new HikariConfig();
        pool.setDataSource(ManagedV1ConsumerConformanceTest.database("LONGO_MANAGED_OBSERVATION_TEST_URL"));
        pool.setMaximumPoolSize(16);
        pool.setMinimumIdle(2);
        pool.setConnectionTimeout(10_000);
        pool.setPoolName("observation-conformance");
        connections = new HikariDataSource(pool);
        database = connections;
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
        assertThat(scalar("SELECT count(*) FROM cfa_durable_command"))
            .as("one fresh dedicated database for this suite")
            .isZero();
        ManagedV1Fixture.seed(database, "OBSERVATION");
        publication = new ManagedV1Publication();
        var release = publication.publish(new ManagedV1Fixture(database, context -> {
            NativeReadGate gate = NATIVE_READ_GATE.get();
            if (gate != null) gate.hold(context);
        }));
        catalog = ManagedReleaseCatalog.of(List.of(release));
        settings = new SessionContractSettings(profile(release.releaseRef()), release.releaseRef(),
                "managed-" + "observation-storage", 2, 8, 8, catalog, (actor, owner, action) -> true,
                ManagedV1Publication.sourceOwnerReads(release));
    }

    @AfterAll
    static void closeConnections() {
        if (connections != null) connections.close();
    }

    @Test
    @Order(3)
    void realOutputPagesKeepTheirCutAndMissingCacheOrdinalsNeverSkipOrInventEmptyResults() throws Exception {
        Principal principal = principal();
        SessionRef session;
        TurnRef turn;
        String retainedCollection;
        String retainedToolMaterial;
        String retainedSnapshot;
        String retainedPageRef;
        byte[] retainedPage;
        try (var application = application(true)) {
            var authority = application.sessionAuthority();
            session = create(authority, principal);
            turn = submit(authority, principal, session, "read actual SQL");
            application.start();
            long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (scalar("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                    turn.turnId()) == 0 && System.nanoTime() < end) {
                Thread.sleep(20);
            }
            assertThat(application.lastDeliveryFailure()).isEmpty();
            assertThat(
                    scalar("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                            turn.turnId()))
                .isEqualTo(1);
            TurnView current = authority.turn(principal.owner(), turn);
            var first = authority.outputs(principal.owner(), turn, Optional.of(current.outputs().collectionRef()));
            // The proposal has an explicit empty text part, distinct from absent content.
            // It remains a MESSAGE before the actual SQL Tool result and the final answer.
            List<OutputPage.Item> originalOutputs = assertSqlOutputPages(authority, principal, turn, first);
            assertThat(
                    scalar("SELECT count(*) FROM managed_v1_test.calls WHERE kind='TOOL' AND run_id=?",
                            current.binding().orElseThrow().executionId()))
                .isEqualTo(1);
            // This snapshot has a separate attached fixed-cut collection from the standalone Turn read.
            JsonNode manifest = node(authority.snapshot(principal.owner(), session));
            JsonNode turns = node(authority.snapshotPage(principal.owner(), session, text(manifest, "snapshotRef"),
                    manifest.path("collections").path("turns").path("firstPageRef").asString()));
            String attached = turns.path("items").get(0).path("outputs").path("collectionRef").asString();
            assertThat(attached).isNotEqualTo(first.collectionRef());
            assertThat(authority.outputs(principal.owner(), turn, Optional.of(attached)).items()).hasSize(1);
            // Ordinary Turn collections now retain no disposable page/cache rows. The original
            // token reads the adopted prefix, while explicit snapshot cache-loss behavior stays intact.
            assertThat(scalar("SELECT count(*) FROM cfa_session_output_snapshot WHERE snapshot_ref=?", first.collectionRef())).isZero();
            assertThat(authority.outputs(principal.owner(), turn, Optional.of(first.collectionRef()))).isEqualTo(first);
            var repaired = authority.turn(principal.owner(), turn).outputs();
            assertThat(assertSqlOutputPages(authority, principal, turn, repaired)).isEqualTo(originalOutputs);
            execute("DELETE FROM cfa_session_output_item WHERE snapshot_ref=? AND ordinal=2", attached);
            var attachedFirst = authority.outputs(principal.owner(), turn, Optional.of(attached));
            var attachedSecond = authority.outputs(principal.owner(), turn, attachedFirst.nextPageRef());
            assertThat(attachedSecond.items()).containsExactly(originalOutputs.get(1));
            failure(() -> authority.outputs(principal.owner(), turn, attachedSecond.nextPageRef()),
                    Reason.SNAPSHOT_EXPIRED);
            failure(() -> authority.outputs(principal.owner(), turn, Optional.of(attached + ".4")), Reason.NOT_FOUND);
            JsonNode renewed = node(authority.snapshot(principal.owner(), session));
            assertThat(text(renewed, "snapshotRef")).isNotEqualTo(text(manifest, "snapshotRef"));
            JsonNode renewedTurns = node(authority.snapshotPage(principal.owner(), session, text(renewed, "snapshotRef"),
                    renewed.path("collections").path("turns").path("firstPageRef").asString()));
            String renewedOutputs = renewedTurns
                .path("items")
                .get(0)
                .path("outputs")
                .path("collectionRef")
                .asString();
            var renewedFirst = authority.outputs(principal.owner(), turn, Optional.of(renewedOutputs));
            assertThat(assertSqlOutputPages(authority, principal, turn, renewedFirst)).isEqualTo(originalOutputs);
            retainedCollection = first.collectionRef();
            retainedToolMaterial = originalOutputs.get(1).contentRef();
            retainedSnapshot = text(renewed, "snapshotRef");
            retainedPageRef = renewed.path("collections").path("turns").path("firstPageRef").asString();
            retainedPage = authority.snapshotPage(principal.owner(), session, retainedSnapshot, retainedPageRef).bytes();
        }
        try (var restarted = application(false)) {
            var authority = restarted.sessionAuthority();
            var restored = authority.outputs(principal.owner(), turn, Optional.of(retainedCollection));
            assertThat(restored.totalCount()).isEqualTo(3);
            assertSqlOutputPages(authority, principal, turn, restored);
            failure(() -> authority.effects(principal.owner(), turn, Optional.of(retainedCollection)), Reason.INVALID_CURSOR);
            String corrupted = retainedCollection.substring(0, retainedCollection.length() - 2)
                    + (retainedCollection.charAt(retainedCollection.length() - 2) == 'A' ? "B" : "A")
                    + retainedCollection.substring(retainedCollection.length() - 1);
            failure(() -> authority.outputs(principal.owner(), turn, Optional.of(corrupted)), Reason.INVALID_CURSOR);
        }
        // Keep the real Run, native receipts, outputs and public material intact. Only its exact
        // historical executable binding is unavailable in the newly assembled application.
        // Missing classification must not turn PARTIAL/empty Effects into output permission.
        try (var application = application(false, binding -> Optional.empty())) {
            var authority = application.sessionAuthority();
            // A fixed page is its retained observation, not a fresh execution-source inventory.
            // The current owner and CREATE policy still apply even when the old runtime is absent.
            long revision = scalar("SELECT revision FROM cfa_durable_session_head WHERE command_scope_ref=?", session.scope());
            long facts = scalar("SELECT count(*) FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=?",
                    DOMAIN, session.sessionId());
            long roots = scalar("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=?", session.scope());
            assertThat(authority.snapshotPage(principal.owner(), session, retainedSnapshot, retainedPageRef).bytes())
                    .isEqualTo(retainedPage);
            assertThat(scalar("SELECT revision FROM cfa_durable_session_head WHERE command_scope_ref=?", session.scope()))
                    .isEqualTo(revision);
            assertThat(scalar("SELECT count(*) FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=?",
                    DOMAIN, session.sessionId())).isEqualTo(facts);
            assertThat(scalar("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=?", session.scope())).isEqualTo(roots);
            principal.readAllowed().set(false);
            failure(() -> authority.snapshotPage(principal.owner(), session, retainedSnapshot, retainedPageRef), Reason.UNAUTHORIZED);
            principal.readAllowed().set(true);
            failure(() -> authority.outputs(principal.owner(), turn, Optional.of(retainedCollection)),
                    Reason.RELEASE_UNAVAILABLE);
            failure(() -> authority.effects(principal.owner(), turn, Optional.empty()), Reason.RELEASE_UNAVAILABLE);
            failure(() -> authority.turn(principal.owner(), turn), Reason.RELEASE_UNAVAILABLE);
            failure(() -> authority.history(principal.owner(), session, 100), Reason.RELEASE_UNAVAILABLE);
            failure(() -> authority.material(principal.owner(), session.scope(), retainedToolMaterial),
                    Reason.RELEASE_UNAVAILABLE);
            corruptPage(retainedPageRef);
            failure(() -> authority.snapshotPage(principal.owner(), session, retainedSnapshot, retainedPageRef), Reason.INTEGRITY_FAILURE);
        }
    }

    @Test
    @Order(4)
    void snapshotPagesRemainFixedAcrossNewCommandsAndEventPagingCoversTheExactStoredPrefix() throws Exception {
        Principal principal = principal();
        try (var application = application(false)) {
            var authority = application.sessionAuthority();
            SessionRef session = create(authority, principal);
            List<TurnRef> turns = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                turns.add(submit(authority, principal, session, "queued " + i));
            }
            JsonNode manifest = node(authority.snapshot(principal.owner(), session));
            assertThat(manifest.path("collections").path("commands").path("count").asString()).isEqualTo("5");
            Map<String, byte[]> originals = new LinkedHashMap<>();
            var commandIds = new HashSet<String>();
            String page = manifest.path("collections").path("commands").path("firstPageRef").asString();
            for (int pages = 0; page != null && pages < turns.size(); pages++) {
                byte[] bytes =
                        authority
                    .snapshotPage(principal.owner(), session, text(manifest, "snapshotRef"), page)
                    .bytes();
                assertThat(originals.put(page, bytes)).isNull();
                JsonNode value = JSON.readTree(bytes);
                assertThat(value.path("readCut")).isEqualTo(manifest.path("readCut"));
                assertThat(value.path("items").size()).isEqualTo(1);
                commandIds.add(value
                    .path("items")
                    .get(0)
                    .path("receipt")
                    .path("commandRef")
                    .path("commandId")
                    .asString());
                page = value.has("nextPageRef") ? text(value, "nextPageRef") : null;
            }
            assertThat(page).as("five submitted commands exhaust the fixed snapshot").isNull();
            assertThat(originals).hasSize(5);
            assertThat(commandIds).hasSize(5);
            List<String> turnIds = new ArrayList<>();
            page = manifest.path("collections").path("turns").path("firstPageRef").asString();
            for (int pages = 0; page != null && pages < turns.size(); pages++) {
                byte[] bytes =
                        authority
                    .snapshotPage(principal.owner(), session, text(manifest, "snapshotRef"), page)
                    .bytes();
                assertThat(originals.put(page, bytes)).isNull();
                JsonNode value = JSON.readTree(bytes);
                assertThat(value.path("readCut")).isEqualTo(manifest.path("readCut"));
                assertThat(value.path("items").size()).isEqualTo(1);
                JsonNode observed = value.path("items").get(0);
                turnIds.add(observed.path("turnRef").path("turnId").asString());
                assertThat(observed.path("progress").path("state").asString()).isEqualTo("QUEUED");
                assertThat(observed.path("outputs").path("count").asString()).isEqualTo("0");
                page = value.has("nextPageRef") ? text(value, "nextPageRef") : null;
            }
            assertThat(page).as("five submitted turns exhaust the fixed snapshot").isNull();
            assertThat(turnIds).containsExactlyElementsOf(turns.stream().map(TurnRef::turnId).toList());
            assertThat(originals).hasSize(10);
            String interactions = manifest.path("collections").path("interactions").path("firstPageRef").asString();
            JsonNode emptyCollection =
                    node(authority.snapshotPage(principal.owner(), session, text(manifest, "snapshotRef"), interactions));
            assertThat(emptyCollection.path("items").isEmpty()).isTrue();
            assertThat(emptyCollection.has("nextPageRef")).isFalse();
            String cursor = text(manifest, "tailCursor");
            long covered = Long.parseLong(manifest.path("readCut").path("revision").asString());
            for (int i = 0; i < 3; i++) {
                submit(authority, principal, session, "after snapshot " + i);
            }
            for (var original : originals.entrySet()) {
                assertThat(authority
                    .snapshotPage(principal.owner(), session, text(manifest, "snapshotRef"), original.getKey())
                    .bytes())
                    .isEqualTo(original.getValue());
            }
            for (int i = 0; i < 3; i++) {
                JsonNode eventPage = node(authority.events(principal.owner(), session, cursor));
                assertThat(eventPage.path("events").size()).isEqualTo(1);
                long sequence = Long.parseLong(eventPage.path("events").get(0).path("sequence").asString());
                assertThat(sequence).isEqualTo(++covered);
                assertThat(eventPage.path("coverage").path("throughSequence").asString()).isEqualTo(Long.toString(covered));
                cursor = text(eventPage, "nextCursor");
            }
            JsonNode empty = node(authority.events(principal.owner(), session, cursor));
            assertThat(empty.path("events").isEmpty()).isTrue();
            assertThat(text(empty, "nextCursor")).isEqualTo(cursor);
            assertThat(empty.path("coverage").path("throughSequence").asString()).isEqualTo(Long.toString(covered));
            assertThat(
                    scalar("SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id "
                            + "IS NOT NULL", DOMAIN, session.sessionId()))
                .isZero();
        }
    }

    @Test
    @Order(5)
    void sustainedTurnReadsDoNotConsumeExplicitManifestCapacityOrCreatePerReadRows() throws Exception {
        Principal principal = principal();
        SessionRef firstSession, secondSession;
        TurnRef original = null, another = null;
        OutputPage originalPage = null;
        String originalEffects = null;
        Object originalEffectsPage = null;
        String firstSnapshot = null, firstPage = null, firstEventCursor = null;
        byte[] originalSnapshotPage = null;
        long firstRevision = 0;
        try (var application = application(true)) {
            var authority = application.sessionAuthority();
            firstSession = create(authority, principal);
            secondSession = create(authority, principal);
            application.start();
            for (int index = 0; index < 40; index++) {
                SessionRef session = index % 2 == 0 ? firstSession : secondSession;
                TurnRef turn = submit(authority, principal, session, "real sustained read " + index);
                awaitTerminal(application, turn);
                TurnView view = authority.turn(principal.owner(), turn);
                assertThat(view.state()).isEqualTo(TurnView.State.TERMINAL);
                assertThat(view.outputs().totalCount()).isEqualTo(3);
                assertThat(view.outputs().collectionRef().length()).isLessThanOrEqualTo(256);
                assertThat(authority.outputs(principal.owner(), turn, Optional.of(view.outputs().collectionRef())))
                        .isEqualTo(view.outputs());
                // A second real observer may read a fresh cut, without allocating another retained collection.
                assertThat(authority.turn(principal.owner(), turn).outputs().items()).isEqualTo(view.outputs().items());
                if (index == 0) {
                    original = turn; originalPage = view.outputs(); originalEffects = view.effects().collectionRef();
                    originalEffectsPage = view.effects(); firstRevision = view.readCut().revision();
                }
                if (index == 1) another = turn;
                if (index < 32) {
                    JsonNode snapshot = node(authority.snapshot(principal.owner(), session));
                    if (index == 0) {
                        firstSnapshot = text(snapshot, "snapshotRef"); firstEventCursor = text(snapshot, "tailCursor");
                        firstPage = snapshot.path("collections").path("turns").path("firstPageRef").asString();
                        originalSnapshotPage = authority.snapshotPage(principal.owner(), session, firstSnapshot, firstPage).bytes();
                    }
                } else {
                    failure(() -> authority.snapshot(principal.owner(), session), Reason.OBSERVATION_CAPACITY);
                    assertThat(authority.turn(principal.owner(), turn).outputs().totalCount()).isEqualTo(3);
                }
            }
            assertThat(scalar("SELECT revision FROM cfa_durable_session_head WHERE command_scope_ref=?", firstSession.scope()))
                    .isGreaterThanOrEqualTo(firstRevision + 40);
            assertThat(scalar("SELECT count(*) FROM cfa_session_view_snapshot WHERE owner_binding_ref=? AND snapshot_expires_at>clock_timestamp()",
                    principal.owner().ownerBindingRef().substring(7))).isEqualTo(32);
            assertThat(scalar("SELECT count(*) FROM cfa_session_output_snapshot WHERE owner_binding_ref=? AND parent_snapshot_ref IS NULL",
                    principal.owner().ownerBindingRef().substring(7))).isZero();
            assertThat(scalar("SELECT count(*) FROM cfa_durable_session_head WHERE owner_binding_ref=? AND octet_length(observation_key)=32",
                    principal.owner().ownerBindingRef().substring(7))).isEqualTo(2);
            assertThatThrownBy(() -> execute("UPDATE cfa_durable_session_head SET observation_key=NULL WHERE command_scope_ref=?",
                    firstSession.scope())).isInstanceOf(SQLException.class);
            assertThat(authority.outputs(principal.owner(), original, Optional.of(originalPage.collectionRef()))).isEqualTo(originalPage);
            assertThat(authority.effects(principal.owner(), original, Optional.of(originalEffects))).isEqualTo(originalEffectsPage);
            assertThat(authority.snapshotPage(principal.owner(), firstSession, firstSnapshot, firstPage).bytes()).isEqualTo(originalSnapshotPage);
            long roots = scalar("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref IN (?,?)", firstSession.scope(), secondSession.scope());
            long publicMaterials = scalar("SELECT count(*) FROM cfa_session_public_material WHERE scope_ref IN (?,?)", firstSession.scope(), secondSession.scope());
            for (int observer = 0; observer < 40; observer++) authority.turn(principal.owner(), original);
            assertThat(scalar("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref IN (?,?)", firstSession.scope(), secondSession.scope())).isEqualTo(roots);
            assertThat(scalar("SELECT count(*) FROM cfa_session_public_material WHERE scope_ref IN (?,?)", firstSession.scope(), secondSession.scope())).isEqualTo(publicMaterials);
            assertCalls(firstSession, secondSession, 80, 40);
            TurnRef wrongTurn = another;
            TurnRef exactOriginal = original;
            String token = originalPage.collectionRef();
            failure(() -> authority.outputs(principal.owner(), wrongTurn, Optional.of(token)), Reason.INVALID_CURSOR);
            failure(() -> authority.effects(principal.owner(), exactOriginal, Optional.of(token)), Reason.INVALID_CURSOR);
            // Only manifest expiry releases the slot. Its event key is still retained and authenticated.
            execute("UPDATE cfa_session_view_snapshot SET observed_at=clock_timestamp()-interval '2 seconds',"
                    + "snapshot_expires_at=clock_timestamp()-interval '1 second' WHERE snapshot_ref=?", firstSnapshot);
            assertThat(node(authority.events(principal.owner(), firstSession, firstEventCursor)).path("events").isArray()).isTrue();
            assertThat(authority.snapshot(principal.owner(), firstSession).bytes()).isNotEmpty();
            assertThat(scalar("SELECT count(*) FROM cfa_session_view_snapshot WHERE snapshot_ref=?", firstSnapshot)).isEqualTo(1);

            // Capacity and original-cut assertions above consume real time. Cross-process
            // persistence must start with a fresh observation inside its declared lifetime.
            // Keep production expiry and the old-token assertions unchanged.
            var restartView = authority.turn(principal.owner(), original);
            assertThat(restartView.outputs().items()).isEqualTo(originalPage.items());
            assertThat(restartView.outputs().totalCount()).isEqualTo(originalPage.totalCount());
            originalPage = restartView.outputs();
            originalEffects = restartView.effects().collectionRef();
            originalEffectsPage = restartView.effects();
        }
        try (var restarted = application(false)) {
            var authority = restarted.sessionAuthority();
            assertThat(authority.outputs(principal.owner(), original, Optional.of(originalPage.collectionRef()))).isEqualTo(originalPage);
            assertThat(authority.effects(principal.owner(), original, Optional.of(originalEffects))).isEqualTo(originalEffectsPage);
            TurnRef exactOriginal = original;
            String token = originalPage.collectionRef();
            principal.readAllowed().set(false);
            failure(() -> authority.outputs(principal.owner(), exactOriginal, Optional.of(token)), Reason.UNAUTHORIZED);
            principal.readAllowed().set(true);
            execute("UPDATE cfa_durable_session_head SET visibility_revision=visibility_revision+1 WHERE command_scope_ref=?", firstSession.scope());
            failure(() -> authority.outputs(principal.owner(), exactOriginal, Optional.of(token)), Reason.VIEW_CHANGED);
        }
    }

    private static void awaitTerminal(PostgresDurableAgentApplication application, TurnRef turn) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (scalar("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'", turn.turnId()) == 0
                && System.nanoTime() < until) Thread.sleep(20);
        assertThat(application.lastDeliveryFailure()).isEmpty();
        assertThat(scalar("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'", turn.turnId())).isEqualTo(1);
    }

    private static void assertCalls(SessionRef first, SessionRef second, long models, long tools) throws Exception {
        String predicate = " FROM managed_v1_test.calls c JOIN cfa_durable_submission t ON c.run_id=t.run_id::text "
                + "WHERE t.scope_id=? AND t.session_id IN (?,?) AND c.kind=?";
        assertThat(scalar("SELECT count(*)" + predicate, DOMAIN, first.sessionId(), second.sessionId(), "MODEL")).isEqualTo(models);
        assertThat(scalar("SELECT count(*)" + predicate, DOMAIN, first.sessionId(), second.sessionId(), "TOOL")).isEqualTo(tools);
    }

    @Test
    @Order(6)
    void pageAndCursorLifetimesCurrentPermissionViewAndCacheLossRemainDistinct() throws Exception {
        Principal principal = principal();
        try (var application = application(false)) {
            var authority = application.sessionAuthority();
            SessionRef session = create(authority, principal);
            JsonNode manifest = node(authority.snapshot(principal.owner(), session));
            String snapshot = text(manifest, "snapshotRef"), cursor = text(manifest, "tailCursor");
            String page = manifest.path("collections").path("commands").path("firstPageRef").asString();
            principal.readAllowed().set(false);
            failure(() -> authority.snapshotPage(principal.owner(), session, snapshot, page), Reason.UNAUTHORIZED);
            failure(() -> authority.events(principal.owner(), session, cursor), Reason.UNAUTHORIZED);
            principal.readAllowed().set(true);
            assertThat(authority.snapshotPage(principal.owner(), session, snapshot, page).bytes()).isNotEmpty();
            execute("UPDATE cfa_session_view_snapshot SET observed_at=clock_timestamp()-interval '2 seconds',"
                    + "snapshot_expires_at=clock_timestamp()-interval '1 second' WHERE snapshot_ref=?", snapshot);
            failure(() -> authority.snapshotPage(principal.owner(), session, snapshot, page), Reason.SNAPSHOT_EXPIRED);
            assertThat(node(authority.events(principal.owner(), session, cursor)).path("events").isEmpty()).isTrue();
            execute("UPDATE cfa_session_view_snapshot SET cursor_expires_at=clock_timestamp()-interval '1 second' "
                    + "WHERE snapshot_ref=?", snapshot);
            failure(() -> authority.events(principal.owner(), session, cursor), Reason.CURSOR_EXPIRED);
            JsonNode replacement = node(authority.snapshot(principal.owner(), session));
            String replacementSnapshot = text(replacement, "snapshotRef");
            String replacementPage = replacement.path("collections").path("commands").path("firstPageRef").asString();
            execute("UPDATE cfa_durable_session_head SET visibility_revision=visibility_revision+1 WHERE "
                    + "command_scope_ref=?", session.scope());
            failure(() -> authority.snapshotPage(principal.owner(), session, replacementSnapshot, replacementPage),
                    Reason.VIEW_CHANGED);
            failure(() -> authority.events(principal.owner(), session, text(replacement, "tailCursor")),
                    Reason.VIEW_CHANGED);
            JsonNode visible = node(authority.snapshot(principal.owner(), session));
            String visibleSnapshot = text(visible, "snapshotRef");
            String visiblePage = visible.path("collections").path("commands").path("firstPageRef").asString();
            execute("DELETE FROM cfa_session_view_page WHERE page_ref=?", visiblePage);
            failure(() -> authority.snapshotPage(principal.owner(), session, visibleSnapshot, visiblePage),
                    Reason.SNAPSHOT_EXPIRED);
            JsonNode rebuilt = node(authority.snapshot(principal.owner(), session));
            assertThat(text(rebuilt, "snapshotRef")).isNotEqualTo(visibleSnapshot);
            String rebuiltSnapshot = text(rebuilt, "snapshotRef"), rebuiltCursor = text(rebuilt, "tailCursor");
            String rebuiltPage = rebuilt.path("collections").path("commands").path("firstPageRef").asString();
            JsonNode rebuiltContents =
                    node(authority.snapshotPage(principal.owner(), session, rebuiltSnapshot, rebuiltPage));
            assertThat(rebuiltContents.path("items").isEmpty()).isTrue();
            // Loss of the entire cache also loses its cursor authentication state.
            execute("DELETE FROM cfa_session_view_snapshot WHERE snapshot_ref=?", rebuiltSnapshot);
            failure(() -> authority.snapshotPage(principal.owner(), session, rebuiltSnapshot, rebuiltPage),
                    Reason.SNAPSHOT_EXPIRED);
            failure(() -> authority.events(principal.owner(), session, rebuiltCursor), Reason.CURSOR_EXPIRED);
            assertThat(
                    scalar("SELECT count(*) FROM cfa_durable_session_head WHERE command_scope_ref=?", session.scope()))
                .isEqualTo(1);
        }
    }

    @Test
    @Order(7)
    void unauthenticatedFutureCursorAndMissingAuthorityPrefixCannotMasqueradeAsValidCoverage() throws Exception {
        Principal principal = principal();
        try (var application = application(false)) {
            var authority = application.sessionAuthority();
            SessionRef session = create(authority, principal);
            JsonNode manifest = node(authority.snapshot(principal.owner(), session));
            String cursor = text(manifest, "tailCursor");
            String[] token = cursor.split("\\.");
            failure(() -> authority.events(principal.owner(), session, token[0] + ".999." + token[2]),
                    Reason.INVALID_CURSOR);
            submit(authority, principal, session, "first event");
            submit(authority, principal, session, "second event");
            // Deliberate corruption in a dedicated database, not a supported retention operation.
            corruptDeleteRevision(session, 1);
            failure(() -> authority.events(principal.owner(), session, cursor), Reason.CURSOR_GAP);
            Principal suffixPrincipal = principal();
            SessionRef suffix = create(authority, suffixPrincipal);
            JsonNode suffixManifest = node(authority.snapshot(suffixPrincipal.owner(), suffix));
            submit(authority, suffixPrincipal, suffix, "missing only event");
            corruptDeleteRevision(suffix, 1);
            failure(() -> authority.events(suffixPrincipal.owner(), suffix, text(suffixManifest, "tailCursor")),
                    Reason.CURSOR_GAP);
        }
    }

    @Test
    @Order(1)
    void nativeReviewBlocksUntilAuditedResolutionWhileOriginalCutsAndReceiptsSurviveReopen() throws Exception {
        observeNativeRecovery(true);
    }

    @Test
    @Order(2)
    void automaticUnknownDoesNotPretendToNeedOperatorReview() throws Exception {
        observeNativeRecovery(false);
    }

    private static void observeNativeRecovery(boolean reviewRequired) throws Exception {
        Principal principal = principal();
        NativeReadGate gate = new NativeReadGate();
        assertThat(NATIVE_READ_GATE.compareAndSet(null, gate)).isTrue();
        OriginalAdmission original;
        RetainedTurnPage beforeRecovery;
        RetainedTurnPage duringRecovery;
        RetainedTurnPage afterResolution;
        UUID effectId;
        String run;
        long resolvedAttempts;
        try (var application = application(true)) {
            try {
                var authority = application.sessionAuthority();
                original = admitOriginal(authority, principal);
                application.start();
                EffectInvocation invocation = gate.awaitEntry();
                run = invocation.runId();
                effectId = UUID.fromString(invocation.effectId());
                assertThat(invocation.operation()).isEqualTo("DISPATCH");
                assertThat(invocation.dispatchAttemptNo()).isEqualTo(1);
                DurableStore.EffectLease originalLease = originalLease(invocation);
                var store = new PostgresDurableStore(database);
                var runId = new ProcessRunId(run);
                TurnView before = authority.turn(principal.owner(), original.turn());
                assertThat(before.binding().orElseThrow().executionId()).isEqualTo(run);
                assertThat(before.state()).isEqualTo(TurnView.State.RUNNING);
                assertThat(before.waitingInteractions()).isEmpty();
                beforeRecovery = retainTurnPage(authority, principal, original.session());
                assertProgress(beforeRecovery, "RUNNING", null);
                String reviewCursor = beforeRecovery.tailCursor();
                long reviewTail = beforeRecovery.revision();

                long initialReviewRevision = scalar("SELECT review_revision FROM cf_durable_effect WHERE effect_id=?", effectId);
                boolean changed = reviewRequired
                        ? store.requestEffectReview(originalLease, "TEST_READ_HELD_BEFORE_SQL_REQUIRES_REVIEW")
                        : store.markEffectUnknown(originalLease, Duration.ofMinutes(5),
                                "TEST_READ_HELD_BEFORE_SQL_AUTOMATIC_RECOVERY");
                assertThat(changed).as("only the real current begun invocation can transition").isTrue();
                assertThat(scalar("SELECT count(*) FROM cf_durable_effect WHERE effect_id=? AND status='UNKNOWN'",
                        effectId)).isEqualTo(1);
                assertThat(store.findRun(runId).orElseThrow().activeWork().reviewRequiredEffects())
                        .isEqualTo(reviewRequired ? 1 : 0);
                long expectedReviewRevision = scalar("SELECT review_revision FROM cf_durable_effect WHERE effect_id=?", effectId);
                assertThat(expectedReviewRevision).isEqualTo(initialReviewRevision + (reviewRequired ? 1 : 0));
                TurnView recovered = authority.turn(principal.owner(), original.turn());
                assertThat(recovered.state()).isEqualTo(reviewRequired
                        ? TurnView.State.BLOCKED_EFFECT_REVIEW : TurnView.State.RUNNING);
                assertThat(recovered.waitingInteractions()).isEmpty();
                duringRecovery = retainTurnPage(authority, principal, original.session());
                assertProgress(duringRecovery, reviewRequired ? "BLOCKED" : "RUNNING",
                        reviewRequired ? "EFFECT_REVIEW_REQUIRED" : null);
                long recoveredRevision = recovered.readCut().revision();
                long adoptedFacts = nativeReviewFacts(original.session());
                assertThat(adoptedFacts).isEqualTo(reviewRequired ? 1 : 0);
                reviewCursor = assertRecoveryEvents(authority, principal, original.turn(), reviewCursor,
                        reviewTail, duringRecovery.revision(), reviewRequired
                                ? List.of(nativeReviewRevision(original.session(), true)) : List.of());
                reviewTail = duringRecovery.revision();
                assertNoEvent(authority, principal, original.session(), reviewCursor, reviewTail);
                for (int i = 0; i < 3; i++) {
                    assertThat(authority.turn(principal.owner(), original.turn()).state()).isEqualTo(recovered.state());
                    assertOriginalReceipts(authority, principal, original);
                }
                assertThat(nativeReviewFacts(original.session())).as("polls cannot append duplicate review facts").isEqualTo(adoptedFacts);
                assertThat(dispatchAttempts(effectId)).as("observation cannot retry the held invocation").isEqualTo(1);
                assertRetained(authority, principal, original.session(), beforeRecovery);

                // This fixture has independently held the exact original invocation before the SELECT.
                // Its release path ALWAYS throws, so no late execution can invalidate this test-only proof.
                // The operator decision, not a read or reopen, authorizes exactly one new dispatch.
                var resolution = new DurableStore.EffectResolution(runId, effectId, expectedReviewRevision,
                        EffectResolutionDecision.CONFIRM_NOT_EXECUTED_RETRY, null,
                        "Test gate proves original business SELECT was not entered; released original path throws",
                        new AuditPrincipal("managed-observation-test-operator"), "native-review-projection-test");
                var race = Executors.newFixedThreadPool(2);
                CountDownLatch start = new CountDownLatch(1);
                try {
                    var observed = race.submit(() -> {
                        start.await();
                        return authority.turn(principal.owner(), original.turn());
                    });
                    var resolved = race.submit(() -> {
                        start.await();
                        return store.resolveEffect(resolution);
                    });
                    start.countDown();
                    TurnView raced = observed.get(8, TimeUnit.SECONDS);
                    assertThat(raced.state()).isIn(TurnView.State.RUNNING, TurnView.State.BLOCKED_EFFECT_REVIEW);
                    assertThat(resolved.get(8, TimeUnit.SECONDS).activeWork().reviewRequiredEffects()).isZero();
                } finally {
                    race.shutdownNow();
                    assertThat(race.awaitTermination(8, TimeUnit.SECONDS)).isTrue();
                }
                // The original dispatch still owns the only dispatch slot. Therefore the original Run
                // is nonterminal and the operator-created PENDING retry has not entered the adapter.
                assertThat(dispatchAttempts(effectId)).isEqualTo(1);
                assertThat(scalar("SELECT count(*) FROM cf_durable_effect WHERE effect_id=? AND status='PENDING' "
                        + "AND review_required_at IS NULL AND resolved_review_revision=? "
                        + "AND resolution_decision='CONFIRM_NOT_EXECUTED_RETRY'", effectId, expectedReviewRevision)).isEqualTo(1);
                TurnView cleared = authority.turn(principal.owner(), original.turn());
                assertThat(cleared.state()).isEqualTo(TurnView.State.RUNNING);
                if (reviewRequired) assertThat(cleared.readCut().revision()).isGreaterThan(recoveredRevision);
                afterResolution = retainTurnPage(authority, principal, original.session());
                assertProgress(afterResolution, "RUNNING", null);
                long clearedFacts = nativeReviewFacts(original.session());
                assertThat(clearedFacts).isEqualTo(reviewRequired ? 2 : 0);
                // Continue the original cursor across effect observations and the explicit review change.
                reviewCursor = assertRecoveryEvents(authority, principal, original.turn(), reviewCursor,
                        reviewTail, afterResolution.revision(),
                        reviewRequired ? List.of(nativeReviewRevision(original.session(), false)) : List.of());
                reviewTail = afterResolution.revision();
                assertNoEvent(authority, principal, original.session(), reviewCursor, reviewTail);
                for (int i = 0; i < 3; i++) {
                    assertThat(authority.turn(principal.owner(), original.turn()).state()).isEqualTo(TurnView.State.RUNNING);
                }
                assertThat(nativeReviewFacts(original.session())).isEqualTo(clearedFacts);
                assertRetained(authority, principal, original.session(), duringRecovery);
                assertRetained(authority, principal, original.session(), beforeRecovery);
                assertOriginalReceipts(authority, principal, original);
                assertThat(dispatchAttempts(effectId)).isEqualTo(1);

                assertThat(NATIVE_READ_GATE.compareAndSet(gate, null)).isTrue();
                gate.close();
                awaitTerminal(application, original.turn());
                assertThat(authority.turn(principal.owner(), original.turn()).binding().orElseThrow().executionId()).isEqualTo(run);
                assertThat(scalar("SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=?",
                        DOMAIN, original.session().sessionId())).isEqualTo(1);
                resolvedAttempts = dispatchAttempts(effectId);
                assertThat(resolvedAttempts).as("the explicit operator retry alone admits one new attempt").isEqualTo(2);
                assertThat(scalar("SELECT count(*) FROM managed_v1_test.calls WHERE kind='TOOL' AND run_id=?", run)).isEqualTo(1);
                assertOriginalReceipts(authority, principal, original);
            } finally {
                // Release before application.close(); never leave the worker held during bounded drain.
                NATIVE_READ_GATE.compareAndSet(gate, null);
                gate.close();
            }
        }
        try (var reopened = application(false)) {
            var authority = reopened.sessionAuthority();
            assertOriginalReceipts(authority, principal, original);
            assertThat(authority.turn(principal.owner(), original.turn()).binding().orElseThrow().executionId()).isEqualTo(run);
            assertRetained(authority, principal, original.session(), beforeRecovery);
            assertRetained(authority, principal, original.session(), duringRecovery);
            assertRetained(authority, principal, original.session(), afterResolution);
            // Replay the original complete prefix, including legitimate effect observations, after reopen.
            assertRecoveryEvents(authority, principal, original.turn(), beforeRecovery.tailCursor(),
                    beforeRecovery.revision(), afterResolution.revision(), reviewRequired
                            ? List.of(nativeReviewRevision(original.session(), true),
                                    nativeReviewRevision(original.session(), false)) : List.of());
            assertProgress(duringRecovery, reviewRequired ? "BLOCKED" : "RUNNING",
                    reviewRequired ? "EFFECT_REVIEW_REQUIRED" : null);
            assertProgress(afterResolution, "RUNNING", null);
            assertThat(dispatchAttempts(effectId)).as("reopen and immutable-cut reads cannot dispatch").isEqualTo(resolvedAttempts);
        }
    }

    private static OriginalAdmission admitOriginal(PostgresSessionAuthority authority, Principal principal) {
        String creationScope = authority.creationScope(principal.owner()).scope();
        String createKey = key();
        byte[] createBody = "{}".getBytes(StandardCharsets.UTF_8);
        CommandReceipt createReceipt = authority.command(principal.owner(), createKey,
                StrictJsonReader.read(createBody, 1_048_576),
                new CommandReadContext.Create(creationScope, principal.actor(), Optional.empty()));
        SessionRef session = ((CommandReceipt.SessionCreated) createReceipt.result()).sessionRef();
        String submitKey = key();
        byte[] submitBody = ManagedV1Publication.canonical(Map.of("input",
                Map.of("content", List.of(Map.of("type", "text", "text", "hold the original SQL read")))));
        CommandReceipt submitReceipt = authority.command(principal.owner(), submitKey,
                StrictJsonReader.read(submitBody, 1_048_576),
                new CommandReadContext.Submit(session, principal.actor(), Optional.empty()));
        TurnRef turn = ((CommandReceipt.TurnAccepted) submitReceipt.result()).turnRef();
        return new OriginalAdmission(creationScope, createKey, submitKey, session, turn, createBody, submitBody,
                CommandReceiptCodec.encode(createReceipt).bytes(), CommandReceiptCodec.encode(submitReceipt).bytes());
    }

    private static void assertOriginalReceipts(PostgresSessionAuthority authority, Principal principal, OriginalAdmission original) {
        assertThat(CommandReceiptCodec.encode(authority.lookup(principal.owner(), original.creationScope(), original.createKey())
                .receipt().orElseThrow()).bytes()).isEqualTo(original.createReceipt());
        assertThat(CommandReceiptCodec.encode(authority.lookup(principal.owner(), original.session(), original.submitKey())
                .receipt().orElseThrow()).bytes()).isEqualTo(original.submitReceipt());
        // Exact original keys and bodies are replayed; this never mints another execution identity.
        assertThat(CommandReceiptCodec.encode(authority.command(principal.owner(), original.createKey(),
                StrictJsonReader.read(original.createBody(), 1_048_576),
                new CommandReadContext.Create(original.creationScope(), principal.actor(), Optional.empty()))).bytes())
                .isEqualTo(original.createReceipt());
        assertThat(CommandReceiptCodec.encode(authority.command(principal.owner(), original.submitKey(),
                StrictJsonReader.read(original.submitBody(), 1_048_576),
                new CommandReadContext.Submit(original.session(), principal.actor(), Optional.empty()))).bytes())
                .isEqualTo(original.submitReceipt());
    }

    private static DurableStore.EffectLease originalLease(EffectInvocation invocation) throws Exception {
        // Read-only extraction of the real current token; no fabricated effect or native state update.
        try (var c = database.getConnection(); var query = c.prepareStatement(
                "SELECT e.lease_token FROM cf_durable_effect e JOIN cf_durable_effect_attempt a "
                + "ON a.attempt_token=e.lease_token AND a.effect_id=e.effect_id AND a.run_id=e.run_id "
                + "WHERE e.run_id=? AND e.effect_id=? AND e.status='RUNNING' AND e.running_operation='DISPATCH' "
                + "AND a.operation='DISPATCH' AND a.started_at IS NOT NULL")) {
            query.setObject(1, UUID.fromString(invocation.runId()));
            query.setObject(2, UUID.fromString(invocation.effectId()));
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).as("the original adapter entry was admitted by native beginEffectInvocation").isTrue();
                UUID token = rows.getObject(1, UUID.class);
                assertThat(sha(token.toString().getBytes(StandardCharsets.UTF_8))).isEqualTo(invocation.leaseTokenFingerprint());
                assertThat(rows.next()).isFalse();
                return new DurableStore.EffectLease(new ProcessRunId(invocation.runId()), UUID.fromString(invocation.effectId()), token);
            }
        }
    }

    private static long dispatchAttempts(UUID effect) throws Exception {
        return scalar("SELECT dispatch_attempts FROM cf_durable_effect WHERE effect_id=?", effect);
    }

    private static long nativeReviewFacts(SessionRef session) throws Exception {
        // Guard the binary TURN_OBSERVED variant before decoding the JSON subtype.
        return scalar("SELECT count(*) FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=? "
                + "AND CASE WHEN kind='TURN_OBSERVED' AND substring(fact_bytes FROM 1 FOR 1)=decode('7b','hex') "
                + "THEN convert_from(fact_bytes,'UTF8')::jsonb ELSE '{}'::jsonb END "
                + "@> jsonb_build_object('schema','cfa.native-review-observation/1')", DOMAIN, session.sessionId());
    }

    private static long nativeReviewRevision(SessionRef session, boolean required) throws Exception {
        // A read cut can advance past the adopted review fact because later effect knowledge is legal.
        // Read the original fact's position as an independent oracle; never manufacture native or Session state.
        long revision = scalar("SELECT max(revision) FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=? "
                + "AND CASE WHEN kind='TURN_OBSERVED' AND substring(fact_bytes FROM 1 FOR 1)=decode('7b','hex') "
                + "THEN convert_from(fact_bytes,'UTF8')::jsonb ELSE '{}'::jsonb END "
                + "@> jsonb_build_object('schema','cfa.native-review-observation/1','reviewRequired',?::boolean)",
                DOMAIN, session.sessionId(), required);
        assertThat(revision).as("the explicit review adoption has an original retained source position").isPositive();
        return revision;
    }

    private static RetainedTurnPage retainTurnPage(PostgresSessionAuthority authority, Principal principal, SessionRef session) {
        JsonNode manifest = node(authority.snapshot(principal.owner(), session));
        String snapshot = text(manifest, "snapshotRef");
        String page = manifest.path("collections").path("turns").path("firstPageRef").asString();
        return new RetainedTurnPage(snapshot, page, authority.snapshotPage(principal.owner(), session, snapshot, page).bytes(),
                text(manifest, "tailCursor"), Long.parseLong(manifest.path("readCut").path("revision").asString()));
    }

    private static String assertRecoveryEvents(PostgresSessionAuthority authority, Principal principal, TurnRef turn,
            String cursor, long afterRevision, long throughRevision, List<Long> reviewRevisions) {
        // Effect knowledge can change in the same refresh. Never filter those events or skip their positions.
        List<Long> observedReviewRevisions = new ArrayList<>();
        long covered = afterRevision;
        while (covered < throughRevision) {
            var page = ObservationReader.events(authority.events(principal.owner(), turn.sessionRef(), cursor).bytes());
            assertThat(page.sessionRef()).isEqualTo(turn.sessionRef());
            assertThat(page.events()).hasSize(1); // this suite explicitly advertises maxPageItems=1
            var event = page.events().get(0);
            assertThat(event.sequence()).isEqualTo(covered + 1);
            assertThat(event.revision()).isEqualTo(event.sequence());
            assertThat(event.kind()).isIn(SessionEvent.Kind.TURN_OBSERVED, SessionEvent.Kind.EFFECT_OBSERVED);
            assertThat(event.subject().type()).isEqualTo(SessionEvent.Subject.Type.TURN);
            assertThat(event.subject().turnRef()).contains(turn);
            if (event.kind() == SessionEvent.Kind.TURN_OBSERVED) observedReviewRevisions.add(event.revision());
            assertThat(page.throughSequence()).isEqualTo(event.sequence()).isLessThanOrEqualTo(throughRevision);
            assertThat(page.readCut().revision()).isGreaterThanOrEqualTo(throughRevision);
            assertThat(page.nextCursor()).isNotEqualTo(cursor);
            covered = page.throughSequence();
            cursor = page.nextCursor();
        }
        assertThat(covered).isEqualTo(throughRevision);
        assertThat(observedReviewRevisions).containsExactlyElementsOf(reviewRevisions);
        return cursor;
    }

    private static void assertNoEvent(PostgresSessionAuthority authority, Principal principal, SessionRef session,
            String cursor, long coveredRevision) {
        var page = ObservationReader.events(authority.events(principal.owner(), session, cursor).bytes());
        assertThat(page.events()).isEmpty();
        assertThat(page.nextCursor()).isEqualTo(cursor);
        assertThat(page.throughSequence()).isEqualTo(coveredRevision);
        assertThat(page.readCut().revision()).isEqualTo(coveredRevision);
    }

    private static void assertRetained(PostgresSessionAuthority authority, Principal principal, SessionRef session, RetainedTurnPage page) {
        assertThat(authority.snapshotPage(principal.owner(), session, page.snapshot(), page.page()).bytes()).isEqualTo(page.bytes());
    }

    private static void assertProgress(RetainedTurnPage page, String state, String reason) {
        JsonNode items = JSON.readTree(page.bytes()).path("items");
        assertThat(items.size()).isEqualTo(1);
        JsonNode progress = items.get(0).path("progress");
        assertThat(progress.path("state").asString()).isEqualTo(state);
        if (reason == null) assertThat(progress.has("reasonCode")).isFalse();
        else assertThat(progress.path("reasonCode").asString()).isEqualTo(reason);
    }

    private record OriginalAdmission(String creationScope, String createKey, String submitKey, SessionRef session,
            TurnRef turn, byte[] createBody, byte[] submitBody, byte[] createReceipt, byte[] submitReceipt) {}
    private record RetainedTurnPage(String snapshot, String page, byte[] bytes, String tailCursor, long revision) {}

    private static final class NativeReadGate implements AutoCloseable {
        private final AtomicBoolean first = new AtomicBoolean(true);
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile EffectInvocation invocation;

        void hold(DurableEffectContext context) {
            if (!first.compareAndSet(true, false)) return;
            invocation = context.invocationAuthority().orElseThrow();
            entered.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Native read gate timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Native read gate interrupted before business SQL", interrupted);
            }
            throw new IllegalStateException("Test releases revoked original invocation without entering business SQL");
        }

        EffectInvocation awaitEntry() throws Exception {
            assertThat(entered.await(20, TimeUnit.SECONDS)).as("real fixture READ entered with native authority").isTrue();
            return invocation;
        }

        @Override public void close() { release.countDown(); }
    }

    private static PostgresDurableAgentApplication application(boolean worker) throws Exception {
        return application(worker, catalog);
    }

    private static PostgresDurableAgentApplication application(boolean worker, DurableAgentDeploymentSource deployments)
            throws Exception {
        return new PostgresDurableAgentApplication(database, DOMAIN,
                MessageDigest.getInstance("SHA-256").digest("observation-inbox-key".getBytes(StandardCharsets.UTF_8)),
                deployments, publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                configuration -> configuration
                    .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                    .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(100), "observation-test"))
                    .worker(
                            new DurableProcessEngineConfig.Worker(worker, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1)), settings);
    }

    private static Principal principal() throws Exception {
        String name = "observation-" + UUID.randomUUID();
        AtomicBoolean read = new AtomicBoolean(true);
        IntentActor actor = new IntentActor("observation-issuer", name, ActorKind.HUMAN);
        return new Principal(actor,
                new TrustedOwner(actor, "sha256:" + sha(name.getBytes(StandardCharsets.UTF_8)), action -> action != TrustedOwner.Action.READ
                || read.get()), read);
    }

    private static SessionRef create(PostgresSessionAuthority authority, Principal principal) {
        String parent = authority.creationScope(principal.owner()).scope();
        CommandReceipt receipt = authority.command(principal.owner(), key(),
                StrictJsonReader.read("{}".getBytes(StandardCharsets.UTF_8), 1_048_576),
                new CommandReadContext.Create(parent, principal.actor(), Optional.empty()));
        return ((CommandReceipt.SessionCreated) receipt.result()).sessionRef();
    }

    private static TurnRef submit(PostgresSessionAuthority authority, Principal principal, SessionRef session,
            String input) {
        byte[] body = ManagedV1Publication.canonical(Map.of("input",
                Map.of("content", List.of(Map.of("type", "text", "text", input)))));
        CommandReceipt receipt = authority.command(principal.owner(), key(), StrictJsonReader.read(body, 1_048_576),
                new CommandReadContext.Submit(session, principal.actor(), Optional.empty()));
        return ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
    }

    private static void expireAllProjectionClocks(SessionRef session) throws Exception {
        execute("UPDATE cfa_session_view_snapshot SET observed_at=clock_timestamp()-interval '2 seconds',"
                + "snapshot_expires_at=clock_timestamp()-interval '1 second',cursor_expires_at=clock_timestamp()-interval '1 second' "
                + "WHERE scope_ref=?", session.scope());
        execute("UPDATE cfa_session_output_snapshot SET observed_at=clock_timestamp()-interval '2 seconds',"
                + "expires_at=clock_timestamp()-interval '1 second' WHERE scope_ref=?", session.scope());
    }

    private static void corruptPage(String pageRef) throws Exception {
        // Deliberate storage corruption in this suite's isolated database, never a supported update.
        try (Connection c = database.getConnection()) {
            c.setAutoCommit(false);
            try (var s = c.createStatement()) {
                s.execute("ALTER TABLE cfa_session_view_page DISABLE TRIGGER cfa_view_page_immutable");
                try (var update = c.prepareStatement("UPDATE cfa_session_view_page SET page_bytes=? WHERE page_ref=?")) {
                    update.setBytes(1, "corrupt retained page".getBytes(StandardCharsets.UTF_8));
                    update.setString(2, pageRef);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                s.execute("ALTER TABLE cfa_session_view_page ENABLE TRIGGER cfa_view_page_immutable");
                c.commit();
            } catch (Exception failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    private static void corruptDeleteRevision(SessionRef session, long revision) throws Exception {
        try (Connection c = database.getConnection()) {
            c.setAutoCommit(false);
            try (var s = c.createStatement()) {
                s.execute(
                        "ALTER TABLE cfa_durable_session_revision_fact DISABLE TRIGGER cfa_session_revision_append_only");
                try (var delete = c.prepareStatement(
                        "DELETE FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=? AND revision=?")) {
                    delete.setString(1, DOMAIN);
                    delete.setString(2, session.sessionId());
                    delete.setLong(3, revision);
                    assertThat(delete.executeUpdate()).isEqualTo(1);
                }
                // Flush deferred observation FKs before restoring the immutable trigger. This deliberate
                // corruption removes a command revision, not a referenced Effect fact.
                s.execute("SET CONSTRAINTS ALL IMMEDIATE");
                s.execute(
                        "ALTER TABLE cfa_durable_session_revision_fact ENABLE TRIGGER cfa_session_revision_append_only");
                c.commit();
            } catch (Exception failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    private static List<OutputPage.Item> assertSqlOutputPages(PostgresSessionAuthority authority, Principal principal,
            TurnRef turn, OutputPage first) {
        assertThat(first.totalCount()).isEqualTo(3);
        assertThat(first.items()).hasSize(1);
        assertThat(first.nextPageRef()).isPresent();
        OutputPage second = authority.outputs(principal.owner(), turn, first.nextPageRef());
        assertThat(second.totalCount()).isEqualTo(3);
        assertThat(second.items()).hasSize(1);
        assertThat(second.nextPageRef()).isPresent();
        OutputPage third = authority.outputs(principal.owner(), turn, second.nextPageRef());
        assertThat(third.totalCount()).isEqualTo(3);
        assertThat(third.items()).hasSize(1);
        assertThat(third.nextPageRef()).isEmpty();
        assertThat(second.readCut()).isEqualTo(first.readCut());
        assertThat(third.readCut()).isEqualTo(first.readCut());
        assertThat(second.collectionRef()).isEqualTo(first.collectionRef());
        assertThat(third.collectionRef()).isEqualTo(first.collectionRef());
        List<OutputPage.Item> outputs = List.of(first.items().get(0), second.items().get(0), third.items().get(0));
        assertThat(outputs).extracting(OutputPage.Item::outputId).doesNotHaveDuplicates();
        assertThat(outputs).extracting(OutputPage.Item::kind).containsExactly("MESSAGE", "TOOL_RESULT", "MESSAGE");
        for (int index = 0; index < outputs.size(); index++) {
            OutputPage.Item item = outputs.get(index);
            var material = authority.material(principal.owner(), turn.sessionRef().scope(), item.contentRef());
            assertThat(material.contentRef()).isEqualTo(item.contentRef());
            if (index == 1) {
                assertThat(material.schema()).isEqualTo("compileflow-agent.tool-result-payload/v1");
                assertThat(ContentMaterials
                    .readToolResultPayload(material.bytes(), item.contentRef(), item.byteLength())
                    .payload()
                    .requireTextOnly())
                    .isEqualTo("OBSERVATION:first:1200");
            } else {
                assertThat(material.schema()).isEqualTo("compileflow-agent.message-payload/v1");
                assertThat(ContentMaterials
                    .readMessagePayload(material.bytes(), item.contentRef(), item.byteLength())
                    .content())
                    .containsExactly(MessageContent.text(index == 0 ? "" : "OBSERVATION:first:1200"));
            }
        }
        return outputs;
    }

    private static JsonNode node(ObservationDocument document) {
        return JSON.readTree(document.bytes());
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asString();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void failure(Throwing action, Reason reason) {
        assertThatThrownBy(action::run)
            .isInstanceOfSatisfying(SessionAuthorityException.class, failure -> assertThat(failure.reason())
                .isEqualTo(reason));
    }

    private static long scalar(String sql, Object... args) throws Exception {
        try (Connection c = database.getConnection();
                var query = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                query.setObject(i + 1, args[i]);
            }
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static void execute(String sql, Object... args) throws Exception {
        try (Connection c = database.getConnection();
                var statement = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            statement.executeUpdate();
        }
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String release) throws Exception {
        Map<String, Object> value;
        try (InputStream input =
                ManagedObservationConformanceTest.class.getResourceAsStream("/managed-v1/profile-template.value.json")) {
            value = JSON.readValue(input.readAllBytes(), Map.class);
        }
        Map<String, Object> execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "managed-observation-transaction");
        execution.put("qualificationRef",
                "sha256:"
                + sha(ManagedV1Publication.canonical(Map.of("kind", "TEST_INPUT_ONLY", "releaseRef", release,
                        "javaRuntime", System.getProperty("java.runtime.version"), "domain", DOMAIN))));
        Map<String, Object> observation =
                (Map<String, Object>) ((Map<String, Object>) value.get("limits")).get("observation");
        observation.put("maxPageItems", "1");
        observation.put("maxConcurrentSnapshotsPerOwner", "32");
        return ProfileReaderV1.readEffective(ManagedV1Publication.canonical(Map.of("value", value, "digest",
                        "sha256:" + sha(ManagedV1Publication.canonical(value)))), 1_048_576);
    }

    private record Principal(IntentActor actor, TrustedOwner owner, AtomicBoolean readAllowed) {}

    @FunctionalInterface
    private interface Throwing {
        void run() throws Exception;
    }
}
