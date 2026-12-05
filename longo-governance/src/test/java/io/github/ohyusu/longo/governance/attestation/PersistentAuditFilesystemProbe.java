package io.github.ohyusu.longo.governance.attestation;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.governance.attestation.StepAttestationContext;
import io.github.ohyusu.longo.governance.manifest.ApplicationManifest;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;

/**
 * Explicit process-crash, archive, ENOSPC and write-soak probe.
 */
public final class PersistentAuditFilesystemProbe {
    private static final Instant NOW = Instant.parse("2026-08-03T00:00:00Z");
    private static final long MAX_PROBE_VOLUME_BYTES = 134_217_728L;
    private static final int[] FILL_CHUNK_BYTES = {1_048_576, 4096, 512};

    private PersistentAuditFilesystemProbe() {
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length == 0) {
            throw new IllegalArgumentException("A probe phase is required");
        }
        switch (arguments[0]) {
            case "crash-write" -> crashWrite(arguments);
            case "inspect" -> inspect(arguments);
            case "archive-copy" -> archiveCopy(arguments);
            case "disk-full" -> diskFull(arguments);
            case "soak" -> soak(arguments);
            default -> throw new IllegalArgumentException("Unknown probe phase: " + arguments[0]);
        }
    }

    private static void crashWrite(String[] arguments) throws Exception {
        requireArguments(arguments, 3);
        Path auditFile = Path.of(arguments[1]).toAbsolutePath().normalize();
        int records = positiveInt(arguments[2], "record count");
        Agent agent = definition();
        FileStepAttestor attestor = new FileStepAttestor(auditFile, recorder(agent));
        for (int index = 0; index < records; index++) {
            attestor.attestStep(context(agent, "crash-run", "crash-record-" + index)).toCompletableFuture().join();
        }
        require(attestor.recordCount() == records, "Crash phase did not force every requested record");
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(0);
    }

    private static void inspect(String[] arguments) throws Exception {
        requireArguments(arguments, 3);
        Path auditFile = Path.of(arguments[1]).toAbsolutePath().normalize();
        long expectedRecords = positiveLong(arguments[2], "record count");
        try (FileStepAttestor attestor = new FileStepAttestor(auditFile, recorder(definition()))) {
            require(attestor.recordCount() == expectedRecords, "Recovered audit record count did not match");
        }
        System.out.printf("Persistent audit chain verified records=%d bytes=%d%n", expectedRecords,
                Files.size(auditFile));
    }

    private static void archiveCopy(String[] arguments) throws Exception {
        requireArguments(arguments, 4);
        Path source = Path.of(arguments[1]).toAbsolutePath().normalize();
        Path destination = Path.of(arguments[2]).toAbsolutePath().normalize();
        long expectedRecords = positiveLong(arguments[3], "record count");
        require(!Files.exists(destination), "Archive destination must not already exist");
        FileStore sourceStore = Files.getFileStore(source);
        FileStore destinationStore = Files.getFileStore(destination.getParent());
        require(!sourceStore.equals(destinationStore), "Archive probe requires distinct source and destination stores");

        Files.copy(source, destination, StandardCopyOption.COPY_ATTRIBUTES);
        String sourceDigest = sha256(source);
        String destinationDigest = sha256(destination);
        require(sourceDigest.equals(destinationDigest), "Archive copy digest did not match its source");
        inspect(new String[] {"inspect", destination.toString(), Long.toString(expectedRecords)});
        System.out.printf("Cross-filesystem audit archive verified sha256=%s%n", sourceDigest);
    }

    private static void diskFull(String[] arguments) throws Exception {
        requireArguments(arguments, 3);
        Path root = Path.of(arguments[1]).toAbsolutePath().normalize();
        Path report = Path.of(arguments[2]).toAbsolutePath().normalize();
        require(Files.isDirectory(root), "Disk-full probe root must be an existing directory");
        FileStore store = Files.getFileStore(root);
        long totalSpace = store.getTotalSpace();
        require(totalSpace > 0 && totalSpace <= MAX_PROBE_VOLUME_BYTES,
                "Disk-full probe refuses a volume larger than 128 MiB");

        Agent agent = definition();
        GovernanceSnapshotRecorder snapshots = recorder(agent);
        Path auditFile = root.resolve("disk-full.cfaudit");
        Path filler = root.resolve("disk-full.filler");
        long committedBeforeFailure;
        long fillerBytes;
        String fillFailure;
        String appendFailure;
        RunId failedRun;
        long usableBytesAtFailure;
        boolean fillerOwned = false;
        Throwable primaryFailure = null;
        try (FileStepAttestor attestor = new FileStepAttestor(auditFile, snapshots)) {
            attestor.attestStep(context(agent, "disk-full-seed", "disk-full-seed-step")).toCompletableFuture().join();
            FillResult filled;
            try (FileChannel channel = FileChannel.open(filler, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                fillerOwned = true;
                filled = fillVolume(channel, totalSpace);
            }
            fillerBytes = filled.bytes();
            fillFailure = filled.failure();

            Throwable failure = null;
            failedRun = null;
            TurnId failedTurn = null;
            for (int attempt = 0; attempt < 10_000; attempt++) {
                RunId candidate = RunId.of("disk-full-attempt-" + attempt);
                TurnId candidateTurn = TurnId.of("disk-full-attempt-step-" + attempt);
                try {
                    attestor.attestStep(context(agent, candidate.value(), candidateTurn.value())).toCompletableFuture().join();
                } catch (CompletionException rejected) {
                    failure = rootCause(rejected);
                    failedRun = candidate;
                    failedTurn = candidateTurn;
                    break;
                }
            }
            require(failure instanceof IOException, "A full isolated volume did not cause an audit I/O failure");
            appendFailure = failure.toString();
            usableBytesAtFailure = store.getUsableSpace();
            require(failedRun != null && failedTurn != null
                    && snapshots.stepAttestation(failedRun, failedTurn).isEmpty(),
                    "Failed audit append published an in-memory attestation");
            committedBeforeFailure = attestor.recordCount();

            Throwable poisonedFailure;
            try {
                attestor.attestStep(context(agent, "after-enospc", "after-enospc-step")).toCompletableFuture().join();
                throw new IllegalStateException("Poisoned audit writer unexpectedly accepted a record");
            } catch (CompletionException rejected) {
                poisonedFailure = rootCause(rejected);
            }
            require(poisonedFailure instanceof IllegalStateException
                    && poisonedFailure.getMessage().contains("unavailable after a write failure"),
                    "Audit writer did not remain fail-closed after ENOSPC");
        } catch (Exception | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            if (fillerOwned) {
                try {
                    Files.deleteIfExists(filler);
                } catch (Exception | Error cleanupFailure) {
                    if (primaryFailure == null) {
                        throw cleanupFailure;
                    }
                    if (cleanupFailure != primaryFailure) {
                        primaryFailure.addSuppressed(cleanupFailure);
                    }
                }
            }
        }

        String recovery;
        try (FileStepAttestor recovered = new FileStepAttestor(auditFile, recorder(agent))) {
            long recoveredCount = recovered.recordCount();
            require(recoveredCount == committedBeforeFailure || recoveredCount == committedBeforeFailure + 1L,
                    "Recovered chain accepted an unexpected record count");
            recovery = "complete-chain:" + recoveredCount;
        } catch (IOException rejectedTail) {
            require(rejectedTail.getMessage().contains("partial record"),
                    "Recovery failed for a reason other than a partial tail");
            recovery = "partial-tail-rejected";
        }

        Files.createDirectories(report.getParent());
        Files.writeString(report,
                String.format(java.util.Locale.ROOT, """
                {
                  "schemaVersion": 1,
                  "filesystem": "%s",
                  "totalBytes": %d,
                  "fillerBytes": %d,
                  "usableBytesAtFailure": %d,
                  "committedRecordsBeforeFailure": %d,
                  "fillFailure": "%s",
                  "appendFailure": "%s",
                  "recovery": "%s"
                }
                """,
                        json(store.type()), totalSpace, fillerBytes, usableBytesAtFailure, committedBeforeFailure,
                        json(fillFailure), json(appendFailure), recovery), StandardCharsets.UTF_8);
        System.out.printf("Persistent audit ENOSPC verified records=%d recovery=%s%n", committedBeforeFailure, recovery);
    }

    private static void soak(String[] arguments) throws Exception {
        requireArguments(arguments, 4);
        Path auditFile = Path.of(arguments[1]).toAbsolutePath().normalize();
        int records = positiveInt(arguments[2], "record count");
        Path report = Path.of(arguments[3]).toAbsolutePath().normalize();
        Agent agent = definition();
        long started = System.nanoTime();
        try (FileStepAttestor attestor = new FileStepAttestor(auditFile, recorder(agent))) {
            for (int index = 0; index < records; index++) {
                attestor.attestStep(context(agent, "soak-run", "soak-record-" + index)).toCompletableFuture().join();
            }
            require(attestor.recordCount() == records, "Soak record count did not match");
        }
        long elapsedNanos = System.nanoTime() - started;
        inspect(new String[] {"inspect", auditFile.toString(), Integer.toString(records)});
        Files.createDirectories(report.getParent());
        Files.writeString(report,
                String.format(java.util.Locale.ROOT, """
                {
                  "schemaVersion": 1,
                  "records": %d,
                  "bytes": %d,
                  "elapsedMillis": %d,
                  "recordsPerSecond": %.3f
                }
                """,
                        records, Files.size(auditFile), elapsedNanos / 1_000_000L,
                        records * 1_000_000_000.0d / elapsedNanos), StandardCharsets.UTF_8);
        System.out.printf("Persistent audit soak verified records=%d elapsedMillis=%d%n", records,
                elapsedNanos / 1_000_000L);
    }

    private static FillResult fillVolume(FileChannel channel, long totalSpace) throws IOException {
        long written = 0L;
        IOException failure = null;
        for (int chunkBytes : FILL_CHUNK_BYTES) {
            byte[] bytes = new byte[chunkBytes];
            while (written <= totalSpace + chunkBytes) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                try {
                    while (buffer.hasRemaining()) {
                        int count = channel.write(buffer);
                        require(count > 0, "Filler write made no progress");
                        written += count;
                    }
                    channel.force(false);
                } catch (IOException full) {
                    failure = full;
                    break;
                }
            }
        }
        require(failure != null, "Isolated probe volume did not report a write failure");
        return new FillResult(written, failure.toString());
    }

    private static GovernanceSnapshotRecorder recorder(Agent agent) {
        return new GovernanceSnapshotRecorder(ApplicationManifest.create("persistent-audit-probe", "1.0.0",
                List.of(agent), NOW));
    }

    private static StepAttestationContext context(Agent agent, String run, String turn) {
        RunId runId = RunId.of(run);
        TurnId turnId = TurnId.of(turn);
        HarnessStepContext step = HarnessStepContext
            .builder(agent.id(), runId, turnId, NOW.plusSeconds(60))
            .conversation(List.of(AgentMessage.system(MessageId.of("system-" + turn), agent.instructions()),
                    AgentMessage.user(MessageId.of("request-" + turn), "filesystem probe")))
            .build();
        HarnessStepSnapshot snapshot;
        AgentHarness harness = AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();
        {
            snapshot = harness.materializeStep(agent, step).toCompletableFuture().join();
        }
        return new StepAttestationContext(runId, turnId, agent.id(), agent.version(),
                AgentDefinitionDigests.agent(agent), snapshot, step.runLimits(), Set.of(), NOW);
    }

    private static Agent definition() {
        return Agent
            .builder()
            .id("persistent-audit-probe")
            .version("1.0.0")
            .instructions("Verify the persistent audit boundary")
            .model(new ScriptedModel("probe-model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("probe-response"), "done",
                        List.of()))))
            .build();
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static int positiveInt(String value, String name) {
        long parsed = positiveLong(value, name);
        if (parsed > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(name + " is too large");
        }
        return (int) parsed;
    }

    private static long positiveLong(String value, String name) {
        long parsed = Long.parseLong(value);
        if (parsed < 1L) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return parsed;
    }

    private static void requireArguments(String[] arguments, int count) {
        if (arguments.length != count) {
            throw new IllegalArgumentException("Expected " + (count - 1) + " arguments for " + arguments[0]);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static String json(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    private record FillResult(long bytes, String failure) {}
}
