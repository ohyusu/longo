package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.session.InteractionAuthorization;
import io.github.ohyusu.longo.durable.session.InteractionMaterialResolver;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import io.github.ohyusu.longo.service.RegisteredManagedExecutionHost;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import io.github.ohyusu.longo.service.application.ManagedApplications;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone, actual-JAR consumer. Uses public publication, Session commands, native Effects,
 * PostgresChildController, PostgresSessionChildWakes, and actual PostgreSQL transactions.
 * Requires an explicitly isolated test database. Does not contact a model endpoint.
 */
public final class ChildCollectDeadlineProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final IntentActor ACTOR = new IntentActor("collect-probe", "owner", ActorKind.SERVICE);
    private static final String OWNER = InternalMaterialCodec.encode(Map.of("owner", "collect-probe"), 1024).digest();
    static final TrustedOwner OWNER_AUTHORITY = new TrustedOwner(ACTOR, OWNER, action -> true);
    private static final byte[] TEST_KEY = new byte[32]; // Isolated fixture material, never deployment credentials.

    public static void main(String[] args) throws Exception {
        String selected = args.length == 0 ? "late-wake" : args[0];
        boolean crashPhase = selected.equals("crash-prepare") || selected.equals("crash-resume");
        require(!crashPhase || args.length >= 2, "Crash phase requires an owned checkpoint path");
        int modeIndex = crashPhase ? 2 : 1;
        ProcessRuntimeMode mode = args.length <= modeIndex ? ProcessRuntimeMode.INTERPRETED : ProcessRuntimeMode.valueOf(args[modeIndex]);
        Set<String> cases = Set.of("late-wake", "observe-ack-loss", "parent-lock", "expired-receipt", "settled-work", "clock-regression", "deadline-equality");
        require(crashPhase || cases.contains(selected), "Exactly one scenario per fresh database is required");
        String url = System.getenv("LONGO_DURABLE_TEST_URL");
        require(url != null && url.startsWith("jdbc:postgresql://127.0.0.1:"), "Explicit isolated loopback PostgreSQL URL required");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        config.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        config.setMaximumPoolSize(20); config.setMinimumIdle(0); config.setConnectionTimeout(5000);
        config.setPoolName("child-collect-probe");
        try (var database = new HikariDataSource(config)) {
            migrate(database);
            if (crashPhase) {
                Path checkpoint = Path.of(args[1]);
                if (selected.equals("crash-prepare")) {
                    try (var fixture = new Fixture(database, mode)) { crashPrepare(fixture, checkpoint); }
                } else {
                    try (var fixture = new Fixture(database, mode, checkpoint(checkpoint))) { crashResume(fixture); }
                }
                return;
            }
            for (String scenario : List.of(selected)) {
                try (var fixture = new Fixture(database, mode)) {
                    switch (scenario) {
                        case "late-wake" -> lateWake(fixture, false);
                        case "observe-ack-loss" -> lateWake(fixture, true);
                        case "parent-lock" -> parentLock(fixture);
                        case "expired-receipt" -> expiredReceipt(fixture);
                        case "settled-work" -> settledWork(fixture);
                        case "clock-regression" -> clockRegression(fixture, false);
                        case "deadline-equality" -> clockRegression(fixture, true);
                        default -> throw new AssertionError(scenario);
                    }
                    System.out.println("PASS " + scenario + " " + mode + " originalRun=" + fixture.run);
                }
            }
        }
    }


    private static void crashPrepare(Fixture f, Path checkpoint) throws Exception {
        f.startOriginal(); f.faults.dropCollect.set(true); f.prepareCollect(); f.controls.deliverChild();
        Observation original = f.awaitDelivery();
        require(original.observedAt().isBefore(f.prepared.deadline()),
                "Crash source was not accepted before D: observedAt=" + original.observedAt() + " deadline=" + f.prepared.deadline());
        await(() -> f.faults.blockedCollect.get() > 0, "blocked notification before abrupt JVM death");
        require(f.databaseNow().plusMillis(500).isBefore(f.prepared.deadline()), "Crash checkpoint missed pending Wait window");
        require(f.rows("SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='pg-child-collect'",
                f.namespace, f.run).isEmpty(), "Collect already resolved before crash");
        var state = new LinkedHashMap<String, Object>();
        state.put("schema", "example.child-collect-checkpoint/1");
        state.put("runtimeMode", f.mode.name()); state.put("domain", f.domain); state.put("namespace", f.namespace);
        state.put("parentRelease", f.parent.releaseRef()); state.put("targetRelease", f.target.releaseRef());
        state.put("targetParent", f.targetParent.value()); state.put("targetBinding", f.childTarget.bindingRef());
        state.put("sessionScope", f.session.scope()); state.put("sessionId", f.session.sessionId());
        state.put("turnId", f.turn.turnId()); state.put("workId", f.work.commandId()); state.put("run", f.run);
        state.put("childKey", f.childKey); state.put("childBody", Base64.getEncoder().encodeToString(f.childBody));
        state.put("childReceipt", Base64.getEncoder().encodeToString(f.childReceipt));
        state.put("inputFrameRef", f.prepared.inputFrameRef()); state.put("toolEffectId", f.prepared.toolEffectId());
        state.put("requestRef", f.prepared.requestRef()); state.put("deadline", f.prepared.deadline().toString());
        state.put("observeEffect", f.workRow().text("delivery_effect_id"));
        state.put("observeResult", f.only("SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='pg-child-observe'",
                f.namespace, f.run, f.workRow().text("delivery_effect_id")).text("result_digest"));
        state.put("observedAt", original.observedAt().toString()); state.put("deliveryRef", original.deliveryRef());
        byte[] bytes = InternalMaterialCodec.encode(state, 1_048_576).bytes();
        try (var channel = FileChannel.open(checkpoint, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
        }
        System.out.println("CHECKPOINT original-delivery-committed collect-pending deadline=" + f.prepared.deadline());
        System.out.flush();
        // Intentional abrupt process death: no application close, shutdown hook, or orderly lease release.
        Runtime.getRuntime().halt(71);
        throw new AssertionError("Runtime.halt returned");
    }

    private static void crashResume(Fixture f) throws Exception {
        await(() -> !f.databaseNow().isBefore(f.prepared.deadline()), "original persisted deadline after process restart");
        Observation original = f.observation();
        var state = f.restored;
        require(original.observedAt().toString().equals(state.get("observedAt"))
                && original.deliveryRef().equals(state.get("deliveryRef")), "Restart replaced original delivery evidence");
        require(f.workRow().text("delivery_effect_id").equals(state.get("observeEffect")), "Restart changed exact observe Effect");
        require(f.only("SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='pg-child-observe'",
                f.namespace, f.run, state.get("observeEffect")).text("result_digest").equals(state.get("observeResult")),
                "Restart rewrote original observe receipt");
        var collected = f.awaitCollect();
        require(collected.value().result().outcome().name().equals("SUCCEEDED")
                && collected.value().deliveryCutRef().equals(original.deliveryRef()), "Crash recovery lost qualified original delivery");
        f.assertTimedOutWait();
        f.faults.dropCollect.set(false);
        var request = f.controls.afterCollect.get(20, TimeUnit.SECONDS);
        require(JSON.writeValueAsString(AgentObservationCodec.encodeMessages(request.messages())).contains("ORIGINAL_CHILD_DELIVERY"),
                "Recovered parent provider lacks original delivery");
        f.controls.finishParent(); f.awaitReleased();
        require(f.publicWork().adoption().orElseThrow().runId().equals(f.run), "Restart adopted into a different Run");
        f.replayOriginalChildCommand();
        require(f.controls.parentCalls.get() == 2 && f.controls.childCalls.get() == 1, "Restart redispatched an original model request");
        f.assertWrittenStoragePair(); f.assertMissingReceiptFailsClosed();
        System.out.println("PASS crash-resume " + f.mode + " originalRun=" + f.run);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> checkpoint(Path path) throws Exception {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "Original checkpoint file required");
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { bytes = input.readNBytes(1_048_577); }
        require(bytes.length <= 1_048_576, "Checkpoint size bound");
        Map<String, Object> value = JSON.readValue(bytes, Map.class);
        require("example.child-collect-checkpoint/1".equals(value.get("schema")), "Checkpoint schema mismatch");
        return Map.copyOf(value);
    }

    private static void lateWake(Fixture f, boolean ackLoss) throws Exception {
        f.startOriginal();
        f.assertEmptyStoragePair();
        f.faults.dropCollect.set(true);
        f.faults.loseObserveAck.set(ackLoss);
        f.prepareCollect();
        f.controls.deliverChild();
        Observation original = f.awaitDelivery();
        require(original.observedAt().isBefore(f.prepared.deadline()),
                "Original parent acceptance must precede D: observedAt=" + original.observedAt() + " deadline=" + f.prepared.deadline());
        await(() -> f.faults.blockedCollect.get() > 0, "real collect notification attempts");
        var receipt = f.awaitCollect();
        require(receipt.value().result().outcome().name().equals("SUCCEEDED"), "Late notification lost an on-time original delivery");
        require(receipt.value().deliveryCutRef().equals(original.deliveryRef()), "Collect changed original delivery identity");
        require(!receipt.value().observedAt().isBefore(f.prepared.deadline()), "Collect did not resume after D");
        f.assertTimedOutWait();
        require(f.faults.lostObserveAcks.get() == (ackLoss ? 1 : 0), "Observe ACK injection did not execute exactly once");
        f.faults.dropCollect.set(false);
        await(() -> f.publicWork().adoption().isPresent(), "original delivery adoption");
        var work = f.publicWork();
        require(work.adoption().orElseThrow().runId().equals(f.run), "Adoption rebound original Run");
        require(work.goalRevision() == 1 && work.adoption().orElseThrow().callId().equals("original-collect"),
                "Adoption rebound original work/goal/call");
        String messages = JSON.writeValueAsString(AgentObservationCodec.encodeMessages(
                f.controls.afterCollect.get(20, TimeUnit.SECONDS).messages()));
        require(messages.contains("ORIGINAL_CHILD_DELIVERY"), "Next real parent provider input lacks original delivery");
        f.controls.finishParent();
        f.awaitReleased();
        f.assertWrittenStoragePair();
        f.assertMissingReceiptFailsClosed();
        String originalReceipt = f.collectRow().text("result_digest");
        int parentCalls = f.controls.parentCalls.get(), childCalls = f.controls.childCalls.get();
        f.purgeConsumedWaits();
        f.stop();
        f.open();
        require(f.observation().equals(original), "Restart changed original accepted time or identity");
        require(f.collectRow().text("result_digest").equals(originalReceipt), "Restart changed original collect receipt");
        require(f.publicWork().adoption().equals(work.adoption()), "Restart lost original adoption");
        f.replayOriginalChildCommand();
        require(f.controls.parentCalls.get() == parentCalls && f.controls.childCalls.get() == childCalls,
                "Original command replay dispatched another provider request");
    }

    private static void expiredReceipt(Fixture f) throws Exception {
        f.startOriginal(); f.faults.dropCollect.set(true); f.prepareCollect();
        f.faults.holdObserve.set(true); f.controls.deliverChild();
        require(f.faults.observeEntered.await(10, TimeUnit.SECONDS), "Original observe did not reach connection barrier");
        var first = f.awaitCollect();
        require(first.value().result().errorCode().equals("CHILD_SOURCE_UNAVAILABLE"), "Missing source did not freeze expiry");
        String originalReceipt = f.collectRow().text("result_digest");
        f.assertTimedOutWait();
        f.faults.releaseObserve();
        Observation late = f.awaitDelivery();
        require(!late.observedAt().isBefore(f.prepared.deadline()), "Expected actual late parent observation");
        require(f.collectRow().text("result_digest").equals(originalReceipt), "Late delivery replaced original expiry");
        require(f.collect().equals(first), "Old collect result changed after late delivery");
        require(f.publicWork().adoption().isEmpty(), "Expired original occurrence adopted a late delivery");
        f.settle(); f.faults.dropCollect.set(false); f.awaitReleased();
    }

    private static void parentLock(Fixture f) throws Exception {
        f.startOriginal(); f.faults.dropCollect.set(true); f.prepareCollect();
        f.faults.observeLockArmed.set(true); f.controls.deliverChild();
        require(f.faults.observeLockAttempt.await(10, TimeUnit.SECONDS), "Production observe did not reach its parent lock");
        int observePid = f.faults.observeBackendPid.get();
        int blockerPid;
        record LockWait(Instant startedAt, Instant sampledAt, String directBlockers) {}
        var lockSample = new AtomicReference<LockWait>();
        try (var c = f.database.getConnection(); var monitor = f.database.getConnection();
                var witness = monitor.prepareStatement("""
                        WITH RECURSIVE blockers(pid) AS (
                            SELECT unnest(pg_catalog.pg_blocking_pids(?))
                            UNION
                            SELECT unnest(pg_catalog.pg_blocking_pids(pid)) FROM blockers
                        )
                        SELECT waitstart, statement_timestamp() AS sampled_at,
                               pg_catalog.pg_blocking_pids(pid)::text AS direct_blockers
                        FROM pg_catalog.pg_locks
                        WHERE pid=? AND NOT granted AND waitstart IS NOT NULL
                          AND EXISTS (SELECT 1 FROM blockers WHERE pid=?)
                        """)) {
            c.setAutoCommit(false);
            blockerPid = c.unwrap(org.postgresql.PGConnection.class).getBackendPID();
            require(observePid > 0 && observePid != blockerPid, "Original observe backend was not identified");
            witness.setInt(1, observePid);
            witness.setInt(2, observePid);
            witness.setInt(3, blockerPid);
            // Stage the real observer at its row-lock statement, and both test connections, before the
            // bounded hold. Holding the parent earlier would exhaust unrelated readers' five-second lock budget.
            await(() -> !PostgresSessionAuthority.now(monitor).isBefore(f.prepared.deadline().minusSeconds(2)),
                    "original deadline enters bounded parent-lock window");
            try (var q = c.prepareStatement("SELECT session_id FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR UPDATE")) {
                q.setString(1, f.domain); q.setString(2, f.session.sessionId());
                try (var r = q.executeQuery()) { require(r.next(), "Original parent head absent"); }
            }
            // Release immediately after acquisition. This holder must precede any qualifying observer wait.
            f.faults.releaseObserve();
            await(() -> {
                try (var waits = witness.executeQuery()) {
                    if (!waits.next()) return false;
                    Instant sampledAt = waits.getTimestamp("sampled_at").toInstant();
                    if (sampledAt.isBefore(f.prepared.deadline().plusMillis(100))) return false;
                    // A queued row-lock contender can stand between the observer and our holder.
                    // UNION visits each blocker PID once. Only a chain reaching this holder qualifies.
                    lockSample.set(new LockWait(waits.getTimestamp("waitstart").toInstant(), sampledAt,
                            waits.getString("direct_blockers")));
                    return true;
                }
            }, "original observe backend " + observePid + " blocked by fixture parent-lock holder " + blockerPid);
            require(lockSample.get().startedAt().isBefore(f.prepared.deadline()),
                    "Original observe was not blocked before deadline: wait=" + lockSample.get() + " deadline=" + f.prepared.deadline());
            c.commit();
        }
        Observation late = f.awaitDelivery();
        System.out.println("PARENT_LOCK_TIMING blockedAt=" + lockSample.get().startedAt() + " deadline=" + f.prepared.deadline()
                + " observedAt=" + late.observedAt() + " sampledAt=" + lockSample.get().sampledAt()
                + " observerPid=" + observePid + " holderPid=" + blockerPid + " directBlockers=" + lockSample.get().directBlockers());
        require(!late.observedAt().isBefore(f.prepared.deadline()), "Observe sampled time before acquiring parent lock");
        require(f.awaitCollect().value().result().errorCode().equals("CHILD_SOURCE_UNAVAILABLE"),
                "Parent lock crossing D created an on-time collection");
        f.assertTimedOutWait();
        require(f.publicWork().adoption().isEmpty(), "Late parent observation was adopted");
        f.settle(); f.faults.dropCollect.set(false); f.awaitReleased();
    }

    private static void settledWork(Fixture f) throws Exception {
        f.startOriginal(); f.faults.dropCollect.set(true); f.prepareCollect();
        f.controls.deliverChild();
        require(f.awaitDelivery().observedAt().isBefore(f.prepared.deadline()), "Expected original on-time delivery");
        f.settle();
        require(f.awaitCollect().value().result().errorCode().equals("CHILD_WORK_NOT_ADOPTED"),
                "On-time delivery overrode explicit settlement");
        require(f.publicWork().adoption().isEmpty(), "Settled work was adopted");
        f.faults.dropCollect.set(false); f.awaitReleased();
    }


    /** Models one regressed clock relation; no database/system clock or committed receipt is edited. */
    private static void clockRegression(Fixture f, boolean exactlyAtDeadline) throws Exception {
        f.startOriginal(); f.prepareCollect();
        Instant injected = exactlyAtDeadline ? f.prepared.deadline() : f.prepared.deadline().plusMillis(1);
        f.faults.forcedObserveTime.set(injected);
        f.controls.deliverChild();
        Observation original = f.awaitDelivery();
        require(original.observedAt().equals(injected) && f.faults.observeClockOverrides.get() == 1,
                "Exactly one original parent-observation clock read must be injected");
        var selected = f.awaitCollect();
        require(selected.value().result().errorCode().equals("CHILD_SOURCE_UNAVAILABLE"),
                "Completed native Wait overrode the original late business observation");
        var inbox = f.only("SELECT * FROM cfa_durable_inbox WHERE tenant=? AND child_run_id=? AND child_wait_kind='COLLECT'",
                f.namespace, UUID.fromString(f.run));
        require(Boolean.TRUE.equals(inbox.value("resolved")) && "COMPLETED".equals(inbox.text("child_wake_resolution")),
                "Regression probe must exercise a genuinely completed native Wait");
        var nativeWait = f.only("SELECT resolution_kind,due_at,resolved_at FROM cf_durable_wait WHERE wait_id=? AND run_id=?",
                UUID.fromString(inbox.text("child_wait_id")), UUID.fromString(f.run));
        require("COMPLETED".equals(nativeWait.text("resolution_kind"))
                && nativeWait.instant("due_at").equals(f.prepared.deadline())
                && nativeWait.instant("resolved_at").isBefore(f.prepared.deadline()),
                "CF did not complete with its unchanged actual pre-deadline clock");
        require(f.faults.blockedCollect.get() == 0 && f.publicWork().adoption().isEmpty(),
                "Controlled observation-clock case altered transport or adopted an ineligible source");
        f.settle(); f.awaitReleased();
    }

    static void migrate(DataSource source) {
        Flyway.configure().dataSource(source).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        for (var migration : List.of(Map.entry("cfa_evidence_schema_history", "classpath:db/longo/durable"),
                Map.entry("cfa_session_schema_history", "classpath:db/longo/session"))) {
            Flyway.configure().dataSource(source).table(migration.getKey()).baselineOnMigrate(true).baselineVersion("0")
                    .locations(migration.getValue()).load().migrate();
        }
    }

    static final class Fixture implements AutoCloseable {
        final DataSource database;
        final ProcessRuntimeMode mode;
        final String domain, namespace;
        final Map<String, Object> restored;
        final ScopeContext scope = new ScopeContext("collect-probe", "fixture-tenant", "fixture-app");
        final ChildCollectProbeFactory.Controls controls = new ChildCollectProbeFactory.Controls();
        final ChildCollectProbeFactory factory = new ChildCollectProbeFactory(controls);
        final Faults faults;
        final ManagedApplications.Prepared parent, target;
        final List<ManagedApplications.Opened> opened = new ArrayList<>();
        PostgresDurableAgentApplication application;
        PostgresManagedRuntime runtime;
        SessionContractSettings settings;
        ParentScopeRef targetParent;
        ChildTargetRef childTarget;
        SessionRef session;
        TurnRef turn;
        CommandRef work;
        String run, childKey;
        byte[] childBody, childReceipt;
        PreparedCollect prepared;

        Fixture(DataSource database, ProcessRuntimeMode mode) throws Exception { this(database, mode, Map.of()); }

        Fixture(DataSource database, ProcessRuntimeMode mode, Map<String, Object> restored) throws Exception {
            this(database, mode, restored, null);
        }

        Fixture(DataSource database, ProcessRuntimeMode mode, Map<String, Object> restored, Path originalBundle)
                throws Exception {
            this.database = database; this.mode = mode; this.faults = new Faults(database); this.restored = restored;
            domain = restored.isEmpty() ? "collect-" + UUID.randomUUID() : text(restored, "domain");
            namespace = restored.isEmpty() ? "material-" + UUID.randomUUID() : text(restored, "namespace");
            parent = originalBundle == null
                    ? ManagedApplications.prepareChildren(factory, ChildCollectProbeFactory.definition("parent"))
                    : ManagedApplications.load(factory, originalBundle.resolve("parent"));
            target = originalBundle == null
                    ? ManagedApplications.prepare(factory, ChildCollectProbeFactory.definition("target"))
                    : ManagedApplications.load(factory, originalBundle.resolve("target"));
            if (!restored.isEmpty()) {
                require(mode.name().equals(restored.get("runtimeMode")), "Original runtime mode changed");
                require(parent.releaseRef().equals(restored.get("parentRelease"))
                        && target.releaseRef().equals(restored.get("targetRelease")), "Original measured runtime JARs changed");
                targetParent = ParentScopeRef.of(text(restored, "targetParent"));
                session = SessionRef.of(text(restored, "sessionScope"), text(restored, "sessionId"));
                turn = TurnRef.of(session, text(restored, "turnId")); work = CommandRef.of(session.scope(), text(restored, "workId"));
                run = text(restored, "run"); childKey = text(restored, "childKey");
                childBody = Base64.getDecoder().decode(text(restored, "childBody"));
                childReceipt = Base64.getDecoder().decode(text(restored, "childReceipt"));
                if (restored.containsKey("inputFrameRef"))
                    prepared = new PreparedCollect(1, run, text(restored, "inputFrameRef"), text(restored, "toolEffectId"),
                            text(restored, "requestRef"), Instant.parse(text(restored, "deadline")));
                controls.parentCalls.set(1); controls.childCalls.set(1); controls.firstChildCalls.set(1);
                if (Boolean.TRUE.equals(restored.get("multiple"))) {
                    controls.multiple = true;
                    if (!Boolean.TRUE.equals(restored.get("dispatchCrash"))) {
                        controls.childCalls.set(2); controls.secondChildCalls.set(1);
                    }
                } else faults.dropCollect.set(true);
            }
            open();
            if (!restored.isEmpty()) require(childTarget.bindingRef().equals(restored.get("targetBinding")), "Original target binding changed");
        }

        void open() throws Exception {
            ManagedApplicationFactory.Credentials credentials = reference -> "fixture-no-external-secret";
            opened.add(ManagedApplications.open(parent, factory, credentials, scope));
            opened.add(ManagedApplications.open(target, factory, credentials, scope));
            EffectiveProfile base = profile(domain);
            EffectiveProfile targetProfile = EffectiveProfile.withTurnPublication(
                    EffectiveProfile.withSessionUpdates(base, 4));
            EffectiveProfile parentProfile = EffectiveProfile.withManagedChildSessions(targetProfile, 2, 4);
            var creation = CreateSessionRequest.of(Optional.of(target.releaseRef()), Optional.empty(), Optional.empty());
            var registration = targetParent == null
                    ? new PostgresChildTargetRegistration("child", targetProfile, OWNER_AUTHORITY, creation, RunLimits.defaults())
                    : new PostgresChildTargetRegistration("child", targetProfile, OWNER_AUTHORITY, targetParent, creation, RunLimits.defaults());
            var assembly = RegisteredManagedExecutionHost.createWithChildren(
                    opened.stream().map(ManagedApplications.Opened::publication).toList(), List.of(registration),
                    (actor, owner, action) -> ACTOR.equals(actor) && OWNER.equals(owner));
            runtime = assembly.runtime();
            var key = new MaterialEnvelope.KeyMaterial("fixture-material", "k1", new SecretKeySpec(TEST_KEY, "AES"));
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(namespace, scope),
                    key, MaterialEnvelope.KeyRing.of(key));
            var grants = new HashSet<EffectDisclosure.OwnerReadGrant>();
            opened.forEach(value -> grants.addAll(value.ownerReadGrants()));
            settings = new SessionContractSettings(parentProfile, parent.releaseRef(), namespace, 2, 32, 32, assembly.catalog(),
                    (actor, owner, action) -> ACTOR.equals(actor) && OWNER.equals(owner),
                    InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection),
                    EffectDisclosure.ownerAuthorizedReads(grants), runtime);
            String artifact = OrderedRuntimeArtifacts.capture().artifact(ManagedServiceMain.class).content().digest().substring(7);
            application = new PostgresDurableAgentApplication(faults.source(), domain, TEST_KEY, assembly.catalog(), artifact,
                    new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                    builder -> builder.runtimeMode(mode).stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "probe"))
                            .worker(new DurableProcessEngineConfig.Worker(true, "worker-" + UUID.randomUUID(),
                                    Duration.ofSeconds(3), Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 2, 8, 2)),
                    settings, runtime);
            var resolved = registration.resolve(application);
            childTarget = resolved.ref();
            targetParent = ParentScopeRef.of(JSON.readTree(resolved.descriptorBytes()).get("parentScope").stringValue());
            application.start();
        }

        void startOriginal() throws Exception {
            var authority = application.sessionAuthority();
            String creationScope = authority.creationScope(OWNER_AUTHORITY).scope();
            var created = authority.command(OWNER_AUTHORITY, "create-" + UUID.randomUUID(), raw(Map.of()),
                    new CommandReadContext.Create(creationScope, ACTOR, Optional.empty()));
            session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
            var submitted = authority.command(OWNER_AUTHORITY, "submit-" + UUID.randomUUID(),
                    raw(Map.of("input", Map.of("content", List.of(Map.of("type", "text", "text", "ORIGINAL_PARENT"))),
                            "deadline", WireScalars.microInstant(databaseNow().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS)))),
                    new CommandReadContext.Submit(session, ACTOR, Optional.empty()));
            turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
            run = controls.parentEntered.get(30, TimeUnit.SECONDS);
            // The original deadline includes child startup, collect preparation and the observation commit.
            // Leave setup time on hosted runners while keeping the single-child deadline inside the 30s observe barrier.
            Instant deadline = databaseNow().plusSeconds(controls.multiple ? 120 : 25).truncatedTo(ChronoUnit.MILLIS);
            var request = new ChildSubmitRequest(new ChildDestination.NewSession(childTarget),
                    SubmitRequest.of(List.of(MessageContent.text("ORIGINAL_CHILD")), Optional.empty(), Optional.empty(),
                            OptionalLong.empty(), Optional.of(deadline)));
            var intent = new CommandIntentInput.SubmitChild(turn, ACTOR, request, Optional.empty());
            childBody = CommandIntentCodec.encodeRequest(intent).bytes();
            childKey = "child-" + UUID.randomUUID();
            var accepted = authority.command(OWNER_AUTHORITY, childKey, StrictJsonReader.read(childBody, 1_048_576),
                    new CommandReadContext.SubmitChild(turn, ACTOR, Optional.empty()));
            work = accepted.commandRef(); childReceipt = CommandReceiptCodec.encode(accepted).bytes();
            require(((CommandReceipt.ChildWorkAccepted) accepted.result()).goalRevision() == 1, "Original goal changed");
            controls.childEntered.get(20, TimeUnit.SECONDS);
        }

        void prepareCollect() throws Exception {
            controls.collect(work, 1);
            await(() -> !rows("SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-prepare'",
                    namespace, run).isEmpty(), "original collect preparation");
            var row = only("SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-prepare'", namespace, run);
            prepared = document(row.text("result_digest"), CollectChoice.class).prepared();
            require(prepared != null && prepared.runId().equals(run), "Original collect preparation missing");
            await(() -> !rows("SELECT event_id FROM cfa_durable_inbox WHERE tenant=? AND child_run_id=? AND child_wait_kind='COLLECT'",
                    namespace, UUID.fromString(run)).isEmpty(), "actual native collect Wait notification");
            require(databaseNow().isBefore(prepared.deadline()), "Fixture setup exhausted original work deadline");
        }

        PostgresSessionAuthority.Row workRow() {
            return only("SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=?", domain, work.commandId());
        }
        Observation awaitDelivery() throws Exception {
            await(() -> workRow().text("delivery_ref") != null, "original production DELIVERED transaction");
            return observation();
        }
        Observation observation() {
            var workRow = workRow();
            var receipt = only("SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='pg-child-observe'",
                    namespace, run, workRow.text("delivery_effect_id"));
            require(receipt.text("request_digest").equals(workRow.text("request_ref")), "Observe receipt belongs to another work");
            return document(receipt.text("result_digest"), Observation.class);
        }
        PostgresChildController.CollectedValue awaitCollect() throws Exception {
            await(() -> !rows("SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='pg-child-collect'",
                    namespace, run).isEmpty(), "original production collect receipt");
            return collect();
        }
        PostgresSessionAuthority.Row collectRow() {
            return only("SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='pg-child-collect'", namespace, run);
        }
        PostgresChildController.CollectedValue collect() { return document(collectRow().text("result_digest"), PostgresChildController.CollectedValue.class); }
        ChildWorkResponse publicWork() { return application.sessionAuthority().childWork(OWNER_AUTHORITY, session, work); }

        void assertTimedOutWait() {
            var inbox = only("SELECT * FROM cfa_durable_inbox WHERE tenant=? AND child_run_id=? AND child_wait_kind='COLLECT'",
                    namespace, UUID.fromString(run));
            require(Boolean.TRUE.equals(inbox.value("resolved")) && "TIMED_OUT".equals(inbox.text("child_wake_resolution")),
                    "Actual native Wait did not remain TIMED_OUT");
            require(inbox.text("child_wait_request_id").equals(prepared.toolEffectId()), "Wait occurrence identity changed");
            var nativeWait = only("SELECT resolution_kind,due_at,resolved_at FROM cf_durable_wait WHERE wait_id=? AND run_id=?",
                    UUID.fromString(inbox.text("child_wait_id")), UUID.fromString(run));
            require("TIMED_OUT".equals(nativeWait.text("resolution_kind"))
                    && nativeWait.instant("due_at").equals(prepared.deadline())
                    && !nativeWait.instant("resolved_at").isBefore(prepared.deadline()),
                    "Original native CF Wait time or terminal resolution changed");
        }

        void settle() {
            var original = publicWork();
            var parentTurn = only("SELECT child_work_revision FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                    domain, session.sessionId(), turn.turnId());
            var request = new ChildSettlementRequest(parentTurn.number("child_work_revision"), List.of(
                    new ChildSettlementRequest.Item(work, original.delivery().map(ChildWorkResponse.Delivery::deliveryRef),
                            ChildSettlementRequest.Disposition.NOT_ADOPTED, "SOURCE_NOT_ADOPTED")));
            var intent = new CommandIntentInput.SettleChildWork(turn, ACTOR, request, Optional.empty());
            application.sessionAuthority().command(OWNER_AUTHORITY, "settle-" + UUID.randomUUID(),
                    StrictJsonReader.read(CommandIntentCodec.encodeRequest(intent).bytes(), 1_048_576),
                    new CommandReadContext.SettleChildWork(turn, ACTOR, Optional.empty()));
        }
        void awaitReleased() throws Exception {
            await(() -> only("SELECT released_at FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",
                    domain, UUID.fromString(run)).value("released_at") != null, "original parent release barrier");
        }
        void replayOriginalChildCommand() {
            var receipt = application.sessionAuthority().command(OWNER_AUTHORITY, childKey, StrictJsonReader.read(childBody, 1_048_576),
                    new CommandReadContext.SubmitChild(turn, ACTOR, Optional.empty()));
            require(Arrays.equals(CommandReceiptCodec.encode(receipt).bytes(), childReceipt), "Original child command receipt changed");
        }
        void assertEmptyStoragePair() throws Exception {
            require(workRow().text("delivery_ref") == null && workRow().text("delivery_effect_id") == null, "Unexpected early delivery");
            rejectedUpdate("UPDATE cfa_durable_child_work SET delivery_effect_id=? WHERE scope_id=? AND work_command_id=?", "unpaired-effect");
            rejectedUpdate("UPDATE cfa_durable_child_work SET delivery_ref=? WHERE scope_id=? AND work_command_id=?", "a".repeat(64));
        }
        void assertWrittenStoragePair() throws Exception {
            var original = workRow();
            require(original.text("delivery_ref") != null && original.text("delivery_effect_id") != null, "Missing atomic delivery pair");
            rejectedUpdate("UPDATE cfa_durable_child_work SET delivery_effect_id=? WHERE scope_id=? AND work_command_id=?", "different-effect");
            rejectedUpdate("UPDATE cfa_durable_child_work SET delivery_ref=? WHERE scope_id=? AND work_command_id=?", "b".repeat(64));
            rejectedUpdate("UPDATE cfa_durable_child_work SET delivery_effect_id=? WHERE scope_id=? AND work_command_id=?", null);
            require(workRow().text("delivery_effect_id").equals(original.text("delivery_effect_id")), "Failed mutation changed original link");
        }
        void rejectedUpdate(String sql, String value) throws Exception {
            try (var c = database.getConnection()) {
                c.setAutoCommit(false);
                try (var q = c.prepareStatement(sql)) {
                    q.setString(1, value); q.setString(2, domain); q.setString(3, work.commandId());
                    try { q.executeUpdate(); throw new AssertionError("Invalid delivery-link mutation was accepted"); }
                    catch (SQLException expected) {
                        require(expected.getSQLState() != null && (expected.getSQLState().startsWith("23")
                                || expected.getSQLState().equals("P0001")), "Storage mutation failed for an unrelated reason");
                    }
                } finally { c.rollback(); }
            }
        }

        /** Integrity fault only: delete the exact receipt inside a transaction that is always rolled back. */
        void assertMissingReceiptFailsClosed() throws Exception {
            Field field = PostgresManagedRuntime.class.getDeclaredField("childRuntime"); field.setAccessible(true);
            var controller = (PostgresChildController) field.get(runtime);
            Method method = PostgresChildController.class.getDeclaredMethod("deliveryObservation", EvidenceDocuments.class,
                    PostgresContextEvidence.class, PostgresChildController.CollectRequest.class, PostgresSessionAuthority.Row.class);
            method.setAccessible(true);
            try (var c = database.getConnection()) {
                c.setAutoCommit(false);
                try {
                    var evidence = new PostgresContextEvidence(c, settings, session.scope(), "TURN", turn.turnId());
                    var docs = new EvidenceDocuments(evidence);
                    var request = docs.read(prepared.requestRef(), PostgresChildController.CollectRequest.class);
                    var actual = PostgresChildController.rows(c,
                            "SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=?", domain, work.commandId()).get(0);
                    try (var q = c.prepareStatement("DELETE FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='pg-child-observe'")) {
                        q.setString(1, namespace); q.setString(2, run); q.setString(3, actual.text("delivery_effect_id"));
                        require(q.executeUpdate() == 1, "Exact original receipt missing before injection");
                    }
                    try {
                        method.invoke(controller, docs, evidence, request, actual);
                        throw new AssertionError("Missing original observe receipt was accepted");
                    } catch (InvocationTargetException expected) {
                        require(expected.getCause() instanceof SessionAuthorityException failure
                                && failure.reason() == SessionAuthorityException.Reason.INTEGRITY_FAILURE,
                                "Missing receipt did not fail closed as an integrity failure");
                    }
                } finally { c.rollback(); }
            }
        }

        <T> T document(String ref, Class<T> type) {
            try (var c = database.getConnection()) {
                c.setAutoCommit(false);
                try {
                    T value = new EvidenceDocuments(new PostgresContextEvidence(c, settings, session.scope(), "TURN", turn.turnId())).read(ref, type);
                    c.commit(); return value;
                } catch (RuntimeException failure) { c.rollback(); throw failure; }
            } catch (SQLException failure) { throw new IllegalStateException("Original evidence read failed", failure); }
        }
        List<PostgresSessionAuthority.Row> rows(String sql, Object... args) {
            try (var c = database.getConnection()) { return PostgresChildController.rows(c, sql, args); }
            catch (SQLException failure) { throw new IllegalStateException("Probe SQL read failed", failure); }
        }
        PostgresSessionAuthority.Row only(String sql, Object... args) {
            var found = rows(sql, args); require(found.size() == 1, "Expected one exact original SQL row"); return found.get(0);
        }
        Instant databaseNow() {
            return only("SELECT clock_timestamp() AS observed_at").instant("observed_at");
        }

        void purgeConsumedWaits() throws Exception {
            long original = only("SELECT count(*) AS count FROM cf_durable_wait WHERE run_id=?", UUID.fromString(run)).number("count");
            require(original > 0, "No original native Wait occurrences were available for legal retention");
            var store = new com.alibaba.compileflow.durable.postgres.PostgresDurableStore(database);
            for (int attempt = 0; attempt < 100; attempt++) {
                // The production maintenance transaction enforces consumption and settled-Outbox eligibility.
                // Never alter consumed_at, consumer acknowledgements, triggers, or a protocol setting.
                store.purgeConsumedOccurrences(Duration.ZERO, 100);
                if (only("SELECT count(*) AS count FROM cf_durable_wait WHERE run_id=?", UUID.fromString(run)).number("count") == 0) return;
                Thread.sleep(50);
            }
            throw new AssertionError("Original Waits did not become eligible for production consumed-occurrence retention");
        }
        void stop() throws Exception {
            if (application != null) { application.close(); application = null; }
            for (int i = opened.size() - 1; i >= 0; i--) opened.get(i).close();
            opened.clear();
        }
        @Override public void close() throws Exception { faults.releaseObserve(); faults.dropCollect.set(false); controls.release(); stop(); }
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String domain) throws Exception {
        Map<String, Object> value;
        try (var input = ManagedApplications.class.getResourceAsStream("/managed-read/read-profile.value.json")) {
            require(input != null, "Production preview template absent");
            value = JSON.readValue(input.readAllBytes(), Map.class);
        }
        var declaration = InternalMaterialCodec.encode(Map.of("schema", "example.collect-probe-profile/1",
                "productionQualification", "NOT_EVALUATED", "executionScope", domain,
                "template", InternalMaterialCodec.encode(value, 65536).digest()), 65536);
        var execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", domain); execution.put("qualificationRef", declaration.digest());
        var canonical = InternalMaterialCodec.encode(value, 65536);
        return ProfileReaderV1.readEffective(InternalMaterialCodec.encode(
                Map.of("value", value, "digest", canonical.digest()), 65536).bytes(), 65536);
    }

    static final class Faults {
        final DataSource database, proxy;
        final AtomicBoolean dropCollect = new AtomicBoolean(), loseObserveAck = new AtomicBoolean(), holdObserve = new AtomicBoolean(),
                observeLockArmed = new AtomicBoolean();
        final AtomicInteger blockedCollect = new AtomicInteger(), lostObserveAcks = new AtomicInteger(),
                observeBackendPid = new AtomicInteger();
        final AtomicReference<Instant> forcedObserveTime = new AtomicReference<>();
        final AtomicInteger observeClockOverrides = new AtomicInteger();
        final CountDownLatch observeEntered = new CountDownLatch(1), observeReleased = new CountDownLatch(1),
                observeLockAttempt = new CountDownLatch(1);
        Faults(DataSource database) {
            this.database = database;
            proxy = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                    (ignored, method, args) -> {
                        if (method.getName().equals("getConnection")) {
                            if (dropCollect.get() && calledFrom("PostgresDurableAgentApplication", "completeChildCollect")) {
                                blockedCollect.incrementAndGet();
                                throw new SQLException("Injected collect-notification transport unavailable", "08006");
                            }
                            if (holdObserve.get() && calledFrom("PostgresChildController", "dispatch")
                                    && !calledFrom("PostgresChildController", "foreground")
                                    && !calledFrom("PostgresManagedRuntime", "beforeNewExternalInvocation")) {
                                observeEntered.countDown();
                                if (!observeReleased.await(30, TimeUnit.SECONDS)) throw new SQLException("Observe barrier expired");
                            }
                        }
                        Object result = invoke(database, method, args);
                        return result instanceof Connection connection ? connection(connection) : result;
                    });
        }
        DataSource source() { return proxy; }
        void releaseObserve() { holdObserve.set(false); observeReleased.countDown(); }
        Connection connection(Connection delegate) {
            var observed = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                    (ignored, method, args) -> {
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("commit") && observed.getAndSet(false)
                                && loseObserveAck.get() && lostObserveAcks.compareAndSet(0, 1))
                            throw new SQLException("Injected committed original observe ACK loss", "08006");
                        if (method.getName().equals("rollback")) observed.set(false);
                        if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement statement)
                            return statement(statement, args[0].toString(), observed);
                        if (method.getName().equals("createStatement") && result instanceof Statement statement)
                            return clockStatement(statement);
                        return result;
                    });
        }
        PreparedStatement statement(PreparedStatement delegate, String sql, AtomicBoolean observed) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] { PreparedStatement.class }, (ignored, method, args) -> {
                        if (observeLockArmed.get() && method.getName().equals("executeQuery") && sql.contains("cfa_durable_session_head")
                                && sql.contains("FOR NO KEY UPDATE") && calledFrom("PostgresChildController", "observe")) {
                            observeBackendPid.compareAndSet(0, delegate.getConnection().unwrap(org.postgresql.PGConnection.class).getBackendPID());
                            observeLockAttempt.countDown();
                            if (!observeReleased.await(30, TimeUnit.SECONDS)) throw new SQLException("Observe lock barrier expired");
                        }
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("executeUpdate") && sql.startsWith("UPDATE cfa_durable_child_work SET delivery_ref=")
                                && result instanceof Integer count && count == 1) observed.set(true);
                        return result;
                    });
        }

        Statement clockStatement(Statement delegate) {
            return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] { Statement.class },
                    (ignored, method, args) -> {
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("executeQuery") && args != null
                                && "SELECT clock_timestamp()".equals(args[0]) && result instanceof ResultSet rows
                                && directObserveClock()) {
                            Instant replacement = forcedObserveTime.getAndSet(null);
                            if (replacement != null) return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                                    new Class<?>[] { ResultSet.class }, (cursor, read, columns) -> {
                                        Object actual = invoke(rows, read, columns);
                                        if (read.getName().equals("getTimestamp") && Integer.valueOf(1).equals(columns[0])) {
                                            observeClockOverrides.incrementAndGet();
                                            return Timestamp.from(replacement);
                                        }
                                        return actual;
                                    });
                        }
                        return result;
                    });
        }
        static boolean directObserveClock() {
            return StackWalker.getInstance().walk(frames -> frames.dropWhile(frame ->
                    !frame.getClassName().equals(PostgresSessionAuthority.class.getName()) || !frame.getMethodName().equals("now"))
                    .skip(1).findFirst().map(frame -> frame.getClassName().equals(PostgresChildController.class.getName())
                            && frame.getMethodName().equals("observe")).orElse(false));
        }
        static boolean calledFrom(String className, String methodName) {
            return StackWalker.getInstance().walk(frames -> frames.anyMatch(
                    frame -> frame.getClassName().endsWith("." + className) && frame.getMethodName().equals(methodName)));
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
    static io.github.ohyusu.longo.protocol.json.RawJsonDocument raw(Map<String, ?> value) {
        return StrictJsonReader.read(InternalMaterialCodec.encode(value, 1_048_576).bytes(), 1_048_576);
    }
    static void await(Callable<Boolean> condition, String description) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (!condition.call()) {
            if (System.nanoTime() >= end) throw new AssertionError("Timed out: " + description);
            Thread.sleep(20);
        }
    }
    private static String text(Map<String, Object> source, String field) {
        Object value = source.get(field); require(value instanceof String && !((String) value).isBlank(), "Checkpoint text missing: " + field); return (String) value;
    }
    static void require(boolean condition, String description) { if (!condition) throw new AssertionError(description); }
}
