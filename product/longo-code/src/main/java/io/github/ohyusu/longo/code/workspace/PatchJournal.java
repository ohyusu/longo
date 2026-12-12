package io.github.ohyusu.longo.code.workspace;

import java.util.stream.Collectors;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactKind;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactProvenance;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRange;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRef;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactStoreException;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.FileArtifactStore;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Crash-visible journal for the non-transactional multi-file patch protocol.
 */
public final class PatchJournal {
    private static final int MAX_JOURNAL_BYTES = 1_048_576;
    private static final int MAX_FILE_RECORDS = 32;
    private static final int MAX_DIRECTORY_RECORDS = 128;
    private final WorkspacePaths paths;
    private final FileArtifactStore artifacts;
    private final Path directory;
    private final FaultInjector faults;
    private int journalWriteIndex;

    public PatchJournal(WorkspacePaths paths, FileArtifactStore artifacts, Path artifactDirectory, FaultInjector faults)
            throws IOException {
        this(paths, artifacts, artifactDirectory, faults, true);
    }

    /** Opens the writer only after the trusted Host has retained its original approved W claim. */
    public static PatchJournal openPreparedWriter(WorkspacePaths paths, Path artifactDirectory,
            java.time.Clock clock, java.time.Duration retention, FaultInjector faults) throws IOException {
        return new PatchJournal(paths, new FileArtifactStore(artifactDirectory, clock, retention, faults),
                artifactDirectory, faults);
    }

    private PatchJournal(WorkspacePaths paths, FileArtifactStore artifacts, Path artifactDirectory, FaultInjector faults,
            boolean createDirectory) throws IOException {
        this.paths = paths;
        this.artifacts = artifacts;
        this.directory = artifactDirectory.resolve("patch-journal");
        this.faults = faults;
        if (createDirectory) Files.createDirectories(directory);
    }

    public Operation begin(ToolInvocation invocation, List<FileSeed> seeds, List<String> createdDirectories)
            throws IOException {
        if (seeds.isEmpty() || seeds.size() > MAX_FILE_RECORDS) {
            throw new IllegalArgumentException("Patch journal file-state limit exceeded");
        }
        if (createdDirectories.size() > MAX_DIRECTORY_RECORDS
                || new HashSet<>(createdDirectories).size() != createdDirectories.size()) {
            throw new IllegalArgumentException("Patch journal directory-state limit exceeded");
        }
        String id = UUID.randomUUID().toString().replace("-", "");
        List<FileRecord> files = new ArrayList<>(seeds.size());
        for (FileSeed seed : seeds) {
            Optional<ArtifactRef> backup = !seed.oldSha256().equals("absent")
                    ? Optional.of(artifacts.put(ArtifactKind.PATCH_BACKUP,
                            new ArtifactProvenance("apply_patch.backup", invocation.runId().value(),
                                    invocation.turnId().value(), invocation.callId().value(), id, seed.oldSha256()),
                            seed.originalBytes()))
                    : Optional.empty();
            files.add(
                    new FileRecord(seed.relativePath(), seed.staged().map(paths::relative), seed.oldSha256(),
                            seed.newSha256(), backup, seed
                                .oldPermissions()
                                .stream()
                                .map(Enum::name)
                                .sorted()
                                .toList(), seed.newPermissions().stream().map(Enum::name).sorted().toList(), false));
        }
        List<DirectoryRecord> directories = new ArrayList<>(createdDirectories.size());
        for (String path : createdDirectories) {
            String marker = path + "/.longo-patch-" + id + "-directory.marker";
            directories.add(
                    new DirectoryRecord(path, marker, CodeDigests.sha256(directoryMarkerBytes(id, path)), false));
        }
        Document document =
                new Document(id, "PATCH_CREATED", "PATCH_CREATED", Instant.now().toString(), files, directories, "");
        write(document);
        document = document.withState("FILES_VALIDATED", "FILES_VALIDATED");
        write(document);
        document = document.withState("STAGING_READY", "STAGING_READY");
        write(document);
        return new Operation(document);
    }

