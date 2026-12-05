package io.github.ohyusu.longo.durable.conformance;

import static io.github.ohyusu.longo.durable.conformance.DurableAgentFaultFixture.await;
import static io.github.ohyusu.longo.durable.conformance.DurableAgentFaultFixture.completed;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.conformance.DurableAgentFaultFixture.Cut;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import com.alibaba.compileflow.durable.api.command.EffectResolutionDecision;
import com.alibaba.compileflow.durable.api.command.ResolveEffectCommand;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL evidence + CF authority + independent HTTP writes, including fresh-JVM recovery.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class DurableAgentEvidenceFaultConformanceTest {
    private static DurablePostgresFixture.IsolatedDatabase template;
    private DurablePostgresFixture.IsolatedDatabase isolated;
    private HikariDataSource database;
    private boolean testFailed;

    @RegisterExtension
    final TestExecutionExceptionHandler retainFailedCase = (context, failure) -> {
        testFailed = true;
        throw failure;
    };
    private DurableAgentFaultFixture fixture;
    private final Map<String, Object> crashEvidence = new LinkedHashMap<>();
    private Crashed crashed;
    @TempDir
    Path temporary;

    @BeforeAll
    static void prepareSchema() throws Exception {
        template = DurablePostgresFixture.isolatedFaultDatabase();
    }

    @AfterAll
    static void closeTemplate() throws Exception {
        if (template != null) template.close();
    }

    @BeforeEach
    void setup() throws Exception {
        isolated = template.fork();
        try {
            database = DurablePostgresFixture.faultConnections(isolated.database());
            fixture = new DurableAgentFaultFixture(database);
        } catch (Exception | Error failure) {
            if (database != null) database.close();
            try { isolated.close(); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            isolated = null;
            throw failure;
        }
    }

    @AfterEach
    void cleanup(TestInfo test) throws Exception {
        if (fixture == null) return;
        Throwable failure = null;
        try {
            fixture.close();
        } catch (RuntimeException | Error cleanup) {
            failure = cleanup;
        }
        try {
            retainEvidence(test);
        } catch (Exception | Error retention) {
            if (failure == null) failure = retention;
            else if (failure != retention) failure.addSuppressed(retention);
        }
        // Only discard our generated database after all its workers have closed
        // and evidence collection has completed. A failed teardown retains it.
        if (failure == null) {
            database.close();
            // Keep a failed case's exact database for root-cause analysis, not only teardown failures.
            if (!testFailed) isolated.close();
        }
        if (failure instanceof Exception exception) throw exception;
        if (failure instanceof Error error) throw error;
    }

    private void retainEvidence(TestInfo test) throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination == null || destination.isBlank()) return;
        Path output = Files.createDirectory(Files.createDirectories(Path.of(destination))
                .resolve("evidence-fault-" + fixture.tenant));
        // Copy only files created by this test, never source trees or ambient configuration.
        for (String name : List.of("cut.marker", "child.log")) {
            Path file = temporary.resolve(name);
            if (Files.isRegularFile(file)) Files.copy(file, output.resolve(name));
        }
        var oracle = new LinkedHashMap<String, Object>();
        oracle.put("scope", "INTEGRATION_TEST_ONLY");
        oracle.put("testMethod", test.getTestMethod().orElseThrow().getName());
        oracle.put("testInvocation", test.getDisplayName());
        oracle.put("parentPid", ProcessHandle.current().pid());
        oracle.put("tenant", fixture.tenant);
        oracle.put("database", isolated.name());
        oracle.put("testFailed", testFailed);
        // Independent case database: capture the exact statuses, not arbitrary material bytes.
        oracle.put("runs", retainedRows("SELECT run_id::text,status,control_state,retry_code,failure_code, "
                + "created_at::text,updated_at::text FROM cf_durable_run ORDER BY run_id"));
        oracle.put("effects", retainedRows("SELECT run_id::text,effect_id::text,element_id,status,running_operation, "
                + "dispatch_attempts,reconcile_attempts,readiness_code,review_reason,created_at::text, "
                + "completed_at::text FROM cf_durable_effect ORDER BY run_id,occurrence_sequence"));
        oracle.put("receipts", retainedRows("SELECT run_id,effect_id,operation,request_digest,result_digest "
                + "FROM cfa_durable_receipt ORDER BY run_id,effect_id,operation"));
        oracle.put("faults", retainedRows("SELECT run_id::text,sequence,fact_type, "
                + "CASE WHEN fact_envelope IS NULL THEN NULL ELSE encode(fact_envelope,'hex') END AS envelope_hex "
                + "FROM cf_durable_journal WHERE fact_type LIKE '%UNKNOWN%' OR fact_type LIKE '%FAULT%' "
                + "OR fact_type LIKE '%REVIEW%' ORDER BY run_id,sequence"));
        oracle.put("httpDispatches", fixture.dispatches.get());
        oracle.put("httpQueries", fixture.queries.get());
        oracle.put("httpModelRequests", fixture.models.get());
        oracle.put("businessRows", fixture.businessCount());
        var businessReceipts = new java.util.ArrayList<Map<String, String>>();
        try (var connection = database.getConnection(); var query = connection.prepareStatement(
                "SELECT effect_id,request_digest,result FROM cfa_test_tool_receipt WHERE service_id=? ORDER BY effect_id")) {
            connection.setReadOnly(true);
            query.setString(1, fixture.tenant);
            try (var rows = query.executeQuery()) {
                while (rows.next()) businessReceipts.add(Map.of("effectId", rows.getString(1),
                        "requestDigest", rows.getString(2), "resultSha256",
                        EvidenceDigests.sha256(rows.getString(3).getBytes(StandardCharsets.UTF_8))));
            }
        }
        oracle.put("businessReceipts", businessReceipts);
        oracle.put("crash", crashEvidence);
        if (crashed != null) {
            oracle.put("rawReceipt", receipt(crashed, "tool").orElse(null));
            oracle.put("resultReceipt", receipt(crashed, "tool:result").orElse(null));
            oracle.put("cfEffectStatus", fixture.scalar(
                    "SELECT status FROM cf_durable_effect WHERE effect_id=?", crashed.effect()));
            byte[] result = (byte[]) fixture.scalar(
                    "SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?", crashed.effect());
            oracle.put("cfResultSha256", result == null ? null : EvidenceDigests.sha256(result));
        }
        Files.write(output.resolve("oracle.json"), JsonMapper.builder().build().writeValueAsBytes(oracle));
    }

    private List<Map<String, Object>> retainedRows(String sql) throws Exception {
        var result = new java.util.ArrayList<Map<String, Object>>();
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            connection.setReadOnly(true);
            try (var rows = statement.executeQuery(sql)) {
                var columns = rows.getMetaData();
                while (rows.next()) {
                    var row = new LinkedHashMap<String, Object>();
                    for (int i = 1; i <= columns.getColumnCount(); i++) {
                        row.put(columns.getColumnLabel(i), rows.getObject(i));
                    }
                    result.add(row);
                }
            }
        }
        return result;
    }

    @ParameterizedTest(name = "backend={0}")
    @EnumSource(ProcessRuntimeMode.class)
    void externalSuccessBeforeRawReceiptSurvivesSigkillByQuery(ProcessRuntimeMode mode) throws Exception {
        Crashed cut = crash(Cut.BEFORE_RAW, mode);
        assertThat(receipt(cut, "tool")).isEmpty();
        assertThat(receipt(cut, "tool:result")).isEmpty();
        // Content may be orphaned before publication.
        assertThat(fixture.evidence().get(cut.digest())).isNotEmpty();
        var restarted = fixture.host(mode);
        restarted.start();
        completed(restarted, cut.run());
        fixture.assertSingleWrite(cut.run());
        assertThat(fixture.queries).hasValue(1);
        assertOldOwnerRejected(cut);
    }

    @ParameterizedTest(name = "backend={0}")
    @EnumSource(ProcessRuntimeMode.class)
    void rawReceiptBeforeResultSurvivesSigkillWithFrozenObservation(ProcessRuntimeMode mode) throws Exception {
        Crashed cut = crash(Cut.AFTER_RAW, mode);
        assertThat(receipt(cut, "tool")).contains(cut.digest());
        assertThat(receipt(cut, "tool:result")).isEmpty();
        var original =
                new EvidenceDocuments(fixture.evidence())
            .read(cut.digest(), DurableAgentProcessActions.Observation.class);
        var restarted = fixture.host(mode);
        restarted.start();
        completed(restarted, cut.run());
        fixture.assertSingleWrite(cut.run());
        assertThat(fixture.queries).hasValue(0);
        var persisted =
                new EvidenceDocuments(fixture.evidence())
            .read(cut.digest(), DurableAgentProcessActions.Observation.class);
        assertThat(persisted).isEqualTo(original);
        // Re-reduce the same persisted raw observation after the business deadline. confirm()
        // compares against the real immutable result, so a changed time/result is a conflict.
        DurableEvidenceStore rawOnly = hideToolResult(fixture.evidence());
        var actions = actions(rawOnly, Clock.fixed(original.observedAt().plusSeconds(3600), ZoneOffset.UTC));
        var replay = actions.reconcileTool(input(cut), cut.effect().toString());
        assertThat(replay)
            .isInstanceOfSatisfying(EffectReconcileOutcome.ConfirmedResult.class, confirmed -> assertThat(confirmed.value())
                .isEqualTo(result(cut)));
        assertThat(fixture.dispatches).hasValue(1);
        assertOldOwnerRejected(cut);
    }

    @ParameterizedTest(name = "backend={0}")
    @EnumSource(ProcessRuntimeMode.class)
    void resultReceiptBeforeCfCompletionSurvivesSigkill(ProcessRuntimeMode mode) throws Exception {
        Crashed cut = crash(Cut.AFTER_RESULT, mode);
        assertThat(receipt(cut, "tool:result")).contains(cut.digest());
        byte[] original = fixture.evidence().get(cut.digest());
        DurableAgentContinuation saved = result(cut);
        assertThat(fixture.scalar("SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?", cut.effect())).isNull();
        var restarted = fixture.host(mode);
        restarted.start();
        completed(restarted, cut.run());
        assertThat(result(cut)).isEqualTo(saved);
        assertThat(fixture.evidence().get(cut.digest())).isEqualTo(original);
        fixture.assertSingleWrite(cut.run());
        assertThat(fixture.queries).hasValue(0);
        assertOldOwnerRejected(cut);
    }

    static Stream<Arguments> receiptAcks() {
        return Stream
            .of(ProcessRuntimeMode.values())
            .flatMap(mode -> Stream
                .of("tool", "tool:result")
                .map(operation -> Arguments.of(mode, operation)));
    }

    @ParameterizedTest(name = "backend={0}, operation={1}")
    @MethodSource("receiptAcks")
    void committedRawAndResultReceiptAckLossUsesPostgresAuthority(ProcessRuntimeMode mode, String operation)
            throws Exception {
        var fault = DurableJdbcFaults.afterReceiptCommit(isolated.database(), operation);
        var evidence = new PostgresDurableEvidenceStore(fault.dataSource(), fixture.tenant, 5);
        var host = fixture.host(mode, evidence, new PostgresDurableStore(database), null, false);
        RunId run = fixture.start(host);
        completed(host, run);
        assertThat(fault.injections()).isOne();
        assertThat(fixture.number("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation=?",
                fixture.tenant, run.value(), operation))
            .isOne();
        fixture.assertSingleWrite(run);
        assertThat(fixture.queries).hasValue(0);
    }

    @ParameterizedTest(name = "backend={0}")
    @EnumSource(ProcessRuntimeMode.class)
    void cfCommitAckLossPreservesOriginalBytesAndRejectsOldToken(ProcessRuntimeMode mode) throws Exception {
        var fault = new DurableAgentFaultFixture.CompletionAck(isolated.database());
        var host = fixture.host(mode, fixture.evidence(), fault.store(), null, false);
        RunId run = fixture.start(host);
        completed(host, run);
        assertThat(fault.injections).hasValue(1);
        assertThat(fault.envelopes).hasSize(2);
        assertThat(fault.envelopes.get(1)).isSameAs(fault.envelopes.get(0));
        byte[] saved = (byte[]) fixture.scalar("SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?",
                fixture.toolEffect(run));
        assertThat(saved).isEqualTo(fault.envelopes.get(0).bytes());
        var store = new PostgresDurableStore(database);
        assertThat(store.recordEffectResult(fault.claim, new DurableStore.Envelope(new byte[] {1})))
            .isEqualTo(DurableStore.EffectResultReceipt.CONFLICT);
        assertThat(store.beginEffectInvocation(fault.lease)).isFalse();
        assertThat(store.markEffectUnknown(fault.lease, Duration.ZERO, "late worker")).isFalse();
        assertThat(fixture.scalar("SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?",
                fixture.toolEffect(run)))
            .isEqualTo(saved);
        fixture.assertSingleWrite(run);
    }

    static Stream<Arguments> unavailableEvidence() {
        return Stream
            .of(ProcessRuntimeMode.values())
            .flatMap(mode -> Stream
                .of(Cut.AFTER_RAW, Cut.AFTER_RESULT)
                .flatMap(cut -> Stream
                    .of(false, true)
                    .map(missing -> Arguments.of(mode, cut, missing))));
    }

    @ParameterizedTest(name = "backend={0}, cut={1}, missing={2}")
    @MethodSource("unavailableEvidence")
    void missingOrCorruptReceiptContentNeverMeansNotExecuted(ProcessRuntimeMode mode, Cut cutPoint, boolean missing)
            throws Exception {
        Crashed cut = crash(cutPoint, mode);
        String damaged = missing ? childBlock(cut) : cut.digest();
        byte[] original = fixture.evidence().get(damaged);
        if (missing) {
            fixture.update("DELETE FROM cfa_durable_content WHERE tenant=? AND digest=?", fixture.tenant, damaged);
        } else {
            fixture.update("UPDATE cfa_durable_content SET content=? WHERE tenant=? AND digest=?",
                    "corrupt".getBytes(StandardCharsets.UTF_8), fixture.tenant, damaged);
        }
        assertThatThrownBy(() -> actions(fixture.evidence(), Clock.systemUTC())
            .reconcileTool(input(cut), cut.effect().toString()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(missing ? "unavailable" : "digest mismatch");
        var restarted = fixture.host(mode);
        restarted.start();
        // Dispatch also advances review_revision; only the persisted recovery gate stops automatic work.
        await(() -> Boolean.TRUE.equals(fixture.scalar("SELECT status = 'UNKNOWN' AND review_required_at IS NOT NULL "
                        + "FROM cf_durable_effect WHERE effect_id=?", cut.effect())),
                "unavailable evidence reaches an explicit recovery gate");
        assertThat(fixture.dispatches).hasValue(1);
        assertThat(fixture.businessCount()).isOne();
        assertThat(fixture.queries).hasValue(0);
        assertThat(fixture.models).hasValue(1);
        assertThat(fixture.scalar("SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?", cut.effect())).isNull();
        // Repair only deliberate test damage; an audited operator closes the uncertain Run.
        fixture.update("INSERT INTO cfa_durable_content(tenant,digest,content,storage_format) VALUES(?,?,?,'PLAINTEXT') "
                + "ON CONFLICT(tenant,digest) DO UPDATE SET content=excluded.content", fixture.tenant, damaged, original);
        long revision = fixture.number("SELECT review_revision FROM cf_durable_effect WHERE effect_id=?", cut.effect());
        restarted
            .operator()
            .resolveEffect(
                    new ResolveEffectCommand(new ProcessRunId(cut.run().value()), cut.effect().toString(), revision,
                            EffectResolutionDecision.FAIL_RUN, Map.of(), new AuditPrincipal("fault-test-operator"),
                            "Evidence damage acknowledged after external ledger review", null));
        await(() -> restarted.agents().result(cut.run()) instanceof DurableAgentResult.ProcessFailed,
                "explicit operator failure settles the test Run");
    }

    @ParameterizedTest(name = "backend={0}, cut={1}, missing={2}")
    @MethodSource("unavailableEvidence")
    void restoredOriginalReceiptContentCanConfirmTheOriginalEffect(ProcessRuntimeMode mode, Cut cutPoint,
            boolean missing) throws Exception {
        Crashed cut = crash(cutPoint, mode);
        String rawDigest = receipt(cut, "tool").orElseThrow();
        byte[] rawBefore = fixture.evidence().get(rawDigest);
        Optional<byte[]> resultBefore = receipt(cut, "tool:result").map(fixture.evidence()::get);
        Optional<DurableAgentContinuation> continuationBefore = receipt(cut, "tool:result")
                .map(digest -> new EvidenceDocuments(fixture.evidence()).read(digest, DurableAgentContinuation.class));
        Object businessRequest = fixture.scalar(
                "SELECT request_digest FROM cfa_test_tool_receipt WHERE service_id=? AND effect_id=?",
                fixture.tenant, cut.effect().toString());
        Object businessResult = fixture.scalar(
                "SELECT result FROM cfa_test_tool_receipt WHERE service_id=? AND effect_id=?",
                fixture.tenant, cut.effect().toString());
        String damaged = missing ? childBlock(cut) : cut.digest();
        byte[] original = fixture.evidence().get(damaged);
        if (missing) {
            fixture.update("DELETE FROM cfa_durable_content WHERE tenant=? AND digest=?", fixture.tenant, damaged);
        } else {
            fixture.update("UPDATE cfa_durable_content SET content=? WHERE tenant=? AND digest=?",
                    "corrupt".getBytes(StandardCharsets.UTF_8), fixture.tenant, damaged);
        }
        assertThatThrownBy(() -> actions(fixture.evidence(), Clock.systemUTC())
                .reconcileTool(input(cut), cut.effect().toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(missing ? "unavailable" : "digest mismatch");
        var restarted = fixture.host(mode);
        restarted.start();
        await(() -> Boolean.TRUE.equals(fixture.scalar("SELECT status = 'UNKNOWN' AND review_required_at IS NOT NULL "
                        + "FROM cf_durable_effect WHERE effect_id=?", cut.effect())),
                "missing original material reaches its explicit recovery gate");
        assertThat(fixture.dispatches).hasValue(1);
        assertThat(fixture.queries).hasValue(0);
        assertThat(fixture.models).hasValue(1);
        assertThat(fixture.scalar("SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?", cut.effect()))
                .isNull();
        // Restore exactly the deliberately damaged content. The original receipt, not a new tool call,
        // supplies the typed continuation accepted by this occurrence's native output codec.
        fixture.update("INSERT INTO cfa_durable_content(tenant,digest,content,storage_format) VALUES(?,?,?,'PLAINTEXT') "
                        + "ON CONFLICT(tenant,digest) DO UPDATE SET content=excluded.content",
                fixture.tenant, damaged, original);
        assertThat(fixture.evidence().get(damaged)).isEqualTo(original);
        var observation = actions(fixture.evidence(), Clock.systemUTC())
                .reconcileTool(input(cut), cut.effect().toString());
        if (!(observation instanceof EffectReconcileOutcome.ConfirmedResult<DurableAgentContinuation> confirmed)) {
            throw new AssertionError("Restored original evidence did not confirm its original continuation");
        }
        DurableAgentContinuation restored = confirmed.value();
        continuationBefore.ifPresent(value -> assertThat(restored).isEqualTo(value));
        assertThat(fixture.dispatches).hasValue(1);
        assertThat(fixture.queries).hasValue(0);
        assertThat(fixture.models).hasValue(1);
        long revision = fixture.number("SELECT review_revision FROM cf_durable_effect WHERE effect_id=?", cut.effect());
        restarted.operator().resolveEffect(new ResolveEffectCommand(
                new ProcessRunId(cut.run().value()), cut.effect().toString(), revision,
                EffectResolutionDecision.CONFIRM_SUCCEEDED, Map.of("continuation", restored),
                new AuditPrincipal("fault-test-operator"), "Original immutable receipt restored and verified",
                "restored-original-" + cut.effect()));
        completed(restarted, cut.run());
        fixture.assertSingleWrite(cut.run());
        assertThat(fixture.toolEffect(cut.run())).isEqualTo(cut.effect());
        assertThat(fixture.queries).hasValue(0);
        assertThat(fixture.evidence().get(rawDigest)).isEqualTo(rawBefore);
        resultBefore.ifPresent(bytes -> assertThat(fixture.evidence()
                .get(receipt(cut, "tool:result").orElseThrow())).isEqualTo(bytes));
        assertThat(result(cut)).isEqualTo(restored);
        assertThat(fixture.scalar("SELECT request_digest FROM cfa_test_tool_receipt WHERE service_id=? AND effect_id=?",
                fixture.tenant, cut.effect().toString())).isEqualTo(businessRequest);
        assertThat(fixture.scalar("SELECT result FROM cfa_test_tool_receipt WHERE service_id=? AND effect_id=?",
                fixture.tenant, cut.effect().toString())).isEqualTo(businessResult);
        assertOldOwnerRejected(cut);
        crashEvidence.put("repairedContentDigest", damaged);
        crashEvidence.put("repairBytesSha256", EvidenceDigests.sha256(original));
        crashEvidence.put("confirmedOriginalEffect", cut.effect().toString());
        crashEvidence.put("confirmedReviewRevision", revision);
        crashEvidence.put("confirmedContinuationFrameRef", restored.frameRef());
    }

    @Test
    void faultInjectorLosesOnlyCommittedReceiptAcknowledgement() {
        var original = fixture.evidence();
        var documents = new EvidenceDocuments(original);
        String request = documents.save(Map.of("request", "original"));
        String result = documents.save(Map.of("result", "original"));
        var fault = DurableJdbcFaults.afterReceiptCommit(isolated.database(), "tool");
        var injected = new PostgresDurableEvidenceStore(fault.dataSource(), fixture.tenant, 5);
        assertThatThrownBy(() -> injected.confirm("run", "effect", "tool", request, result))
            .isInstanceOf(IllegalStateException.class);
        assertThat(fault.injections()).isOne();
        assertThat(original.receipt("run", "effect", "tool", request)).contains(result);
        injected.confirm("run", "effect", "tool", request, result);
        assertThat(fault.injections()).isOne();
        assertThat(fixture.number("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=?", fixture.tenant)).isOne();
    }

    @Test
    void postgresReceiptIdentityRejectsDifferentRequestAndResultDigests() throws Exception {
        var evidence = fixture.evidence();
        var documents = new EvidenceDocuments(evidence);
        String request = documents.save(Map.of("request", "first"));
        String otherRequest = documents.save(Map.of("request", "different"));
        String result = documents.save(Map.of("result", "first"));
        String otherResult = documents.save(Map.of("result", "different"));
        evidence.confirm("run", "effect", "tool", request, result);
        fixture.evidence().confirm("run", "effect", "tool", request, result);
        assertThatThrownBy(() -> fixture.evidence().confirm("run", "effect", "tool", otherRequest, result))
            .hasMessageContaining("different request");
        assertThatThrownBy(() -> fixture.evidence().confirm("run", "effect", "tool", request, otherResult))
            .hasMessageContaining("Conflicting Effect");
        assertThat(fixture.evidence().receipt("run", "effect", "tool", request)).contains(result);
        assertThat(fixture.number("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=?", fixture.tenant)).isOne();
        String externalKey = UUID.randomUUID().toString();
        assertThat(write(externalKey, "first request")).isEqualTo(200);
        assertThat(write(externalKey, "first request")).isEqualTo(200);
        assertThat(write(externalKey, "changed request")).isEqualTo(409);
        assertThat(fixture.dispatches).hasValue(3);
        assertThat(fixture.businessCount()).isOne();
    }

    @ParameterizedTest(name = "backend={0}")
    @EnumSource(ProcessRuntimeMode.class)
    void temporary404RemainsUnknownWithoutRedispatch(ProcessRuntimeMode mode) throws Exception {
        fixture.transientMissing.set(1);
        var host = fixture.host(mode, fixture.evidence(), new PostgresDurableStore(database), null, true);
        RunId run = fixture.start(host);
        completed(host, run);
        fixture.assertSingleWrite(run);
        assertThat(fixture.queries).hasValue(2);
        assertThat(fixture.number("SELECT reconcile_attempts FROM cf_durable_effect WHERE effect_id=?",
                fixture.toolEffect(run)))
            .isEqualTo(2);
    }

    @ParameterizedTest(name = "backend={0}")
    @EnumSource(ProcessRuntimeMode.class)
    void provenNonExecutionAllowsOneBoundedRetryWithSameKey(ProcessRuntimeMode mode) throws Exception {
        fixture.rejectBeforeExecution.set(true);
        var host = fixture.host(mode);
        RunId run = fixture.start(host);
        completed(host, run);
        assertThat(fixture.dispatches).hasValue(2);
        assertThat(fixture.queries).hasValue(1);
        assertThat(fixture.businessCount()).isOne();
        assertThat(fixture.number("SELECT dispatch_attempts FROM cf_durable_effect WHERE effect_id=?",
                fixture.toolEffect(run)))
            .isEqualTo(2);
        assertThat(fixture.number("SELECT count(*) FROM cfa_test_tool_non_execution a JOIN cfa_test_tool_receipt b "
                + "ON a.service_id=b.service_id AND a.effect_id=b.effect_id AND a.request_digest=b.request_digest "
                + "WHERE a.service_id=?", fixture.tenant))
            .isOne();
    }

    @ParameterizedTest(name = "backend={0}")
    @EnumSource(ProcessRuntimeMode.class)
    void stopWaitsForActualInvocationAndLeavesNewRunUnclaimed(ProcessRuntimeMode mode) throws Exception {
        var gate = new DurableAgentFaultFixture.InvocationGate();
        var host = fixture.host(mode, fixture.evidence(), new PostgresDurableStore(database), gate, false);
        RunId first = fixture.start(host);
        try {
            assertThat(gate.entered.await(15, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(host::stop).isInstanceOf(IllegalStateException.class);
            assertThat(host.isRunning()).isFalse();
            assertThatThrownBy(host::start).isInstanceOf(IllegalStateException.class);
            RunId second = host
                .agents()
                .start(DurableAgentFaultFixture.deployment(fixture.endpoint(), null, false),
                        AgentRequest.text("second write"))
                .id();
            Thread.sleep(200);
            assertThat(fixture.toolEffect(second)).isNull();
            assertThat(fixture.dispatches).hasValue(1);
            assertThat(fixture.scalar("SELECT status FROM cf_durable_effect WHERE effect_id=?",
                    fixture.toolEffect(first)))
                .isEqualTo("RUNNING");
            gate.release.countDown();
            await(() -> "COMPLETED"
                        .equals(fixture.scalar("SELECT status FROM cf_durable_effect WHERE effect_id=?",
                                fixture.toolEffect(first))), "in-flight tool completes while draining");
            // A committed Effect receipt is not the Worker-generation termination barrier.
            host.engine().stopWorkersAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
            host.stop();
            host.close();
            var restarted = fixture.host(mode);
            restarted.start();
            completed(restarted, first);
            completed(restarted, second);
            assertThat(fixture.dispatches).hasValue(2);
            assertThat(fixture.businessCount()).isEqualTo(2);
        } finally {
            gate.release.countDown();
        }
    }

    private Crashed crash(Cut cut, ProcessRuntimeMode mode) throws Exception {
        RunId run = RunId.of(UUID.randomUUID().toString());
        Path marker = temporary.resolve("cut.marker");
        Path log = temporary.resolve("child.log");
        var childBuilder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                DurableAgentCrashProbe.class.getName(), run.value(), fixture.tenant, fixture.endpoint(), cut.name(),
                marker.toString(), mode.name())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
        childBuilder.environment().put("LONGO_DURABLE_TEST_URL", isolated.database().getURL());
        Process child = childBuilder.start();
        crashEvidence.put("cut", cut.name());
        crashEvidence.put("runtimeMode", mode.name());
        crashEvidence.put("childPid", child.pid());
        crashEvidence.put("runId", run.value());
        try {
            await(() -> Files.isRegularFile(marker) || !child.isAlive(), "child reaches exact receipt cut");
            assertThat(Files.isRegularFile(marker))
                .withFailMessage(() -> read(log))
                .isTrue();
            List<String> facts = Files.readAllLines(marker);
            assertThat(facts).hasSize(4);
            UUID effect = UUID.fromString(facts.get(1));
            UUID token = (UUID) fixture.scalar("SELECT lease_token FROM cf_durable_effect WHERE effect_id=?", effect);
            assertThat(fixture.scalar("SELECT status FROM cf_durable_effect WHERE effect_id=?", effect)).isEqualTo(
                    "RUNNING");
            assertThat(fixture.businessCount()).isOne();
            crashEvidence.put("effectId", effect.toString());
            crashEvidence.put("requestDigest", facts.get(2));
            crashEvidence.put("cutResultDigest", facts.get(3));
            crashEvidence.put("rawReceiptBeforeKill", fixture.evidence()
                    .receipt(run.value(), effect.toString(), "tool", facts.get(2)).orElse(null));
            crashEvidence.put("resultReceiptBeforeKill", fixture.evidence()
                    .receipt(run.value(), effect.toString(), "tool:result", facts.get(2)).orElse(null));
            crashEvidence.put("cfEffectStatusBeforeKill", "RUNNING");
            crashEvidence.put("businessRowsBeforeKill", fixture.businessCount());
            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isNotZero();
            crashEvidence.put("childExitCode", child.exitValue());
            crashEvidence.put("childAliveAfterKill", child.isAlive());
            crashed = new Crashed(run, effect, facts.get(2), facts.get(3),
                    new DurableStore.EffectLease(new ProcessRunId(run.value()), effect, token));
            return crashed;
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private Optional<String> receipt(Crashed cut, String operation) {
        return fixture.evidence().receipt(cut.run().value(), cut.effect().toString(), operation, cut.request());
    }

    private DurableAgentContinuation result(Crashed cut) {
        return new EvidenceDocuments(fixture.evidence())
            .read(receipt(cut, "tool:result").orElseThrow(), DurableAgentContinuation.class);
    }

    private DurableAgentContinuation input(Crashed cut) {
        return new DurableAgentContinuation(cut.run().value(), cut.request(), DurableAgentContinuation.Route.TOOL,
                DurableAgentFaultFixture.RECOVERY, Map.of());
    }

    private DurableAgentProcessActions actions(DurableEvidenceStore evidence, Clock clock) {
        var deployment = DurableAgentFaultFixture.deployment(fixture.endpoint(), null, false);
        return new DurableAgentProcessActions(digest -> Optional.of(deployment), evidence, clock);
    }

    private void assertOldOwnerRejected(Crashed cut) {
        var store = new PostgresDurableStore(database);
        byte[] before =
                (byte[]) fixture.scalar("SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?", cut.effect());
        // Late evidence has its own original-claim contract; an expired lease cannot invoke or control.
        boolean invocationAccepted = store.beginEffectInvocation(cut.lease());
        boolean unknownAccepted = store.markEffectUnknown(cut.lease(), Duration.ZERO, "late dead owner");
        crashEvidence.put("oldOwnerInvocationAccepted", invocationAccepted);
        crashEvidence.put("oldOwnerUnknownAccepted", unknownAccepted);
        assertThat(invocationAccepted).isFalse();
        assertThat(unknownAccepted).isFalse();
        byte[] after = (byte[]) fixture.scalar("SELECT result_envelope FROM cf_durable_effect WHERE effect_id=?", cut.effect());
        crashEvidence.put("cfResultBeforeOldOwnerSha256", EvidenceDigests.sha256(before));
        crashEvidence.put("cfResultAfterOldOwnerSha256", EvidenceDigests.sha256(after));
        assertThat(after).isEqualTo(before);
    }

    private String childBlock(Crashed cut) {
        String root = cut.digest();
        JsonNode node = JsonMapper.builder().build().readTree(fixture.evidence().get(root));
        if (node.path("kind").asString().equals("value")) {
            // A compact result receipt points to a separately stored frame tree.
            root = result(cut).frameRef();
            node = JsonMapper.builder().build().readTree(fixture.evidence().get(root));
        }
        assertThat(node.path("kind").asString()).isEqualTo("object");
        return node
            .required("fields")
            .properties()
            .stream()
            .map(entry -> entry.getValue().asString())
            .filter(digest -> fixture.number("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=? AND result_"
                    + "digest=?", fixture.tenant, digest) == 0)
            .findFirst()
            .orElseThrow();
    }

    private static DurableEvidenceStore hideToolResult(DurableEvidenceStore actual) {
        return new DurableEvidenceStore() {
            public void put(String digest, byte[] content) {
                actual.put(digest, content);
            }

            public byte[] get(String digest) {
                return actual.get(digest);
            }

            public Optional<String> receipt(String run, String effect, String operation, String request) {
                return operation.equals("tool:result")
                        ? Optional.empty()
                        : actual.receipt(run, effect, operation, request);
            }

            public void confirm(String run, String effect, String operation, String request, String result) {
                actual.confirm(run, effect, operation, request, result);
            }
        };
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (Exception failure) {
            return failure.toString();
        }
    }

    private int write(String key, String body) throws Exception {
        var request = HttpRequest
            .newBuilder(URI.create(fixture.endpoint() + "/tool/" + key))
            .header("X-Request-Digest", EvidenceDigests.sha256(body.getBytes(StandardCharsets.UTF_8)))
            .timeout(Duration.ofSeconds(5))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private record Crashed(RunId run, UUID effect, String request, String digest, DurableStore.EffectLease lease) {}
}
