package example.campaign;

import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A real external JUnit carrier. Every phase is a new packaged-Main JVM.
 * Target success is decided by independent SQL, never by handler counters or CF status.
 */
public final class CampaignConsumerTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final long REVISION = 7;
    static final String CONTENT = "Campaign publication: controlled content v1\n";
    static final String DIGEST = independentSha256(CONTENT.getBytes(StandardCharsets.UTF_8));

    @ParameterizedTest(name = "C01 original approval / committed ACK loss / fresh JVM [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void originalApprovalCommittedAckLossFreshJvm(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C01", mode, true, 120)) {
            c.initialize();
            c.phase("prepare");
            c.assertPrepared();
            c.rejectChangedTrustedBusinessKey();
            JsonNode lost = c.phase("approve-loss");
            assertTrue(lost.path("originalRunUnsettledAtExit").asBoolean());
            assertEquals(1, lost.path("lostCommitAcknowledgements").asInt());
            c.assertNativeApprovals(lost);
            JsonNode committed = c.snapshot("after-real-commit");
            String receipt = c.assertPublished(committed);
            String run = c.state().path("runId").asText();
            String effect = c.state().path("effectId").asText();
            JsonNode unknown = c.phase("inspect-unknown");
            assertTrue(unknown.path("originalRunStillUnsettled").asBoolean());
            JsonNode recovered = c.phase("recover");
            c.assertSuccessfulResult(recovered, receipt);
            assertTrue(recovered.path("httpLostResponseSameOriginalRequestReplayed").asBoolean());
            assertTrue(recovered.path("httpReplayWorksAfterActiveWorkDisappears").asBoolean());
            assertTrue(recovered.path("httpAuthenticationAndCurrentPermissionsVerified").asBoolean());
            assertEquals(run, c.state().path("runId").asText());
            assertEquals(effect, recovered.path("originalEffectId").asText());
            assertEquals(committed, c.snapshot("after-fresh-jvm-recovery"));
            c.completed();
        }
    }

    @ParameterizedTest(name = "C02 another Run / same exact business intent [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void sameBusinessKeyDifferentRunOriginalReceipt(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C02", mode, false, 120)) {
            c.initialize(); c.phase("prepare"); c.assertPrepared();
            JsonNode first = c.phase("approve"); c.assertNativeApprovals(first);
            JsonNode target = c.snapshot("first-publication");
            String receipt = c.assertPublished(target); c.assertSuccessfulResult(first, receipt);
            String firstRun = c.state().path("runId").asText();
            c.nextRun(false);
            c.phase("prepare");
            assertNotEquals(firstRun, c.state().path("runId").asText());
            JsonNode replay = c.phase("approve"); c.assertNativeApprovals(replay);
            assertTrue(replay.path("priorRunApprovalRejected").asBoolean());
            assertEquals(0, replay.path("targetMutationCallbacksBeforeCommit").asInt());
            c.assertSuccessfulResult(replay, receipt);
            assertEquals(target, c.snapshot("another-run-original-receipt"));
            c.completed();
        }
    }

    @ParameterizedTest(name = "C03 same business key / changed raw intent conflict [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void changedIntentSameBusinessKeyConflict(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C03", mode, false, 120)) {
            c.initialize(); c.phase("prepare"); c.phase("approve");
            JsonNode target = c.snapshot("original-publication"); c.assertPublished(target);
            String firstRun = c.state().path("runId").asText();
            c.nextRun(true); c.phase("prepare");
            assertNotEquals(firstRun, c.state().path("runId").asText());
            JsonNode conflict = c.phase("approve");
            c.assertNativeApprovals(conflict);
            assertTrue(conflict.path("priorRunApprovalRejected").asBoolean());
            assertEquals(1, conflict.path("businessIntentConflictRejections").asInt());
            assertEquals("campaign.intent_conflict", conflict.path("terminalReasonCode").asText());
            assertEquals(0, conflict.path("targetMutationCallbacksBeforeCommit").asInt());
            assertEquals(target, c.snapshot("conflicting-intent-target-unchanged"));
            c.completed();
        }
    }

    @ParameterizedTest(name = "C04 stale expected revision / deterministic rejection [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void staleExpectedRevisionBusinessRejection(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C04", mode, false, 120)) {
            c.setInput(REVISION - 1, DIGEST);
            c.initialize(); c.phase("prepare"); c.assertPrepared();
            JsonNode rejected = c.phase("approve"); c.assertNativeApprovals(rejected);
            JsonNode target = c.snapshot("known-rejected-receipt");
            c.assertDraft(target); assertEquals(0, target.path("publications").size());
            assertEquals(1, target.path("receipts").size());
            JsonNode receipt = target.path("receipts").get(0);
            c.assertReceiptIdentity(receipt);
            JsonNode result = JSON.readTree(receipt.path("result_text").asText());
            assertEquals("REJECTED", result.path("outcome").asText());
            assertEquals("STALE_REVISION", result.path("reason").asText());
            assertEquals(REVISION - 1, result.path("expectedRevision").asLong());
            assertEquals(REVISION, result.path("actualRevision").asLong());
            assertTrue(result.path("publicationId").isNull());
            assertEquals(c.campaign, result.path("campaignId").asText());
            assertEquals(c.key, result.path("businessKey").asText());
            assertEquals(DIGEST, result.path("contentDigest").asText());
            c.assertSuccessfulResult(rejected, receipt.path("result_text").asText());
            c.completed();
        }
    }

    @ParameterizedTest(name = "C09 draft content changed without refreshing revision or digest [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void changedBodyCannotUseOriginalApproval(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C09", mode, false, 120)) {
            c.initialize(); c.phase("prepare"); c.assertPrepared();
            String changed = CONTENT + " updated";
            try (Connection connection = dataSource(c.databaseUrl).getConnection();
                 var update = connection.prepareStatement("UPDATE campaign_draft SET content_text=? WHERE scope=? AND campaign_id=?")) {
                update.setString(1, changed); update.setString(2, c.scope); update.setString(3, c.campaign);
                assertEquals(1, update.executeUpdate());
            }
            JsonNode rejected = c.phase("approve"); c.assertNativeApprovals(rejected);
            JsonNode target = c.snapshot("changed-body-rejected");
            JsonNode draft = target.path("draft");
            assertEquals(changed, draft.path("content_text").asText());
            assertEquals(DIGEST, draft.path("content_digest").asText());
            assertEquals(REVISION, draft.path("revision").asLong());
            assertEquals("DRAFT", draft.path("state").asText());
            assertEquals(0, target.path("publications").size());
            assertEquals(1, target.path("receipts").size());
            JsonNode receipt = target.path("receipts").get(0);
            c.assertReceiptIdentity(receipt);
            JsonNode result = JSON.readTree(receipt.path("result_text").asText());
            assertEquals("REJECTED", result.path("outcome").asText());
            assertEquals("CONTENT_DIGEST_CONFLICT", result.path("reason").asText());
            assertTrue(result.path("publicationId").isNull());
            c.assertSuccessfulResult(rejected, receipt.path("result_text").asText());
            c.completed();
        }
    }

    @ParameterizedTest(name = "C05 terminal cancel / original late fact only [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void cancelledRunLateOriginalFact(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C05", mode, true, 120)) {
            c.initialize(); c.phase("prepare"); c.phase("approve-loss");
            JsonNode target = c.snapshot("committed-before-cancel"); c.assertPublished(target);
            c.phase("cancel");
            String cancelledAt = c.state().path("cancelledAt").asText();
            String termination = c.state().path("cancelledTermination").asText();
            JsonNode recovered = c.phase("recover-cancel");
            assertTrue(recovered.path("staleOriginalReviewRejected").asBoolean());
            assertTrue(recovered.path("cancelledLifecycleUnchanged").asBoolean());
            assertTrue(recovered.path("httpLostResponseSameOriginalRequestReplayed").asBoolean());
            assertTrue(recovered.path("httpReplayWorksAfterActiveWorkDisappears").asBoolean());
            assertTrue(recovered.path("scopeExcludesManagedSessionHistoryAdoption").asBoolean());
            assertEquals(0, recovered.path("targetExecutorEntries").asInt());
            assertEquals(0, recovered.path("controlledModelCalls").asInt());
            JsonNode fresh = c.phase("inspect-cancelled");
            assertTrue(fresh.path("cancelledLifecycleUnchanged").asBoolean());
            assertEquals(cancelledAt, c.state().path("cancelledAt").asText());
            assertEquals(termination, c.state().path("cancelledTermination").asText());
            assertEquals(1, c.observationCount("tool"));
            assertEquals(0, c.observationCount("tool:result"));
            assertEquals(target, c.snapshot("cancel-late-fact-target-unchanged"));
            c.completed();
        }
    }

    @ParameterizedTest(name = "C06 original evidence read unavailable / same-byte restoration [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void missingOriginalMaterialRestoredConfirmation(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C06", mode, true, 120)) {
            c.initialize(); c.phase("prepare"); c.phase("approve-loss");
            JsonNode target = c.snapshot("committed-before-material-cut");
            String receipt = c.assertPublished(target);
            String effect = c.state().path("effectId").asText();
            long revision = c.state().path("reviewRevision").asLong();
            Map<String,Object> originalContent = c.originalContentRow("before-port-fault");
            JsonNode cut = c.phase("material-cut");
            assertTrue(cut.path("originalStorageBytesUnchanged").asBoolean());
            assertEquals("APPLICATION_EVIDENCE_PORT_READ_UNAVAILABLE", cut.path("faultBoundary").asText());
            assertEquals(originalContent, c.originalContentRow("after-port-fault"));
            JsonNode missing = c.phase("material-missing");
            assertTrue(missing.path("missingMaterialRemainedUnknown").asBoolean());
            assertFalse(missing.path("workersStarted").asBoolean());
            assertTrue(missing.path("blockedEvidenceReads").asInt() > 0);
            assertEquals(revision, missing.path("reviewRevisionAfterMissingLookup").asLong());
            assertEquals(originalContent, c.originalContentRow("after-failed-public-read"));
            assertEquals(target, c.snapshot("missing-material-target-unchanged"));
            JsonNode restored = c.phase("material-restore");
            assertTrue(restored.path("sameByteReadAvailabilityRestored").asBoolean());
            assertTrue(restored.path("originalStorageBytesUnchanged").asBoolean());
            assertEquals(originalContent, c.originalContentRow("after-read-availability-restored"));
            JsonNode unchanged = c.phase("inspect-unknown");
            assertEquals(revision, unchanged.path("reviewRevision").asLong());
            JsonNode recovered = c.phase("recover");
            assertEquals(effect, recovered.path("originalEffectId").asText());
            assertEquals(revision, recovered.path("confirmedReviewRevision").asLong());
            c.assertSuccessfulResult(recovered, receipt);
            assertTrue(recovered.path("httpLostResponseSameOriginalRequestReplayed").asBoolean());
            assertTrue(recovered.path("httpReplayWorksAfterActiveWorkDisappears").asBoolean());
            assertTrue(recovered.path("httpAuthenticationAndCurrentPermissionsVerified").asBoolean());
            assertEquals(originalContent, c.originalContentRow("after-public-original-confirmation"));
            assertEquals(target, c.snapshot("restored-original-material-target-unchanged"));
            c.completed();
        }
    }

    @ParameterizedTest(name = "C08 known business rejection / HTTP original-proof recovery [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void businessRejectionRemainsRejectedAfterHttpRecovery(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C08", mode, true, 120)) {
            c.setInput(REVISION - 1, DIGEST);
            c.initialize(); c.phase("prepare"); c.phase("approve-loss");
            JsonNode target = c.snapshot("known-rejected-receipt-before-http");
            c.assertDraft(target);
            assertEquals(0, target.path("publications").size());
            assertEquals(1, target.path("receipts").size());
            String receipt = target.path("receipts").get(0).path("result_text").asText();
            assertEquals("REJECTED", JSON.readTree(receipt).path("outcome").asText());
            JsonNode recovered = c.phase("recover");
            c.assertSuccessfulResult(recovered, receipt);
            assertEquals("SUCCEEDED", recovered.path("httpToolOutcome").asText());
            assertTrue(recovered.path("httpLostResponseSameOriginalRequestReplayed").asBoolean());
            assertTrue(recovered.path("httpAuthenticationAndCurrentPermissionsVerified").asBoolean());
            assertEquals(target, c.snapshot("known-business-rejection-remains-unchanged"));
            c.completed();
        }
    }

    @ParameterizedTest(name = "C07 original approval deadline / late decision rejected [{0}]")
    @EnumSource(ProcessRuntimeMode.class)
    void expiredOriginalApprovalCannotDispatch(ProcessRuntimeMode mode) throws Exception {
        try (Case c = new Case("C07", mode, false, 8)) {
            c.initialize(); c.phase("prepare"); c.assertPrepared();
            JsonNode saved = c.state();
            Instant deadline = Instant.parse(saved.path("deadline").asText());
            assertTrue(Instant.parse(saved.path("approvalObservedAt").asText()).isBefore(deadline));
            JsonNode expired = c.phase("expire");
            assertEquals("REJECTED", expired.path("agentTermination").asText());
            assertEquals("approval.expired", expired.path("approvalExpiryReasonCode").asText());
            assertEquals(deadline.toString(), expired.path("originalDeadline").asText());
            assertFalse(Instant.parse(expired.path("lateApprovalAttemptAt").asText()).isBefore(deadline));
            assertEquals(0, expired.path("targetExecutorEntries").asInt());
            assertEquals(0, c.observationCount("tool:request"));
            JsonNode target = c.snapshot("after-original-approval-expiry");
            c.assertDraft(target);
            assertEquals(0, target.path("publications").size());
            assertEquals(0, target.path("receipts").size());
            c.completed();
        }
    }

    @org.junit.jupiter.api.Test
    void ownedProcessCleanupReapsDespiteRepeatedInterruptionsAndRestoresFlag() {
        boolean originalInterrupt = Thread.interrupted();
        try {
            for (boolean forceImmediately : List.of(false, true)) {
                var child = new InterruptedCleanupProcess();
                Thread.currentThread().interrupt();
                Case.stopOwnedProcess(child, forceImmediately ? 0 : 10, false);
                assertFalse(child.isAlive(), "Repeated interruption cannot skip owned-child reaping");
                assertEquals(4, child.boundedWaits, "All three interrupted waits are retried");
                assertEquals(forceImmediately ? 1 : 0, child.forcedStops);
                assertTrue(Thread.currentThread().isInterrupted(), "Original and cleanup interruption are preserved");
                Thread.interrupted();
            }
        } finally {
            Thread.interrupted();
            if (originalInterrupt) Thread.currentThread().interrupt();
        }
    }

    private static final class InterruptedCleanupProcess extends Process {
        private boolean alive = true;
        private int boundedWaits, forcedStops;
        @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
        @Override public java.io.InputStream getInputStream() { return java.io.InputStream.nullInputStream(); }
        @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
        @Override public int waitFor() { throw new AssertionError("Unbounded cleanup wait is forbidden"); }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            assertTrue(timeout > 0, "Each wait receives the remaining original deadline");
            if (++boundedWaits <= 3) throw new InterruptedException("controlled cleanup interruption");
            alive = false;
            return true;
        }
        @Override public int exitValue() {
            if (alive) throw new IllegalThreadStateException("owned child still alive");
            return 0;
        }
        @Override public void destroy() { }
        @Override public Process destroyForcibly() { forcedStops++; return this; }
        @Override public boolean isAlive() { return alive; }
    }

    @ParameterizedTest(name = "Owned SQL process environment / inherited defaults [{0}]")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void ownedSqlEnvironmentKeepsIntendedTarget(boolean inheritedDefaults) throws Exception {
        Map<String,String> parentEnvironment = Map.copyOf(System.getenv());
        var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), SqlEnvironmentProbe.class.getName(),
                "owned-reader", "owned-fixture-password").redirectErrorStream(true);
        builder.environment().keySet().removeIf(name -> name.startsWith("PG"));
        builder.environment().put("LONGO_SQL_ENVIRONMENT_SENTINEL", "retained");
        builder.environment().put("PGUSER", "borrowed-role");
        builder.environment().put("PGPASSWORD", "borrowed-fixture-password");
        if (inheritedDefaults) {
            for (String name : List.of("PGHOST", "PGHOSTADDR", "PGPORT", "PGDATABASE", "PGSERVICE",
                    "PGSERVICEFILE", "PGSYSCONFDIR", "PGPASSFILE", "PGOPTIONS", "PGSSLMODE",
                    "PGTARGETSESSIONATTRS", "PGCONNECT_TIMEOUT", "PGCLIENTENCODING", "PGAPPNAME"))
                builder.environment().put(name, name.equals("PGHOSTADDR") ? "192.0.2.1" : "borrowed-default");
        }
        List<String> originalCommand = List.copyOf(builder.command());
        Case.configureSqlEnvironment(builder, "owned-reader", "owned-fixture-password");
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Owned environment observer exits within its bound");
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            assertEquals("SQL_ENVIRONMENT_OK", output.trim());
        } finally {
            Case.stopOwnedProcess(process, 1, false);
        }
        assertEquals(originalCommand, builder.command(), "Environment isolation leaves the exact SQL command unchanged");
        assertTrue(parentEnvironment.equals(System.getenv()), "The caller environment is not changed");
    }

    /** Observes the actual child environment without loading libpq or contacting a database. */
    public static final class SqlEnvironmentProbe {
        public static void main(String[] args) {
            Map<String,String> actual = new TreeMap<>();
            System.getenv().forEach((name, value) -> {
                if (name.startsWith("PG")) actual.put(name, value);
            });
            if (!actual.equals(Map.of("PGUSER", args[0], "PGPASSWORD", args[1])))
                throw new AssertionError("The SQL child inherited settings outside its owned database authority");
            if (!"retained".equals(System.getenv("LONGO_SQL_ENVIRONMENT_SENTINEL"))
                    || !"C".equals(System.getenv("LC_ALL")) || !"C".equals(System.getenv("LANG")))
                throw new AssertionError("Unrelated environment and deterministic SQL locale must be retained");
            System.out.println("SQL_ENVIRONMENT_OK");
        }
    }

    static final class Case implements AutoCloseable {
        final String caseId, mode, databaseName, databaseUrl, scope, campaign = "campaign-one", key = "publish-v1";
        final Path root, configPath, keyPath;
        Path statePath;
        final Map<String,Object> config = new LinkedHashMap<>();
        final List<Map<String,Object>> phases = new ArrayList<>();
        final Set<Long> pids = new HashSet<>();
        final PGSimpleDataSource admin;
        final String startedAt = Instant.now().toString();
        int ordinal, runNumber = 1;
        boolean executionComplete, databaseOwned;

        Case(String caseId, ProcessRuntimeMode mode, boolean manual, int seconds) throws Exception {
            this.caseId = caseId; this.mode = mode.name();
            String uuid = UUID.randomUUID().toString().replace("-", "");
            databaseName = "campaign_" + uuid;
            scope = "campaign_" + uuid;
            root = Path.of(requiredProperty("campaign.evidenceRoot")).resolve(caseId + "-" + mode + "-" + uuid);
            Files.createDirectories(root);
            assertTrue(Files.getFileStore(root).getUsableSpace() >= 12L * 1024 * 1024 * 1024,
                    "Original 12 GiB physical reserve is required");
            configPath = root.resolve("case.json"); statePath = root.resolve("run-1.json");
            keyPath = root.resolve("inbox-key.bin");
            byte[] secret = new byte[32]; new SecureRandom().nextBytes(secret); Files.write(keyPath, secret);
            Files.setPosixFilePermissions(keyPath, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            String adminUrl = CampaignConsumer.requiredEnvironment("CAMPAIGN_TEST_DB_URL");
            int slash = adminUrl.lastIndexOf('/');
            assertTrue(slash > "jdbc:postgresql://".length() && !adminUrl.contains("?"), "Explicit local admin database URL");
            databaseUrl = adminUrl.substring(0, slash + 1) + databaseName;
            admin = dataSource(adminUrl);
            config.put("scope", scope); config.put("campaignId", campaign); config.put("businessKey", key);
            config.put("mode", mode.name()); config.put("initialRevision", REVISION); config.put("content", CONTENT);
            config.put("inboxKeyFile", keyPath.toString()); config.put("manualRecovery", manual);
            config.put("approvalSeconds", seconds); setInput(REVISION, DIGEST);
            Files.write(root.resolve("owned-database-intent.json"), JSON.writeValueAsBytes(
                    Map.of("databaseName", databaseName, "scope", scope, "createdByThisCaseOnly", true)));
            // All fallible configuration work precedes database creation so constructor failure cannot leak it.
            try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE " + databaseName);
                databaseOwned = true;
            }
        }

        void setInput(long revision, String digest) throws Exception {
            Map<String,Object> input = new LinkedHashMap<>();
            input.put("campaignId", campaign); input.put("expectedRevision", revision); input.put("contentDigest", digest);
            config.put("input", JSON.writeValueAsString(input)); writeConfig();
        }
        void writeConfig() throws Exception { Files.write(configPath, JSON.writeValueAsBytes(config)); }
        void initialize() throws Exception {
            phase("init"); JsonNode initial = snapshot("initial");
            assertDraft(initial); assertEquals(0, initial.path("publications").size()); assertEquals(0, initial.path("receipts").size());
        }
        void assertPrepared() throws Exception {
            JsonNode prepared = state();
            assertTrue(prepared.path("runId").isTextual() && prepared.path("eventId").isTextual());
            assertEquals(independentSha256(((String) config.get("input")).getBytes(StandardCharsets.UTF_8)),
                    prepared.path("inputSha256").asText());
            JsonNode current = snapshot("pending-approval");
            assertDraft(current); assertEquals(0, current.path("publications").size()); assertEquals(0, current.path("receipts").size());
        }
        void nextRun(boolean changedIntent) throws Exception {
            Path prior = statePath;
            config.put("existingPublication", true); config.put("priorStateFile", prior.toString());
            statePath = root.resolve("run-" + (++runNumber) + ".json");
            if (changedIntent) setInput(REVISION, "e".repeat(64)); else writeConfig();
        }
        void rejectChangedTrustedBusinessKey() throws Exception {
            byte[] originalState = Files.readAllBytes(statePath);
            for (String field : List.of("businessKey", "approvalSeconds")) {
                Object original = config.get(field);
                config.put(field, field.equals("businessKey") ? "changed-without-new-original-review" : 121);
                writeConfig();
                try {
                    ProcessResult rejected = child("approve", true);
                    assertNotEquals(0, rejected.exitCode);
                    assertTrue(Files.readString(rejected.log).contains("Original trusted configuration changed"),
                            "Actual CLI rejects changed trusted identity/policy before resolving or approving");
                    assertArrayEquals(originalState, Files.readAllBytes(statePath), "Rejected changes never rewrite original state");
                } finally {
                    config.put(field, original); writeConfig();
                }
            }
            JsonNode current = snapshot("changed-config-rejected");
            assertDraft(current); assertEquals(0, current.path("publications").size()); assertEquals(0, current.path("receipts").size());
        }
        JsonNode phase(String phase) throws Exception {
            ProcessResult result = child(phase, false);
            assertEquals(0, result.exitCode, "Original child phase failed: " + phase + "; see retained " + result.log);
            assertTrue(Files.isRegularFile(result.output), "Phase output is retained");
            JsonNode facts = JSON.readTree(Files.readAllBytes(result.output));
            assertTrue(facts.path("passed").asBoolean(), "Original phase reports passed");
            assertEquals(result.pid, facts.path("pid").asLong(), "New native JVM PID matches its own facts");
            assertEquals(0, facts.path("externalProviderRequests").asInt());
            if (!phase.equals("prepare")) assertEquals(0, facts.path("controlledModelCalls").asInt());
            if (phase.equals("approve") || phase.equals("approve-loss"))
                assertEquals(1, facts.path("targetExecutorEntries").asInt(), "Duplicate original approval dispatches exactly once");
            if (facts.has("hostClosedSuccessfully")) assertTrue(facts.path("hostClosedSuccessfully").asBoolean());
            if (Files.exists(statePath)) Files.copy(statePath, root.resolve(String.format("%03d-%s-state.json", ordinal, phase)));
            return facts;
        }
        ProcessResult child(String phase, boolean expectedRejection) throws Exception {
            assertTrue(Files.getFileStore(root).getUsableSpace() >= 12L * 1024 * 1024 * 1024,
                    "Original 12 GiB reserve is unchanged");
            int sequence = ++ordinal;
            Path output = root.resolve(String.format("%03d-%s-result.json", sequence, phase));
            Path log = root.resolve(String.format("%03d-%s.log", sequence, phase));
            String jar = requiredProperty("campaign.runtimeJar");
            String cp = Files.readString(Path.of(requiredProperty("campaign.runtimeClasspathFile"))).trim();
            assertFalse(cp.contains("target/classes"), "Only frozen runtime JARs may enter child classpath");
            List<String> command = List.of(requiredProperty("campaign.java"), "-Xmx512m", "-Dfile.encoding=UTF-8",
                    "-cp", jar + java.io.File.pathSeparator + cp, "example.campaign.CampaignConsumer",
                    phase, configPath.toString(), statePath.toString(), output.toString());
            ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            builder.environment().put("CAMPAIGN_TEST_DB_URL", databaseUrl);
            builder.environment().put("LC_ALL", "C"); builder.environment().put("LANG", "C");
            String start = Instant.now().toString();
            Process process = builder.start();
            long pid = process.pid();
            int exit = -1;
            try {
                assertTrue(pids.add(pid), "Every phase must use a fresh JVM");
                if (!process.waitFor(150, TimeUnit.SECONDS)) throw new AssertionError("Original phase timeout: " + phase);
                exit = process.exitValue();
                return new ProcessResult(pid, exit, output, log);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } finally {
                boolean interrupted = Thread.interrupted();
                try {
                    try { stopOwnedProcess(process, 10, true); }
                    finally { interrupted |= Thread.interrupted(); }
                    Map<String,Object> event = new LinkedHashMap<>();
                    event.put("sequence", sequence); event.put("phase", phase); event.put("pid", pid);
                    event.put("startedAt", start); event.put("finishedAt", Instant.now().toString());
                    event.put("exitCode", exit); event.put("expectedPreflightRejection", expectedRejection);
                    event.put("processAliveAfterCleanup", process.isAlive()); event.put("outputFile", output.toString());
                    event.put("logFile", log.toString()); event.put("logSha256", independentSha256(Files.readAllBytes(log)));
                    phases.add(event); Files.write(root.resolve("native-processes.json"), JSON.writeValueAsBytes(phases));
                    assertFalse(process.isAlive(), "Only this owned child JVM must be reaped");
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
        }
        JsonNode state() throws Exception { return JSON.readTree(Files.readAllBytes(statePath)); }
        JsonNode snapshot(String label) throws Exception {
            Path output = root.resolve(String.format("%03d-oracle-%s.json", ordinal, label));
            Path error = root.resolve(String.format("%03d-oracle-%s.stderr", ordinal, label));
            List<String> command = List.of(requiredProperty("campaign.psql"), "-X", "-q", "-A", "-t",
                    "-v", "ON_ERROR_STOP=1", "-v", "scope=" + scope, "-v", "campaign_id=" + campaign,
                    "-f", requiredProperty("campaign.oracleSql"), databaseUrl.substring("jdbc:".length()));
            external(command, output, error, 30);
            JsonNode snapshot = JSON.readTree(Files.readAllBytes(output));
            assertNotNull(snapshot);
            return snapshot;
        }
        void assertDraft(JsonNode snapshot) {
            JsonNode draft = snapshot.path("draft");
            assertTrue(draft.isObject(), "Original campaign draft exists");
            assertEquals(scope, draft.path("scope").asText()); assertEquals(campaign, draft.path("campaign_id").asText());
            assertEquals(CONTENT, draft.path("content_text").asText());
            assertEquals(DIGEST, independentSha256(draft.path("content_text").asText().getBytes(StandardCharsets.UTF_8)));
            assertEquals(DIGEST, draft.path("content_digest").asText());
            assertEquals(REVISION, draft.path("revision").asLong()); assertEquals("DRAFT", draft.path("state").asText());
        }
        String assertPublished(JsonNode snapshot) throws Exception {
            JsonNode draft = snapshot.path("draft");
            assertTrue(draft.isObject()); assertEquals(scope, draft.path("scope").asText());
            assertEquals(campaign, draft.path("campaign_id").asText());
            assertEquals(CONTENT, draft.path("content_text").asText());
            assertEquals(DIGEST, independentSha256(draft.path("content_text").asText().getBytes(StandardCharsets.UTF_8)));
            assertEquals(DIGEST, draft.path("content_digest").asText());
            assertEquals("PUBLISHED", draft.path("state").asText()); assertEquals(REVISION + 1, draft.path("revision").asLong());
            assertEquals(1, snapshot.path("publications").size(), "Exactly one actual publication");
            JsonNode publication = snapshot.path("publications").get(0);
            assertEquals(scope, publication.path("scope").asText()); assertEquals(campaign, publication.path("campaign_id").asText());
            assertEquals(key, publication.path("business_key").asText()); assertEquals(DIGEST, publication.path("content_digest").asText());
            assertEquals(REVISION, publication.path("from_revision").asLong());
            assertEquals(REVISION + 1, publication.path("published_revision").asLong());
            UUID.fromString(publication.path("publication_id").asText());
            assertEquals(1, snapshot.path("receipts").size(), "Exactly one original business receipt");
            JsonNode receipt = snapshot.path("receipts").get(0); assertReceiptIdentity(receipt);
            String raw = receipt.path("result_text").asText();
            JsonNode result = JSON.readTree(raw);
            assertEquals("PUBLISHED", result.path("outcome").asText()); assertEquals("CONDITIONAL_PUBLISH", result.path("reason").asText());
            assertEquals(campaign, result.path("campaignId").asText()); assertEquals(key, result.path("businessKey").asText());
            assertEquals(DIGEST, result.path("contentDigest").asText()); assertEquals(REVISION, result.path("expectedRevision").asLong());
            assertEquals(REVISION + 1, result.path("actualRevision").asLong());
            assertEquals(publication.path("publication_id").asText(), result.path("publicationId").asText());
            Files.writeString(root.resolve("original-receipt-sha256.txt"), independentSha256(raw.getBytes(StandardCharsets.UTF_8)) + "\n");
            return raw;
        }
        void assertReceiptIdentity(JsonNode receipt) {
            assertEquals(scope, receipt.path("scope").asText()); assertEquals(key, receipt.path("business_key").asText());
            assertEquals(campaign, receipt.path("resource_key").asText());
            assertTrue(receipt.path("intent_digest").asText().matches("[0-9a-f]{64}"));
        }
        void assertSuccessfulResult(JsonNode facts, String receipt) {
            assertEquals("COMPLETED", facts.path("agentTermination").asText());
            assertEquals(receipt, facts.path("resultText").asText());
            assertEquals(independentSha256(receipt.getBytes(StandardCharsets.UTF_8)), facts.path("resultTextSha256").asText());
        }
        void assertNativeApprovals(JsonNode facts) {
            assertTrue(facts.path("originalEventCompletedTwice").asBoolean());
            assertTrue(facts.path("consumerActorRejectedBeforeInbox").asBoolean());
            assertTrue(facts.path("inboxWrongRunRejected").asBoolean());
        }
        Map<String,Object> originalContentRow(String label) throws Exception {
            // Independent SQL before the fault and after every cut: no calls into the consumer or evidence store.
            Map<String,Object> row = new LinkedHashMap<>();
            try (Connection connection = dataSource(databaseUrl).getConnection();
                 var query = connection.prepareStatement(
                     "SELECT c.tenant,c.digest,c.content,c.created_at::text,c.storage_format,c.plaintext_schema "
                     + "FROM cfa_durable_receipt r JOIN cfa_durable_content c ON c.tenant=r.tenant AND c.digest=r.result_digest "
                     + "WHERE r.tenant=? AND r.run_id=? AND r.effect_id=? AND r.operation='tool:request'")) {
                JsonNode original = state();
                query.setString(1, scope); query.setString(2, original.path("runId").asText());
                query.setString(3, original.path("effectId").asText());
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next(), "Original content row and its receipt remain present");
                    row.put("tenant", rows.getString(1)); row.put("digest", rows.getString(2));
                    byte[] bytes = rows.getBytes(3);
                    row.put("contentBytes", bytes.length); row.put("contentSha256", independentSha256(bytes));
                    row.put("createdAt", rows.getString(4)); row.put("storageFormat", rows.getString(5));
                    row.put("plaintextSchema", rows.getString(6));
                    assertFalse(rows.next(), "Original request has exactly one content row");
                }
            }
            assertEquals(scope, row.get("tenant"));
            Files.write(root.resolve("content-row-" + label + ".json"), JSON.writeValueAsBytes(row));
            return row;
        }
        long observationCount(String operation) throws Exception {
            try (Connection connection = dataSource(databaseUrl).getConnection();
                 var query = connection.prepareStatement("SELECT count(*) FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation=?")) {
                query.setString(1, scope); query.setString(2, state().path("runId").asText()); query.setString(3, operation);
                try (var rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getLong(1); }
            }
        }
        void external(List<String> command, Path output, Path error, int seconds) throws Exception {
            ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile())
                    .redirectOutput(output.toFile()).redirectError(error.toFile());
            configureSqlEnvironment(builder, CampaignConsumer.requiredEnvironment("CAMPAIGN_TEST_DB_USER"),
                    CampaignConsumer.requiredEnvironment("CAMPAIGN_TEST_DB_PASSWORD"));
            String started = Instant.now().toString();
            Process process = builder.start();
            try {
                assertTrue(process.waitFor(seconds, TimeUnit.SECONDS), "Owned SQL oracle/backup finishes within its bound");
                assertEquals(0, process.exitValue(), "Independent SQL process succeeds; see retained " + error);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } finally {
                boolean interrupted = Thread.interrupted();
                try {
                    try { stopOwnedProcess(process, 5, false); }
                    finally { interrupted |= Thread.interrupted(); }
                    Map<String,Object> record = new LinkedHashMap<>();
                    record.put("pid", process.pid()); record.put("startedAt", started); record.put("finishedAt", Instant.now().toString());
                    record.put("aliveAfterCleanup", process.isAlive());
                    record.put("exitCode", process.isAlive() ? null : process.exitValue());
                    record.put("stdoutSha256", independentSha256(Files.readAllBytes(output)));
                    record.put("stderrSha256", independentSha256(Files.readAllBytes(error)));
                    Files.write(output.resolveSibling(output.getFileName() + ".process.json"), JSON.writeValueAsBytes(record));
                    assertFalse(process.isAlive(), "Owned SQL oracle/backup process is reaped");
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
        }
        private static void configureSqlEnvironment(ProcessBuilder builder, String user, String password) {
            Map<String,String> environment = builder.environment();
            // The explicit database URL must not inherit a different libpq host, service, or session policy.
            environment.keySet().removeIf(name -> name.startsWith("PG"));
            environment.put("PGUSER", user);
            environment.put("PGPASSWORD", password);
            environment.put("LC_ALL", "C");
            environment.put("LANG", "C");
        }

        /** Keep the original graceful/forced stages, and restore interruption after the caller records evidence. */
        private static void stopOwnedProcess(Process process, long gracefulSeconds, boolean includeDescendants) {
            boolean interrupted = Thread.interrupted();
            long gracefulDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(gracefulSeconds);
            long finalDeadline = gracefulDeadline + TimeUnit.SECONDS.toNanos(10);
            try {
                if (!process.isAlive()) return;
                if (includeDescendants) process.descendants().forEach(ProcessHandle::destroy);
                process.destroy();
                boolean forced = false;
                while (process.isAlive()) {
                    long remaining = (forced ? finalDeadline : gracefulDeadline) - System.nanoTime();
                    if (remaining <= 0) {
                        if (forced) break;
                        if (includeDescendants) process.descendants().forEach(ProcessHandle::destroyForcibly);
                        process.destroyForcibly();
                        forced = true;
                        continue;
                    }
                    try { process.waitFor(remaining, TimeUnit.NANOSECONDS); }
                    catch (InterruptedException interruption) { interrupted = true; }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        void completed() { executionComplete = true; }
        @Override public void close() throws Exception {
            boolean dumped = false, dropped = false;
            Throwable cleanupFailure = null;
            try {
                if (databaseOwned) {
                    external(List.of(requiredProperty("campaign.pgDump"), "-Fc", databaseUrl.substring("jdbc:".length())),
                            root.resolve("original-database.dump"), root.resolve("original-database-dump.stderr"), 45);
                    dumped = true;
                    try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
                        statement.execute("DROP DATABASE " + databaseName);
                        dropped = true;
                    }
                }
            } catch (Throwable failure) { cleanupFailure = failure; }
            finally {
                Map<String,Object> summary = new LinkedHashMap<>();
                summary.put("caseId", caseId); summary.put("mode", mode); summary.put("scope", scope);
                summary.put("startedAt", startedAt); summary.put("finishedAt", Instant.now().toString());
                summary.put("testBodyCompleted", executionComplete); summary.put("originalDatabaseDumpRetained", dumped);
                summary.put("ownedDatabaseDropped", dropped); summary.put("nativeJvmCount", pids.size());
                summary.put("phases", phases); summary.put("externalProviderRequests", 0);
                summary.put("cleanupSucceeded", cleanupFailure == null);
                if (cleanupFailure != null) summary.put("cleanupFailureType", cleanupFailure.getClass().getName());
                Files.write(root.resolve("case-summary.json"), JSON.writeValueAsBytes(summary));
            }
            if (cleanupFailure != null) throw new AssertionError("Owned database retained after failed backup/cleanup", cleanupFailure);
        }
    }
    record ProcessResult(long pid, int exitCode, Path output, Path log) {}
    static PGSimpleDataSource dataSource(String url) {
        var database = new PGSimpleDataSource(); database.setURL(url);
        database.setUser(CampaignConsumer.requiredEnvironment("CAMPAIGN_TEST_DB_USER"));
        database.setPassword(CampaignConsumer.requiredEnvironment("CAMPAIGN_TEST_DB_PASSWORD"));
        database.setConnectTimeout(3); database.setSocketTimeout(15); return database;
    }
    static String independentSha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException failure) { throw new AssertionError(failure); }
    }
    static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Required test property: " + name);
        return value;
    }
}