    /**
     * Applies one original, already approved payload. The Host derives occurrenceDigest from the
     * actual native dispatch identity and supplies a guard for its complete held W, current grants,
     * cancellation and deadline. Neither this API nor a digest grants those permissions.
     * A retained occurrence is observed, never executed again, even when its outcome is UNKNOWN.
     */
    public PreparedObservation applyPrepared(ToolInvocation invocation, String occurrenceDigest,
            String preparedCallRef, PreparedFilePatch patch, Runnable requireDispatch) throws IOException {
        Objects.requireNonNull(requireDispatch, "requireDispatch");
        PreparedIdentity identity = identity(invocation, occurrenceDigest, preparedCallRef, patch);
        String id = occurrenceDigest.substring(7);
        Path journal = directory.resolve(id + ".json");
        if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return observeOriginal(journal, identity);
        requireDispatch.run();
        PreparedFilePatch current = PreparedFilePatch.prepare(paths, patch.changes());
        if (!current.createdDirectories().equals(patch.createdDirectories()))
            throw new IOException("Prepared directory state changed");
        requireDispatch.run();
        List<FileRecord> files = new ArrayList<>();
        for (int index = 0; index < patch.changes().size(); index++) {
            PreparedFilePatch.Change change = patch.changes().get(index);
            Optional<ArtifactRef> backup = change.before().exists()
                    ? Optional.of(artifacts.put(ArtifactKind.PATCH_BACKUP,
                    new ArtifactProvenance("apply_patch.backup", invocation.runId().value(), invocation.turnId().value(),
                            invocation.callId().value(), id, change.before().sha256()), change.before().bytes()))
                    : Optional.empty();
            Optional<String> staged = Optional.empty();
            if (change.after().exists()) {
                Path parent = target(change.path()).getParent();
                while (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) parent = parent.getParent();
                staged = Optional.of(paths.relative(parent.resolve(".longo-patch-" + id + "-" + index + ".tmp")));
            }
            files.add(new FileRecord(change.path(), staged, change.before().sha256(), change.after().sha256(), backup,
                    change.before().permissions().stream().map(Enum::name).sorted().toList(),
                    change.after().permissions().stream().map(Enum::name).sorted().toList(), false));
        }
        List<DirectoryRecord> directories = patch.createdDirectories().stream().map(path -> new DirectoryRecord(path,
                path + "/.longo-patch-" + id + "-directory.marker",
                CodeDigests.sha256(directoryMarkerBytes(id, path)), false)).toList();
        Document original = new Document(id, "PATCH_CREATED", "PATCH_CREATED", Instant.now().toString(),
                List.copyOf(files), directories, "", Optional.of(identity));
        requireDispatch.run();
        try {
            writeNew(original);
        } catch (java.nio.file.FileAlreadyExistsException raced) {
            return observeOriginal(journal, identity);
        }
        Operation operation = new Operation(original);
        try {
            for (int index = 0; index < files.size(); index++) {
                FileRecord file = files.get(index);
                if (file.stagedPath().isEmpty()) continue;
                requireDispatch.run();
                Path staged = privateTarget(file.stagedPath().orElseThrow());
                byte[] bytes = patch.changes().get(index).after().bytes();
                try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    ByteBuffer content = ByteBuffer.wrap(bytes);
                    while (content.hasRemaining()) channel.write(content);
                    Files.setPosixFilePermissions(staged, patch.changes().get(index).after().permissions());
                    channel.force(true);
                }
            }
            operation.document = operation.document.withState("STAGING_READY", "STAGING_READY");
            write(operation.document);
            for (int index = 0; index < directories.size(); index++) {
                requireDispatch.run();
                Path created = target(directories.get(index).path());
                Files.createDirectory(created);
                operation.claimDirectory(index);
                faults.hit(FaultPoint.PATCH_AFTER_DIRECTORY, index);
                operation.directoryCommitted(index);
            }
            for (int index = 0; index < files.size(); index++) {
                requireDispatch.run();
                var change = patch.changes().get(index);
                PreparedFilePatch.verify(paths, change.path(), change.before());
                Path destination = target(change.path());
                if (!change.after().exists()) Files.delete(destination);
                else if (!change.before().exists()) moveNew(privateTarget(files.get(index).stagedPath().orElseThrow()), destination);
                else move(privateTarget(files.get(index).stagedPath().orElseThrow()), destination);
                faults.hit(FaultPoint.PATCH_AFTER_MOVE, index);
                operation.fileCommitted(index);
            }
            requireDispatch.run();
            operation.verifying();
            for (var change : patch.changes()) PreparedFilePatch.verify(paths, change.path(), change.after());
            cleanupDirectoryMarkers(operation.document.directories(), true);
            requireDispatch.run();
            faults.hit(FaultPoint.PATCH_BEFORE_COMPLETION_FORCE, 0);
            forcePreparedWorkspaceDirectories(operation.document);
            requireDispatch.run();
            // Publish completion only after file content, modes and all affected directory entries are durable.
            // No file/directory cleanup follows the terminal journal: a completed writer has no remaining writes.
            operation.document = operation.document.withState("COMPLETED", "COMPLETED");
            write(operation.document);
            return observe(operation.document);
        } catch (IOException | RuntimeException failure) {
            operation.unknown("prepared patch did not settle: " + failure.getClass().getSimpleName());
            return observe(operation.document);
        }
    }

    /** Pure observation of the original attempt; missing or incomplete evidence never permits resubmission. */
    public static PreparedObservation observePrepared(WorkspacePaths paths, Path artifactDirectory,
            ToolInvocation invocation, String occurrenceDigest, String preparedCallRef, PreparedFilePatch patch)
            throws IOException {
        PatchJournal reader = new PatchJournal(paths, null, artifactDirectory, FaultInjector.NONE, false);
        PreparedIdentity identity = identity(invocation, occurrenceDigest, preparedCallRef, patch);
        Path journal = reader.directory.resolve(occurrenceDigest.substring(7) + ".json");
        if (!Files.exists(journal, LinkOption.NOFOLLOW_LINKS))
            return new PreparedObservation(occurrenceDigest, preparedCallRef, patch.digest(), "ABSENT", PreparedOutcome.UNKNOWN, false, false);
        return reader.observeOriginal(journal, identity);
    }

    private PreparedObservation observeOriginal(Path journal, PreparedIdentity expected) throws IOException {
        Document original = read(journal);
        if (!original.prepared().equals(Optional.of(expected))) throw new IllegalArgumentException("Original patch identity differs");
        return observe(original);
    }

    private PreparedObservation observe(Document document) {
        PreparedIdentity original = document.prepared().orElseThrow();
        boolean matches = true;
        for (FileRecord file : document.files()) {
            try {
                var image = PreparedFilePatch.readImage(paths, file.path());
                matches &= image.sha256().equals(file.newSha256())
                        && image.permissions().stream().map(Enum::name).collect(Collectors.toSet()).equals(Set.copyOf(file.newPermissions()));
            } catch (IOException | RuntimeException unreadable) { matches = false; }
        }
        for (DirectoryRecord dir : document.directories()) {
            try {
                Path actual = target(dir.path());
                matches &= Files.isDirectory(actual, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(actual);
            } catch (RuntimeException unavailable) { matches = false; }
        }
        boolean settled = document.state().equals("COMPLETED");
        return new PreparedObservation(original.occurrenceDigest(), original.preparedCallRef(), original.payloadDigest(),
                document.state(), settled && matches ? PreparedOutcome.COMPLETED : PreparedOutcome.UNKNOWN, matches, settled);
    }

    private void writeNew(Document document) throws IOException {
        faults.hit(FaultPoint.PATCH_JOURNAL_WRITE, journalWriteIndex++);
        // The Host owns durable ancestors of the artifact root. This barrier retains the new journal
        // directory and the already-forced backup data/metadata before any workspace mutation.
        forceDirectory(directory.getParent());
        byte[] bytes = CodeJson.write(document.toMap()).getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(directory.resolve(document.id() + ".json"),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer content = ByteBuffer.wrap(bytes);
            while (content.hasRemaining()) channel.write(content);
            channel.force(true);
        }
        forceDirectory(directory);
    }

    private void forcePreparedWorkspaceDirectories(Document document) throws IOException {
        Set<Path> changedDirectories = new HashSet<>();
        for (FileRecord file : document.files()) {
            changedDirectories.add(target(file.path()).getParent());
            file.stagedPath().ifPresent(staged -> changedDirectories.add(privateTarget(staged).getParent()));
        }
        for (DirectoryRecord created : document.directories()) {
            Path path = target(created.path());
            changedDirectories.add(path);
            changedDirectories.add(path.getParent());
        }
        // This is the bounded original patch footprint, never an unbounded ancestor walk.
        for (Path path : changedDirectories.stream()
                .sorted(Comparator.comparingInt(Path::getNameCount).reversed().thenComparing(Path::toString)).toList()) {
            forceDirectory(path);
        }
    }

    private static void forceDirectory(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static PreparedIdentity identity(ToolInvocation invocation, String occurrence, String prepared,
            PreparedFilePatch patch) {
        Objects.requireNonNull(invocation, "invocation"); Objects.requireNonNull(patch, "patch");
        var fields = new LinkedHashMap<String, Object>();
        fields.put("runId", invocation.runId().value()); fields.put("turnId", invocation.turnId().value());
        fields.put("callId", invocation.callId().value()); fields.put("toolName", invocation.toolName());
        fields.put("inputKind", invocation.input().getClass().getSimpleName()); fields.put("input", invocation.input().raw());
        fields.put("context", new java.util.TreeMap<>(invocation.context()));
        return new PreparedIdentity(occurrence, prepared, patch.digest(),
                "sha256:" + CodeDigests.sha256(CodeJson.write(fields).getBytes(StandardCharsets.UTF_8)));
    }

    private record PreparedIdentity(String occurrenceDigest, String preparedCallRef, String payloadDigest, String invocationDigest) {
        private PreparedIdentity {
            for (String value : List.of(occurrenceDigest, preparedCallRef, payloadDigest, invocationDigest)) {
                if (!value.matches("sha256:[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid prepared identity digest");
            }
        }
        private Map<String, Object> fields() {
            var result = new LinkedHashMap<String, Object>();
            result.put("occurrenceDigest", occurrenceDigest); result.put("preparedCallRef", preparedCallRef);
            result.put("payloadDigest", payloadDigest); result.put("invocationDigest", invocationDigest);
            return result;
        }
    }

    public enum PreparedOutcome { COMPLETED, UNKNOWN }

    /** Historical terminality and current after-image agreement are separate; UNKNOWN does not release the Host's W. */
    public record PreparedObservation(String occurrenceDigest, String preparedCallRef, String payloadDigest,
            String journalState, PreparedOutcome outcome, boolean matchesAfter, boolean writerSettled) {
        @Override public String toString() { return "PreparedPatchObservation[redacted]"; }
    }

    public List<RecoveryReport> recover() {
        List<RecoveryReport> reports = new ArrayList<>();
        try (var journals = Files.list(directory)) {
            journals
                .filter(path -> path.getFileName().toString().matches("(?:[a-f0-9]{32}|[a-f0-9]{64})\\.json"))
                .sorted()
                .forEach(path -> recover(path).ifPresent(reports::add));
        } catch (IOException | RuntimeException failure) {
            reports.add(RecoveryReport.unknown("journal-scan", "PATCH_JOURNAL_SCAN", List.of(), Map.of(),
                    failure.getClass().getSimpleName()));
        }
        return List.copyOf(reports);
    }

    private Optional<RecoveryReport> recover(Path journal) {
        final Document document;
        try {
            document = read(journal);
        } catch (RuntimeException | IOException invalid) {
            return Optional.of(RecoveryReport.unknown(journal.getFileName().toString(), "JOURNAL_INVALID", List.of(),
                    Map.of(), invalid.getClass().getSimpleName()));
        }
        if (document.prepared().isPresent()) {
            PreparedObservation observed = observe(document);
            return Optional.of(new RecoveryReport(document.id(), observed.outcome().name(), document.lastKnownStep(),
                    document.files().stream().map(FileRecord::path).toList(), expected(document.files()),
                    actualHashes(document.files()), "Managed prepared journals are observed only; no recovery writes"));
        }
        if (document.closed()) {
            if (document.state().equals("COMPLETED")) {
                cleanupDirectoryMarkers(document.directories(), false);
            }
            return Optional.empty();
        }
        Map<String, String> actual = actualHashes(document.files());
        Map<String, String> actualDirectories = actualDirectories(document.directories());
        List<String> affected = document.files().stream().map(FileRecord::path).toList();
        if (document.state().equals("UNKNOWN")) {
            return Optional.of(
                    new RecoveryReport(document.id(), "UNKNOWN", document.lastKnownStep(), affected,
                            expected(document.files()), actual,
                            document.reason().isBlank() ? "an earlier recovery could not prove workspace state" : document.reason()));
        }
        if (actual.size() != document.files().size() || actualDirectories.size() != document.directories().size()) {
            RecoveryReport report = RecoveryReport.unknown(document.id(), document.lastKnownStep(), affected, actual,
                    "workspace state could not be read");
            persistUnknown(document, report.reason());
            return Optional.of(report);
        }
        // Journal publication follows each individual move. Only the very next move may have
        // reached disk without its marker. Later matches can be independent user edits.
        boolean unmarked = false;
        for (FileRecord file : document.files()) {
            boolean reached = file.newSha256().equals(actual.get(file.path())) && permissionsMatch(file, true)
                    && (!file.oldSha256().equals(file.newSha256()) || !permissionsMatch(file, false));
            if (reached && (unmarked || !file.committed() && file.stagedPath()
                    .filter(staged -> Files.exists(privateTarget(staged), LinkOption.NOFOLLOW_LINKS)).isPresent())) {
                RecoveryReport report = RecoveryReport.unknown(document.id(), document.lastKnownStep(), affected,
                        actual, "workspace state lies outside the journaled commit prefix");
                persistUnknown(document, report.reason());
                return Optional.of(report.withExpected(expected(document.files())));
            }
            unmarked |= !file.committed();
        }
        boolean allNew = document
                    .files()
                    .stream()
                    .allMatch(file -> file.newSha256().equals(actual.get(file.path())) && permissionsMatch(file, true))
                && document
                    .directories()
                    .stream()
                    .allMatch(directory -> Set
                        .of("directory", "owned-directory")
                        .contains(actualDirectories.get(directory.path())));
        if (allNew) {
            cleanupDirectoryMarkers(document.directories(), false);
            cleanupStaging(document.files());
            Document completed = document.withState("COMPLETED", "COMPLETED");
            if (!writeRecovery(completed)) {
                return Optional.of(RecoveryReport.unknown(document.id(), document.lastKnownStep(), affected, actual,
                        "completed state could not be journaled"));
            }
            return Optional.of(
                    new RecoveryReport(document.id(), "COMPLETED", document.lastKnownStep(), affected,
                            expected(document.files()), actual,
                            "all committed hashes were present; no patch was replayed"));
        }
        boolean allOld = document
                    .files()
                    .stream()
                    .allMatch(file -> file.oldSha256().equals(actual.get(file.path())) && permissionsMatch(file, false))
                && document
                    .directories()
                    .stream()
                    .allMatch(directory -> "absent".equals(actualDirectories.get(directory.path())));
        if (allOld) {
            cleanupStaging(document.files());
            Document rolledBack = document.withState("ROLLED_BACK", "ROLLBACK_COMPLETED");
            if (!writeRecovery(rolledBack)) {
                return Optional.of(RecoveryReport.unknown(document.id(), document.lastKnownStep(), affected, actual,
                        "rollback state could not be journaled"));
            }
            return Optional.of(
                    new RecoveryReport(document.id(), "ROLLED_BACK", document.lastKnownStep(), affected,
                            expected(document.files()), actual, "workspace already matched every pre-patch hash"));
        }
        boolean onlyExpectedStates = document.files().stream().allMatch(file -> {
                    String hash = actual.get(file.path());
                    return (file.oldSha256().equals(hash) && permissionsMatch(file, false))
                            || (file.newSha256().equals(hash) && permissionsMatch(file, true));
                }) && document.directories().stream().allMatch(directory -> {
                    String state = actualDirectories.get(directory.path());
                    return state.equals("absent") || state.equals("owned-directory");
                });
        if (!onlyExpectedStates) {
            RecoveryReport report = RecoveryReport.unknown(document.id(), document.lastKnownStep(), affected, actual,
                    "a file's contents or permissions no longer match either expected state");
            persistUnknown(document, report.reason());
            return Optional.of(report.withExpected(expected(document.files())));
        }
        try {
            rollbackExpectedStates(document, actual, actualDirectories);
            Map<String, String> after = actualHashes(document.files());
            Map<String, String> directoriesAfter = actualDirectories(document.directories());
            if (!document
                .files()
                .stream()
                .allMatch(file -> file.oldSha256().equals(after.get(file.path())) && permissionsMatch(file, false))
                    || !document
                .directories()
                .stream()
                .allMatch(directory -> "absent".equals(directoriesAfter.get(directory.path())))) {
                throw new IOException("rollback hashes could not be proven");
            }
            cleanupStaging(document.files());
            Document rolledBack = document.withState("ROLLED_BACK", "ROLLBACK_COMPLETED");
            write(rolledBack);
            return Optional.of(
                    new RecoveryReport(document.id(), "ROLLED_BACK", document.lastKnownStep(), affected,
                            expected(document.files()), after, "committed prefix was restored from verified backups"));
        } catch (IOException | RuntimeException failure) {
            Map<String, String> after = actualHashes(document.files());
            RecoveryReport report = RecoveryReport.unknown(document.id(), document.lastKnownStep(), affected, after,
                    "rollback could not be proven: " + failure.getClass().getSimpleName());
            persistUnknown(document, report.reason());
            return Optional.of(report.withExpected(expected(document.files())));
        }
    }

    private void rollbackExpectedStates(Document document, Map<String, String> actual,
            Map<String, String> actualDirectories) throws IOException {
        Map<String, byte[]> backups = new LinkedHashMap<>();
        for (FileRecord file : document.files()) {
            if (!file.newSha256().equals(actual.get(file.path())) || file.oldSha256().equals("absent")) {
                continue;
            }
            ArtifactRef ref =
                    file
                .backup()
                .orElseThrow(() -> new ArtifactStoreException("Patch backup reference is missing"));
            backups.put(file.path(), artifacts
                        .read(ref, new ArtifactRange(0, Math.toIntExact(ref.sizeBytes())))
                        .bytes());
        }
        List<FileRecord> reverse = new ArrayList<>(document.files());
        reverse.sort(Comparator.comparingInt(document.files()::indexOf).reversed());
        for (FileRecord file : reverse) {
            if (!file.newSha256().equals(actual.get(file.path()))) {
                continue;
            }
            Path target = target(file.path());
            if (!file.newSha256().equals(actualHash(target)) || !permissionsMatch(file, true)) {
                throw new IOException("File image changed while recovery was rolling back: " + file.path());
            }
            if (!file.oldSha256().equals("absent")) {
                Path staged = Files.createTempFile(target.getParent(), ".longo-recovery-", ".tmp");
                try {
                    Files.write(staged, backups.get(file.path()));
                    restorePermissions(staged, file.oldPermissions());
                    if (file.newSha256().equals("absent")) {
                        moveNew(staged, target);
                    } else {
                        move(staged, target);
                    }
                } finally {
                    Files.deleteIfExists(staged);
                }
            } else {
                Files.delete(target);
            }
        }
        List<DirectoryRecord> reverseDirectories = new ArrayList<>(document.directories());
        reverseDirectories.sort(Comparator.comparingInt(document.directories()::indexOf).reversed());
        for (DirectoryRecord directory : reverseDirectories) {
            String state = actualDirectories.get(directory.path());
            if (state.equals("absent")) {
                continue;
            }
            Path target = target(directory.path());
            if (!state.equals("owned-directory") || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(target)) {
                throw new IOException("Parent directory changed while recovery was rolling back: " + directory.path());
            }
            Path marker = privateTarget(directory.markerPath());
            if (!directory.markerSha256().equals(actualHash(marker))) {
                throw new IOException("Parent directory ownership marker changed: " + directory.path());
            }
            Files.delete(marker);
            Files.delete(target);
        }
    }

    private Map<String, String> actualHashes(List<FileRecord> files) {
        Map<String, String> result = new LinkedHashMap<>();
        for (FileRecord file : files) {
            try {
                result.put(file.path(), actualHash(target(file.path())));
            } catch (IOException | RuntimeException failure) {
                return result;
            }
        }
        return result;
    }

    private String actualHash(Path target) throws IOException {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return "absent";
        }
        if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return "non-regular";
        }
        if (Files.size(target) > 4L * 1_024 * 1_024) {
            return "oversized";
        }
        byte[] bytes;
        try (var input = Files.newInputStream(target, StandardOpenOption.READ)) {
            bytes = input.readNBytes(4 * 1_024 * 1_024 + 1);
        }
        return bytes.length > 4 * 1_024 * 1_024 ? "oversized" : CodeDigests.sha256(bytes);
    }

    private Map<String, String> actualDirectories(List<DirectoryRecord> directories) {
        Map<String, String> result = new LinkedHashMap<>();
        for (DirectoryRecord directory : directories) {
            try {
                Path target = target(directory.path());
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    result.put(directory.path(), "absent");
                } else if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(target)) {
                    Path marker = privateTarget(directory.markerPath());
                    if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                        result.put(directory.path(), "directory");
                    } else if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(marker)
                            && directory.markerSha256().equals(actualHash(marker))) {
                        result.put(directory.path(), "owned-directory");
                    } else {
                        result.put(directory.path(), "unowned-directory");
                    }
                } else {
                    result.put(directory.path(), "non-directory");
                }
            } catch (IOException | RuntimeException failure) {
                return result;
            }
        }
        return result;
    }

    private void cleanupDirectoryMarkers(List<DirectoryRecord> directories, boolean requireOwned) {
        for (DirectoryRecord directory : directories) {
            try {
                Path marker = privateTarget(directory.markerPath());
                if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                    if (requireOwned) {
                        throw new IOException("Patch directory marker is absent");
                    }
                    continue;
                }
                if (!directory.markerSha256().equals(actualHash(marker))) {
                    throw new IOException("Patch directory marker changed");
                }
                Files.delete(marker);
            } catch (IOException | RuntimeException failure) {
                if (requireOwned) {
                    throw new IllegalStateException("Patch directory marker could not be removed", failure);
                }
                // Recovery can close a fully committed file state without deleting
                // an externally changed marker.
            }
        }
    }

    private Path target(String relative) {
        return target(relative, false);
    }

    private Path privateTarget(String relative) {
        return target(relative, true);
    }

    private Path target(String relative, boolean privateLeaf) {
        Path target = journalTarget(relative, privateLeaf);
        Path current = paths.root();
        for (Path component : paths.root().relativize(target)) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("Journal path crosses a symbolic link");
            }
        }
        return target;
    }

    /** Validates retained path ownership without treating later workspace changes as journal corruption. */
    private Path journalTarget(String relative, boolean privateLeaf) {
        Path supplied = Path.of(relative);
        if (supplied.isAbsolute() || !supplied.equals(supplied.normalize()) || supplied.toString().isBlank()) {
            throw new IllegalArgumentException("Invalid journal path");
        }
        Path target = paths.root().resolve(relative).normalize();
        if (!target.startsWith(paths.root()) || target.equals(paths.root())) {
            throw new IllegalArgumentException("Journal path escapes workspace");
        }
        Path workspaceRelative = paths.root().relativize(target);
        int index = 0;
        for (Path component : workspaceRelative) {
            String name = component.toString();
            boolean last = index++ == workspaceRelative.getNameCount() - 1;
            if (name.equalsIgnoreCase(".git") || (WorkspacePaths.isPrivateComponent(name) && !(privateLeaf && last))) {
                throw new IllegalArgumentException("Journal path uses a reserved component");
            }
        }
        return target;
    }

    private boolean permissionsMatch(FileRecord file, boolean newState) {
        List<String> expected = newState ? file.newPermissions() : file.oldPermissions();
        String sha256 = newState ? file.newSha256() : file.oldSha256();
        if (sha256.equals("absent") || expected.isEmpty()) {
            return true;
        }
        try {
            Set<String> actual = Files
                .getPosixFilePermissions(target(file.path()))
                .stream()
                .map(Enum::name)
                .collect(Collectors.toSet());
            return actual.equals(Set.copyOf(expected));
        } catch (IOException | UnsupportedOperationException failure) {
            return false;
        }
    }

    private void cleanupStaging(List<FileRecord> files) {
        for (FileRecord file : files) {
            try {
                if (file.stagedPath().isPresent()) {
                    Path staged = privateTarget(file.stagedPath().orElseThrow());
                    if (file.newSha256().equals(actualHash(staged))) {
                        Files.deleteIfExists(staged);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // A private staged file is retained rather than hiding recovery.
            }
        }
    }

    private Map<String, Map<String, String>> expected(List<FileRecord> files) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (FileRecord file : files) {
            result.put(file.path(), Map.of("oldSha256", file.oldSha256(), "newSha256", file.newSha256()));
        }
        return result;
    }

    private void persistUnknown(Document document, String reason) {
        writeRecovery(
                new Document(document.id(), "UNKNOWN", document.lastKnownStep(), document.createdAt(), document.files(),
                        document.directories(), reason, document.prepared()));
    }

    private boolean writeRecovery(Document document) {
        try {
            write(document);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private void write(Document document) throws IOException {
        faults.hit(FaultPoint.PATCH_JOURNAL_WRITE, journalWriteIndex++);
        Path target = directory.resolve(document.id() + ".json");
        Path pending = Files.createTempFile(directory, ".journal-", ".tmp");
        try {
            byte[] encoded = CodeJson.write(document.toMap()).getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel =
                    FileChannel.open(pending, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            move(pending, target);
            if (document.prepared().isPresent()) forceDirectory(directory);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private Document read(Path journal) throws IOException {
        if (Files.isSymbolicLink(journal) || !Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Patch journal is not a regular original file");
        if (Files.size(journal) > MAX_JOURNAL_BYTES) {
            throw new IllegalArgumentException("Patch journal exceeds its byte limit");
        }
        byte[] encoded;
        try (var input = Files.newInputStream(journal, StandardOpenOption.READ)) {
            encoded = input.readNBytes(MAX_JOURNAL_BYTES + 1);
        }
        if (encoded.length > MAX_JOURNAL_BYTES) {
            throw new IllegalArgumentException("Patch journal exceeds its byte limit");
        }
        JsonNode root = CodeJson.object(new String(encoded, StandardCharsets.UTF_8));
        long schemaVersion = requiredLong(root, "schemaVersion");
        if (schemaVersion != 1) {
            throw new IllegalArgumentException("Unsupported patch journal schema version");
        }
        String id = CodeJson.requiredText(root, "id", 64);
        JournalKind kind = JournalKind.valueOf(CodeJson.requiredText(root, "kind", 32));
        var journalFields = new HashSet<>(Set.of("schemaVersion", "kind", "id", "state", "lastKnownStep",
                "createdAt", "files", "directories", "reason"));
        if (kind == JournalKind.PREPARED) journalFields.add("prepared");
        requireFields(root, journalFields);
        Optional<PreparedIdentity> prepared = Optional.empty();
        if (kind == JournalKind.PREPARED) {
            JsonNode original = root.get("prepared");
            requireFields(original, Set.of("occurrenceDigest", "preparedCallRef", "payloadDigest", "invocationDigest"));
            if (!id.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid prepared patch identity");
            }
            prepared = Optional.of(new PreparedIdentity(CodeJson.requiredText(original, "occurrenceDigest", 71),
                    CodeJson.requiredText(original, "preparedCallRef", 71), CodeJson.requiredText(original, "payloadDigest", 71),
                    CodeJson.requiredText(original, "invocationDigest", 71)));
            if (!prepared.orElseThrow().occurrenceDigest().equals("sha256:" + id))
                throw new IllegalArgumentException("Prepared occurrence identity mismatch");
        } else if (!id.matches("[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid immediate patch identity");
        }
        if (!journal.getFileName().toString().equals(id + ".json")) {
            throw new IllegalArgumentException("Journal identity mismatch");
        }
        JsonNode array = root.get("files");
        if (array == null || !array.isArray() || array.isEmpty() || array.size() > MAX_FILE_RECORDS) {
            throw new IllegalArgumentException("Patch journal files are missing");
        }
        List<FileRecord> files = new ArrayList<>();
        Set<String> pathsSeen = new HashSet<>();
        boolean uncommittedSeen = false;
        for (JsonNode file : array) {
            requireFields(file, Set.of("path", "stagedPath", "oldSha256", "newSha256",
                    "backup", "oldPermissions", "newPermissions", "committed"));
            Optional<ArtifactRef> backup = Optional.empty();
            JsonNode backupNode = file.get("backup");
            if (!backupNode.isNull()) {
                requireFields(backupNode, Set.of("id", "kind", "sizeBytes", "digest", "createdAt"));
                backup = Optional.of(ref(backupNode));
            }
            List<String> oldPermissions = permissionList(file.get("oldPermissions"));
            List<String> newPermissions = permissionList(file.get("newPermissions"));
            Optional<String> stagedPath = Optional.empty();
            JsonNode stagedNode = file.get("stagedPath");
            if (!stagedNode.isNull()) {
                if (!stagedNode.isString() || stagedNode.stringValue().isBlank()
                        || stagedNode.stringValue().length() > 8_192) {
                    throw new IllegalArgumentException("Invalid patch staging path");
                }
                stagedPath = Optional.of(stagedNode.stringValue());
            }
            FileRecord record = new FileRecord(CodeJson.requiredText(file, "path", 4_096), stagedPath,
                    CodeJson.requiredText(file, "oldSha256", 64), CodeJson.requiredText(file, "newSha256", 64), backup,
                    oldPermissions, newPermissions, requiredBoolean(file, "committed"));
            validate(record, kind == JournalKind.PREPARED, id, files.size());
            if (!pathsSeen.add(record.path())) {
                throw new IllegalArgumentException("Patch journal contains duplicate paths");
            }
            if (uncommittedSeen && record.committed()) {
                throw new IllegalArgumentException("Patch journal committed files are not a prefix");
            }
            uncommittedSeen |= !record.committed();
            files.add(record);
        }
        List<DirectoryRecord> directories = new ArrayList<>();
        JsonNode directoryArray = root.get("directories");
        if (!directoryArray.isArray() || directoryArray.size() > MAX_DIRECTORY_RECORDS) {
            throw new IllegalArgumentException("Patch journal directories must be an array");
        }
        Set<String> directoriesSeen = new HashSet<>();
        boolean directoryUncommittedSeen = false;
        int previousDepth = -1;
        for (JsonNode directoryNode : directoryArray) {
            requireFields(directoryNode, Set.of("path", "markerPath", "markerSha256", "committed"));
            DirectoryRecord directory = new DirectoryRecord(CodeJson.requiredText(directoryNode, "path", 4_096),
                    CodeJson.requiredText(directoryNode, "markerPath", 8_192),
                    CodeJson.requiredText(directoryNode, "markerSha256", 64),
                    requiredBoolean(directoryNode, "committed"));
            validate(directory);
            if (pathsSeen.contains(directory.path())) {
                throw new IllegalArgumentException("Patch journal path is both a file and directory");
            }
            String suffix = id + "-directory.marker";
            boolean expectedMarker = directory.markerPath().equals(directory.path() + "/.longo-patch-" + suffix);
            if (!expectedMarker
                    || !directory
                .markerSha256()
                .equals(CodeDigests.sha256(directoryMarkerBytes(id, directory.path())))) {
                throw new IllegalArgumentException(
                        "Patch journal directory ownership facts do not match its identity");
            }
            if (!directoriesSeen.add(directory.path())) {
                throw new IllegalArgumentException("Patch journal contains duplicate directories");
            }
            if (directoryUncommittedSeen && directory.committed()) {
                throw new IllegalArgumentException("Patch journal committed directories are not a prefix");
            }
            directoryUncommittedSeen |= !directory.committed();
            int depth = journalTarget(directory.path(), false).getNameCount();
            if (depth < previousDepth) {
                throw new IllegalArgumentException("Patch journal directories are not shallow-first");
            }
            previousDepth = depth;
            directories.add(directory);
        }
        if (prepared.isPresent()) {
            List<Map<String, Object>> changes = files.stream().map(file -> {
                var fields = new LinkedHashMap<String, Object>();
                fields.put("path", file.path());
                fields.put("before", PreparedFilePatch.imageIdentity(file.oldSha256(), file.oldPermissions()));
                fields.put("after", PreparedFilePatch.imageIdentity(file.newSha256(), file.newPermissions()));
                return (Map<String, Object>) fields;
            }).toList();
            String payload = PreparedFilePatch.metadataDigest(changes, directories.stream().map(DirectoryRecord::path).toList());
            if (!payload.equals(prepared.orElseThrow().payloadDigest()))
                throw new IllegalArgumentException("Prepared payload differs from original journal");
        }
        String state = CodeJson.requiredText(root, "state", 64);
        if (!Set
            .of("PATCH_CREATED", "FILES_VALIDATED", "STAGING_READY", "DIRECTORY_COMMITTED", "FILE_COMMITTED",
                    "VERIFYING", "COMPLETED", "ROLLBACK_STARTED", "ROLLED_BACK", "UNKNOWN")
            .contains(state)) {
            throw new IllegalArgumentException("Unknown patch journal state");
        }
        String createdAt = CodeJson.requiredText(root, "createdAt", 128);
        Instant.parse(createdAt);
        Document document = new Document(id, state, CodeJson.requiredText(root, "lastKnownStep", 128), createdAt, List.copyOf(files),
                List.copyOf(directories),
                journalReason(root), prepared);
        // Only unfinished immediate journals can authorize recovery writes. Prepared journals are
        // observed through guarded current-image reads, and closed history never authorizes replay.
        if (prepared.isEmpty() && !document.closed()) {
            for (FileRecord file : files) {
                target(file.path());
                file.stagedPath().ifPresent(this::privateTarget);
            }
            for (DirectoryRecord directory : directories) {
                target(directory.path());
                privateTarget(directory.markerPath());
            }
        }
        return document;
    }

    private void validate(FileRecord file, boolean exactPermissions, String journalId, int fileIndex) {
        Path target = journalTarget(file.path(), false);
        if (file.stagedPath().isPresent()) {
            Path staged = journalTarget(file.stagedPath().orElseThrow(), true);
            String stagedName = staged.getFileName().toString();
            String preparedName = journalId + "-" + fileIndex + ".tmp";
            boolean ownedName = exactPermissions
                    ? stagedName.equals(".longo-patch-" + preparedName)
                    : stagedName.startsWith(".longo-patch-")
                            && stagedName.endsWith(".tmp");
            if (!target.startsWith(staged.getParent()) || !ownedName) {
                throw new IllegalArgumentException("Invalid patch staging path");
            }
        }
        if (!validState(file.oldSha256()) || !validState(file.newSha256())) {
            throw new IllegalArgumentException("Invalid patch hash state");
        }
        if (file.oldSha256().equals(file.newSha256())
                && (!exactPermissions || file.oldPermissions().equals(file.newPermissions()))) {
            throw new IllegalArgumentException("Patch journal file has no state change");
        }
        if (!file.oldSha256().equals("absent")) {
            ArtifactRef backup = file.backup().orElseThrow(() ->
                    new IllegalArgumentException("Existing patch file lacks its rollback facts"));
            if (backup.kind() != ArtifactKind.PATCH_BACKUP || !backup.digest().equals(file.oldSha256())) {
                throw new IllegalArgumentException("Patch backup does not match the original file image");
            }
        } else if (file.backup().isPresent() || !file.oldPermissions().isEmpty()) {
            throw new IllegalArgumentException("Created patch file has invalid rollback facts");
        }
        if (file.newSha256().equals("absent")) {
            if (file.stagedPath().isPresent() || !file.newPermissions().isEmpty()) {
                throw new IllegalArgumentException("Deleted patch file has invalid new state");
            }
        } else if (file.stagedPath().isEmpty()) {
            throw new IllegalArgumentException("Written patch file lacks a staging path");
        }
        for (String permission : file.oldPermissions()) {
            PosixFilePermission.valueOf(permission);
        }
        for (String permission : file.newPermissions()) {
            PosixFilePermission.valueOf(permission);
        }
    }

    private void validate(DirectoryRecord directory) {
        Path path = journalTarget(directory.path(), false);
        Path marker = journalTarget(directory.markerPath(), true);
        if (!marker.getParent().equals(path) || !directory.markerSha256().matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid patch directory marker");
        }
    }

    private static boolean validState(String value) {
        return value.equals("absent") || value.matches("[a-f0-9]{64}");
    }

    private static List<String> permissionList(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new IllegalArgumentException("Patch journal permissions must be an array");
        }
        if (node.size() > PosixFilePermission.values().length) {
            throw new IllegalArgumentException("Patch journal has too many permissions");
        }
        List<String> permissions = new ArrayList<>();
        node.forEach(value -> {
            if (!value.isString()) {
                throw new IllegalArgumentException("Patch journal permission must be text");
            }
            permissions.add(value.stringValue());
        });
        if (new HashSet<>(permissions).size() != permissions.size()) {
            throw new IllegalArgumentException("Patch journal permissions contain duplicates");
        }
        return List.copyOf(permissions);
    }

    private static ArtifactRef ref(JsonNode node) {
        return new ArtifactRef(CodeJson.requiredText(node, "id", 64),
                ArtifactKind.valueOf(CodeJson.requiredText(node, "kind", 64)), requiredLong(node, "sizeBytes"),
                CodeJson.requiredText(node, "digest", 64), Instant.parse(CodeJson.requiredText(node, "createdAt", 128)));
    }

    private static void requireFields(JsonNode node, Set<String> expected) {
        if (node == null || !node.isObject()
                || !node.properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet()).equals(expected)) {
            throw new IllegalArgumentException("Invalid patch journal fields");
        }
    }

    private static String journalReason(JsonNode node) {
        JsonNode reason = node.get("reason");
        if (!reason.isString()) throw new IllegalArgumentException("Patch journal reason must be text");
        return reason.stringValue();
    }

    private static boolean requiredBoolean(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isBoolean()) {
            throw new IllegalArgumentException(field + " must be boolean");
        }
        return value.booleanValue();
    }

    private static long requiredLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new IllegalArgumentException(field + " must be non-negative");
        }
        return value.longValue();
    }

    private static Map<String, Object> refMap(ArtifactRef ref) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", ref.id());
        result.put("kind", ref.kind().name());
        result.put("sizeBytes", ref.sizeBytes());
        result.put("digest", ref.digest());
        result.put("createdAt", ref.createdAt().toString());
        return result;
    }

    private static byte[] directoryMarkerBytes(String operationId, String directory) {
        return ("longo-patch-directory\n" + operationId + "\n" + directory + "\n")
            .getBytes(StandardCharsets.UTF_8);
    }

    private static void restorePermissions(Path path, List<String> permissions) throws IOException {
        if (permissions.isEmpty()) {
            return;
        }
        try {
            Files.setPosixFilePermissions(path,
                    permissions.stream().map(PosixFilePermission::valueOf).collect(Collectors.toSet()));
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("POSIX patch permissions cannot be restored", unsupported);
        }
    }

    private static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void moveNew(Path source, Path target) throws IOException {
        Files.move(source, target);
    }

    record FileSeed(String relativePath, byte[] originalBytes, String oldSha256, String newSha256, Optional<Path> staged,
            Set<PosixFilePermission> oldPermissions, Set<PosixFilePermission> newPermissions) {
        FileSeed {
            originalBytes = originalBytes.clone();
            oldPermissions = Set.copyOf(oldPermissions);
            newPermissions = Set.copyOf(newPermissions);
        }

        @Override
        public byte[] originalBytes() {
            return originalBytes.clone();
        }
    }

    final class Operation {
        private Document document;

        private Operation(Document document) {
            this.document = document;
        }

        void claimDirectory(int index) throws IOException {
            DirectoryRecord directory = document.directories().get(index);
            Path marker = privateTarget(directory.markerPath());
            byte[] content = directoryMarkerBytes(document.id(), directory.path());
            Files.write(marker, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            if (!directory.markerSha256().equals(actualHash(marker))) {
                throw new IOException("Patch directory marker could not be verified");
            }
        }

        void releaseDirectory(int index) throws IOException {
            DirectoryRecord directory = document.directories().get(index);
            Path marker = privateTarget(directory.markerPath());
            if (!directory.markerSha256().equals(actualHash(marker))) {
                throw new IOException("Patch directory ownership marker changed");
            }
            Files.delete(marker);
        }

        void directoryCommitted(int index) throws IOException {
            List<DirectoryRecord> directories = new ArrayList<>(document.directories());
            directories.set(index, directories.get(index).committedCopy());
            document = new Document(document.id(), "DIRECTORY_COMMITTED", "DIRECTORY_" + (index + 1) + "_COMMITTED",
                    document.createdAt(), document.files(), List.copyOf(directories), "", document.prepared());
            write(document);
        }

        void fileCommitted(int index) throws IOException {
            List<FileRecord> files = new ArrayList<>(document.files());
            files.set(index, files.get(index).committedCopy());
            document = new Document(document.id(), "FILE_COMMITTED", "FILE_" + (index + 1) + "_COMMITTED",
                    document.createdAt(), List.copyOf(files), document.directories(), "", document.prepared());
            write(document);
        }

        void verifying() throws IOException {
            document = document.withState("VERIFYING", "VERIFYING");
            write(document);
        }

        void completed() throws IOException {
            document = document.withState("COMPLETED", "COMPLETED");
            write(document);
            cleanupDirectoryMarkers(document.directories(), false);
        }

        void rollbackStarted() throws IOException {
            document = document.withState("ROLLBACK_STARTED", "ROLLBACK_STARTED");
            write(document);
        }

        void rolledBack() throws IOException {
            document = document.withState("ROLLED_BACK", "ROLLBACK_COMPLETED");
            write(document);
        }

        void unknown(String reason) {
            document = new Document(document.id(), "UNKNOWN", document.lastKnownStep(), document.createdAt(),
                    document.files(), document.directories(), reason, document.prepared());
            writeRecovery(document);
        }
    }

    private record FileRecord(String path, Optional<String> stagedPath, String oldSha256, String newSha256,
            Optional<ArtifactRef> backup, List<String> oldPermissions, List<String> newPermissions, boolean committed) {
        private FileRecord committedCopy() {
            return new FileRecord(path, stagedPath, oldSha256, newSha256, backup, oldPermissions, newPermissions, true);
        }

        private Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("path", path);
            result.put("stagedPath", stagedPath.orElse(null));
            result.put("oldSha256", oldSha256);
            result.put("newSha256", newSha256);
            result.put("backup", backup.map(PatchJournal::refMap).orElse(null));
            result.put("oldPermissions", oldPermissions);
            result.put("newPermissions", newPermissions);
            result.put("committed", committed);
            return result;
        }
    }

    private record DirectoryRecord(String path, String markerPath, String markerSha256, boolean committed) {
        private DirectoryRecord committedCopy() {
            return new DirectoryRecord(path, markerPath, markerSha256, true);
        }

        private Map<String, Object> toMap() {
            return Map.of("path", path, "markerPath", markerPath, "markerSha256", markerSha256, "committed", committed);
        }
    }

    private enum JournalKind { IMMEDIATE, PREPARED }

    private record Document(String id, String state, String lastKnownStep, String createdAt, List<FileRecord> files,
            List<DirectoryRecord> directories, String reason, Optional<PreparedIdentity> prepared) {
        private Document(String id, String state, String lastKnownStep, String createdAt, List<FileRecord> files,
                List<DirectoryRecord> directories, String reason) {
            this(id, state, lastKnownStep, createdAt, files, directories, reason, Optional.empty());
        }

        private boolean closed() {
            return state.equals("COMPLETED") || state.equals("ROLLED_BACK");
        }

        private Document withState(String newState, String step) {
            return new Document(id, newState, step, createdAt, files, directories, "", prepared);
        }

        private Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("schemaVersion", 1);
            result.put("kind", prepared.isPresent() ? JournalKind.PREPARED.name() : JournalKind.IMMEDIATE.name());
            result.put("id", id);
            result.put("state", state);
            result.put("lastKnownStep", lastKnownStep);
            result.put("createdAt", createdAt);
            result.put("files", files.stream().map(FileRecord::toMap).toList());
            result.put("directories", directories.stream().map(DirectoryRecord::toMap).toList());
            result.put("reason", reason);
            prepared.ifPresent(value -> result.put("prepared", value.fields()));
            return result;
        }
    }

    public record RecoveryReport(String operationId, String state, String lastKnownStep, List<String> affectedFiles,
            Map<String, Map<String, String>> expectedHashes, Map<String, String> actualHashes, String reason) {
        private static RecoveryReport unknown(String operationId, String lastKnownStep, List<String> affectedFiles,
                Map<String, String> actualHashes, String reason) {
            return new RecoveryReport(operationId, "UNKNOWN", lastKnownStep, List.copyOf(affectedFiles), Map.of(),
                    Map.copyOf(actualHashes), reason);
        }

        private RecoveryReport withExpected(Map<String, Map<String, String>> expected) {
            return new RecoveryReport(operationId, state, lastKnownStep, affectedFiles, expected, actualHashes, reason);
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("operationId", operationId);
            result.put("state", state);
            result.put("lastKnownStep", lastKnownStep);
            result.put("affectedFiles", affectedFiles);
            result.put("expectedHashes", expectedHashes);
            result.put("actualHashes", actualHashes);
            result.put("reason", reason);
            return result;
        }
    }
}
