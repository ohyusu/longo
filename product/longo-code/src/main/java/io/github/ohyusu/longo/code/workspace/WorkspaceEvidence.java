package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe product evidence; it is intentionally private to this module.
 */
public final class WorkspaceEvidence {
    private static final int MAX_GIT_OUTPUT_BYTES = 1_048_576;
    private static final int MAX_REPOSITORY_DISCOVERY_ANCESTORS = 128;
    private static final int MAX_DIRTY_PATHS = 256;
    private static final int MAX_FILE_RECORDS = 4_096;
    private static final int MAX_COMMAND_RECORDS = 256;
    private static final int MAX_TREE_FILES = 20_000;
    private static final long MAX_TREE_BYTES = 256L * 1_024 * 1_024;
    private static final int MAX_DIFF_TEXT_FILE_BYTES = 512 * 1_024;
    private static final long MAX_BASELINE_TEXT_BYTES = 32L * 1_024 * 1_024;
    private final Instant startedAt;
    private final String root;
    private final GitState baseline;
    private final Map<String, Object> project;
    private final TreeSnapshot baselineTree;
    private final Map<String, String> baselineText;
    private final Path artifactDirectory;
    private final RepositoryOwnership repositoryOwnership;
    private final Map<String, String> observedFiles = new LinkedHashMap<>();
    private final Set<String> explicitlyChangedFiles = new LinkedHashSet<>();
    // A missing scan entry is not a creation receipt. Only journaled, committed creates
    // and moves may authorize deleting a task-created file on a later undo.
    private final Map<String, String> creations = new LinkedHashMap<>();
    private final List<Map<String, Object>> commands = new ArrayList<>();
    private List<Map<String, Object>> patchRecovery = List.of();
    private boolean observedFilesTruncated;
    private boolean commandsTruncated;
    private String verifiedWorkspaceDigest;
    private String verifiedCommandDigest;
    private String verifiedKind;
    private List<String> verifiedScopePaths = List.of();
    private WorkspaceEvidenceCheckpoint checkpoint;
    private io.github.ohyusu.longo.code.execution.TrustedVerifierSpec trustedVerifierSpec;

    /** Private complete verifier channel; excluded from checkpoints, snapshots and public evidence. */
    public synchronized void retainVerifierSpec(io.github.ohyusu.longo.code.execution.TrustedVerifierSpec spec) {
        trustedVerifierSpec = Objects.requireNonNull(spec);
    }

    public synchronized Optional<io.github.ohyusu.longo.code.execution.TrustedVerifierSpec> trustedVerifierSpec(String acceptedCommandDigest) {
        return Optional.ofNullable(trustedVerifierSpec)
            .filter(spec -> spec.originalCommandDigest().equals(acceptedCommandDigest) && !laterVerificationFailed());
    }

    private WorkspaceEvidence(Instant startedAt, String root, GitState baseline, Map<String, Object> project,
            TreeSnapshot baselineTree, Map<String, String> baselineText, Path artifactDirectory,
            RepositoryOwnership repositoryOwnership) {
        this.startedAt = startedAt;
        this.root = root;
        this.baseline = baseline;
        this.project = Map.copyOf(project);
        this.baselineTree = baselineTree;
        this.baselineText = Map.copyOf(baselineText);
        this.artifactDirectory = artifactDirectory;
        this.repositoryOwnership = repositoryOwnership;
    }

    public static WorkspaceEvidence capture(WorkspacePaths paths) {
        return capture(paths, null, FaultInjector.NONE);
    }

    public static WorkspaceEvidence capture(WorkspacePaths paths, Path artifactDirectory, FaultInjector faults) {
        RepositoryOwnership ownership = RepositoryOwnership.capture(paths.root());
        TreeSnapshot tree = captureTree(paths, artifactDirectory, faults, Set.of(), ownership);
        return new WorkspaceEvidence(Instant.now(), paths.root().toString(), GitState.capture(paths.root()),
                ProjectBaseline.capture(paths.root()), tree, captureBaselineText(paths, tree), artifactDirectory,
                ownership);
    }

    static WorkspaceEvidence restore(WorkspaceEvidenceCheckpoint.State state, Path artifactDirectory) {
        var git = state.baseline();
        var tree = state.baselineTree();
        var ownership = state.ownership();
        WorkspaceEvidence evidence = new WorkspaceEvidence(Instant.parse(state.startedAt()), state.root(),
                new GitState(git.repository(), Optional.ofNullable(git.head()), git.dirtyPaths(),
                        git.dirtyPathsTruncated(), git.dirtyKnown(), Optional.ofNullable(git.unavailableReason())),
                state.project(),
                new TreeSnapshot(tree.digest(), tree.complete(), tree.files(), tree.bytes(), tree.unavailableReason(),
                        Instant.parse(tree.capturedAt()), tree.fileDigests(), tree.fileMetadata(), tree.excluded()), state.baselineText(), artifactDirectory,
                new RepositoryOwnership(ownership.repository(), ownership.complete(), new TreeSet<>(ownership.tracked())));
        evidence.observedFiles.putAll(state.observedFiles());
        evidence.explicitlyChangedFiles.addAll(state.explicitlyChangedFiles());
        evidence.creations.putAll(state.creations());
        evidence.commands.addAll(state.commands());
        evidence.patchRecovery = List.copyOf(state.patchRecovery());
        evidence.observedFilesTruncated = state.observedFilesTruncated();
        evidence.commandsTruncated = state.commandsTruncated();
        evidence.verifiedWorkspaceDigest = state.verifiedWorkspaceDigest();
        evidence.verifiedCommandDigest = state.verifiedCommandDigest();
        evidence.verifiedKind = state.verifiedKind();
        evidence.verifiedScopePaths = List.copyOf(state.verifiedScopePaths());
        return evidence;
    }

    synchronized WorkspaceEvidenceCheckpoint.State persistentState() {
        return new WorkspaceEvidenceCheckpoint.State(3, startedAt.toString(), root,
                new WorkspaceEvidenceCheckpoint.Git(baseline.repository(), baseline.head().orElse(null),
                        baseline.dirtyPaths(), baseline.dirtyPathsTruncated(), baseline.dirtyKnown(),
                        baseline.unavailableReason().orElse(null)), project,
                new WorkspaceEvidenceCheckpoint.Tree(baselineTree.digest(), baselineTree.complete(),
                        baselineTree.files(), baselineTree.bytes(), baselineTree.unavailableReason(),
                        baselineTree.capturedAt().toString(), baselineTree.fileDigests(), baselineTree.fileMetadata(), baselineTree.excluded()), baselineText,
                new WorkspaceEvidenceCheckpoint.Ownership(repositoryOwnership.repository(),
                        repositoryOwnership.complete(), List.copyOf(repositoryOwnership.tracked())),
                Map.copyOf(observedFiles), List.copyOf(explicitlyChangedFiles), List.copyOf(commands), patchRecovery,
                observedFilesTruncated, commandsTruncated, verifiedWorkspaceDigest, verifiedCommandDigest, verifiedKind,
                verifiedScopePaths, Map.copyOf(creations));
    }

    synchronized void attachCheckpoint(WorkspaceEvidenceCheckpoint value) {
        checkpoint = value;
    }

    private void persist() {
        if (checkpoint != null) {
            try {
                checkpoint.write(persistentState());
            } catch (IOException failure) {
                throw new UncheckedIOException("Workspace evidence checkpoint could not be durably published", failure);
            }
        }
    }

    public synchronized void observed(String path, String sha256) {
        if (observedFiles.containsKey(path) || observedFiles.size() < MAX_FILE_RECORDS) {
            observedFiles.put(path, sha256);
        } else {
            observedFilesTruncated = true;
        }
    }

    synchronized void committedPatch(String path, String before, String after) {
        if (after.equals("absent")) {
            creations.remove(path);
        } else if (before.equals("absent") || before.equals(creations.get(path))) {
            if (creations.containsKey(path) || creations.size() < MAX_FILE_RECORDS) creations.put(path, after);
        } else {
            creations.remove(path);
        }
    }

    synchronized boolean created(String path, String digest) {
        return digest.equals(creations.get(path));
    }

    public synchronized void changed(String path, String sha256) {
        observed(path, sha256);
        explicitlyChangedFiles.add(path);
        persist();
    }

    public synchronized void command(Map<String, Object> command) {
        addCommand(command);
        persist();
    }

    /** Retains an exact original attempt before dispatch. A retained attempt is never restarted. @hidden */
    public synchronized void beginPreparedCommand(
            io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedIdentity identity) {
        if (checkpoint == null || commands.size() >= MAX_COMMAND_RECORDS)
            throw new IllegalStateException("Durable command evidence capacity is unavailable");
        for (var command : commands) {
            if (!(command.get("preparedCommand") instanceof Map<?, ?> value)) continue;
            var prior = io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation.read(value);
            if (prior.occurrenceDigest().equals(identity.occurrenceDigest()))
                throw new IllegalStateException("Original command already has a retained attempt");
        }
        var started = new io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation(
                identity.occurrenceDigest(), identity.preparedCallRef(), identity.commandDigest(), "STARTED", Optional.empty(), false);
        commands.add(Map.of("preparedCommand", started.checkpointFields()));
        persist();
    }

    /** Completes the same retained row; a failed checkpoint leaves the original attempt uncertain. @hidden */
    public synchronized void finishPreparedCommand(
            io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation observation,
            Map<String, Object> evidence) {
        if (checkpoint == null || !observation.checkpointState().equals("FINISHED"))
            throw new IllegalStateException("Original command completion is unavailable");
        for (int index = 0; index < commands.size(); index++) {
            var command = commands.get(index);
            if (!(command.get("preparedCommand") instanceof Map<?, ?> value)) continue;
            var prior = io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation.read(value);
            if (!prior.occurrenceDigest().equals(observation.occurrenceDigest())) continue;
            if (!prior.identity().equals(observation.identity()) || !prior.checkpointState().equals("STARTED"))
                throw new IllegalStateException("Original command completion conflicts");
            var retained = new LinkedHashMap<String, Object>(evidence);
            retained.put("preparedCommand", observation.checkpointFields());
            commands.set(index, Map.copyOf(retained));
            persist();
            return;
        }
        throw new IllegalStateException("Original command attempt is missing");
    }

    private void addCommand(Map<String, Object> command) {
        if (commands.size() < MAX_COMMAND_RECORDS) {
            commands.add(Map.copyOf(command));
        } else {
            commandsTruncated = true;
        }
    }

    public synchronized void patchRecovery(List<PatchJournal.RecoveryReport> reports) {
        if (checkpoint == null || !reports.isEmpty()) {
            patchRecovery = reports.stream().map(PatchJournal.RecoveryReport::toMap).toList();
            persist();
        }
    }

    public synchronized void command(Map<String, Object> command, TreeSnapshot settledWorkspace, boolean verification,
            String commandDigest, String verificationKind, List<String> verificationScopePaths) {
        addCommand(command);
        if (verification && settledWorkspace.complete()) {
            verifiedWorkspaceDigest = settledWorkspace.digest();
            verifiedCommandDigest = commandDigest;
            verifiedKind = verificationKind;
            verifiedScopePaths = List.copyOf(verificationScopePaths);
        }
        persist();
    }

    public String baselineJson() {
        return CodeJson.write(baselineMap());
    }

    public String projectBuildSystem() {
        return String.valueOf(project.get("buildSystem"));
    }

    public synchronized String snapshotJson(WorkspacePaths paths) {
        ProductSnapshot snapshot = productSnapshot(paths);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("baseline", baselineMap());
        result.put("observedFiles", new LinkedHashMap<>(observedFiles));
        result.put("observedFilesTruncated", observedFilesTruncated);
        result.put("changedFiles", snapshot.changedFiles());
        result.put("changedFilesTruncated", snapshot.changedFilesTruncated());
        result.put("commands", snapshot.commands());
        result.put("commandsTruncated", snapshot.commandsTruncated());
        result.put("patchRecovery", snapshot.patchRecovery());
        result.put("currentGit", GitState.capture(paths.root()).toMap());
        result.put("currentTree", snapshot.currentTree().toMap());
        result.put("verification",
                Map.of("commandDigest", snapshot.verifiedCommandDigest(), "kind", snapshot.verifiedKind(), "scopePaths",
                        snapshot.verifiedScopePaths(), "workspaceDigest", snapshot.verifiedWorkspaceDigest(), "relation",
                        snapshot.verificationRelation()));
        return CodeJson.write(result);
    }

    public synchronized ProductSnapshot productSnapshot(WorkspacePaths paths) {
        TreeSnapshot current =
                captureTree(paths, artifactDirectory, FaultInjector.NONE, explicitlyChangedFiles, repositoryOwnership);
        ChangeDiff changes = changeDiff(current);
        boolean verificationAvailable = verifiedWorkspaceDigest != null && !laterVerificationFailed();
        String verificationRelation;
        if (!verificationAvailable) {
            verificationRelation = "NONE";
        } else if (!current.complete()) {
            verificationRelation = "UNKNOWN";
        } else if (verifiedWorkspaceDigest.equals(current.digest())) {
            verificationRelation = "CURRENT";
        } else {
            verificationRelation = "STALE";
        }
        return new ProductSnapshot(changes.files(), changes.truncated(), List.copyOf(commands), commandsTruncated,
                List.copyOf(patchRecovery), current, verificationAvailable ? verifiedWorkspaceDigest : "",
                verificationAvailable ? verifiedCommandDigest : "", verificationAvailable ? verifiedKind : "NONE",
                verificationAvailable ? verifiedScopePaths : List.of(), verificationRelation, changes.unlistedChangeObserved());
    }


    /**
     * Derives current eligibility from retained occurrence order. A later settled validation
     * failure in an overlapping scope supersedes the selected success; the original success
     * remains evidence. Updating an older prepared occurrence cannot override a newer success.
     */
    private boolean laterVerificationFailed() {
        if (verifiedCommandDigest == null) {
            return false;
        }
        boolean selectedSuccessSeen = false;
        boolean failed = false;
        for (Map<String, Object> command : commands) {
            if (!(command.get("verification") instanceof Map<?, ?> verification)) {
                continue;
            }
            if (verifiedCommandDigest.equals(command.get("commandDigest"))
                    && Boolean.TRUE.equals(verification.get("accepted"))) {
                selectedSuccessSeen = true;
                failed = false;
                continue;
            }
            if (!selectedSuccessSeen || !Boolean.TRUE.equals(verification.get("candidate"))
                    || !(command.get("exitCode") instanceof Number exitCode)
                    || !(command.get("settlement") instanceof Map<?, ?> settlement)
                    || !"SETTLED".equals(settlement.get("stage"))) {
                continue;
            }
            Object reason = verification.get("reasonCode");
            boolean failedCommand = exitCode.intValue() != 0 && ("RECOGNIZED_VALIDATION_COMMAND".equals(reason)
                    || "VALIDATION_PARTIAL_TEST_SELECTION".equals(reason));
            if (!failedCommand && !"MAVEN_FAILSAFE_TEST_FAILURE".equals(reason)) {
                continue;
            }
            if (verification.get("scopePaths") instanceof List<?> scopes) {
                for (Object scope : scopes) {
                    if (scope instanceof String path && verifiedScopePaths.stream().anyMatch(accepted ->
                            accepted.equals(".") || path.equals(".") || accepted.equals(path)
                                    || accepted.startsWith(path + "/") || path.startsWith(accepted + "/"))) {
                        failed = true;
                        break;
                    }
                }
            }
        }
        return failed;
    }

    public synchronized TreeSnapshot openingTreeSnapshot() {
        return baselineTree;
    }

    public synchronized Map<String, String> openingFileStates(Iterable<String> paths) {
        Map<String, String> states = new LinkedHashMap<>();
        for (String path : paths) {
            String digest = baselineTree.fileDigests().get(path);
            states.put(path, digest == null ? "absent" : digest);
        }
        return Map.copyOf(states);
    }

    public synchronized Optional<String> openingText(String path) {
        return Optional.ofNullable(baselineText.get(path));
    }

    private static Map<String, String> captureBaselineText(WorkspacePaths paths, TreeSnapshot tree) {
        Map<String, String> captured = new LinkedHashMap<>();
        long retained = 0;
        for (Map.Entry<String, String> entry : tree.fileDigests().entrySet()) {
            try {
                Path file = paths.resolve(entry.getKey());
                paths.rejectSymlinks(file);
                long size = Files.size(file);
                if (size > MAX_DIFF_TEXT_FILE_BYTES || size > MAX_BASELINE_TEXT_BYTES - retained) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(file);
                if (bytes.length != size || !CodeDigests.sha256(bytes).equals(entry.getValue())) {
                    continue;
                }
                String text = strictDisplayText(bytes);
                if (text == null) {
                    continue;
                }
                captured.put(entry.getKey(), text);
                retained += bytes.length;
            } catch (IOException | IllegalArgumentException ignored) {
                // Digest evidence remains authoritative; patch content is optional.
            }
        }
        return Map.copyOf(captured);
    }

    public static String strictDisplayText(byte[] bytes) {
        final String text;
        try {
            text = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException invalidUtf8) {
            return null;
        }
        for (int offset = 0; offset < text.length(); ) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((Character.isISOControl(codePoint) && codePoint != '\n' && codePoint != '\r' && codePoint != '\t')
                    || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR) {
                return null;
            }
        }
        return text;
    }

    private ChangeDiff changeDiff(TreeSnapshot current) {
        Map<String, String> changed = new LinkedHashMap<>();
        boolean truncated = !baselineTree.complete() || !current.complete();
        boolean unlistedChangeObserved = false;
        TreeSet<String> paths = new TreeSet<>(baselineTree.fileDigests().keySet());
        paths.addAll(current.fileDigests().keySet());
        paths.addAll(explicitlyChangedFiles);
        for (String path : paths) {
            String before = baselineTree.fileDigests().get(path);
            String after = current.fileDigests().get(path);
            // An incomplete inventory cannot attest that an unlisted path was absent.
            if ((before == null && !baselineTree.complete()) || (after == null && !current.complete())) {
                continue;
            }
            if ((before == null && baselineTree.excludes(path)) || (after == null && current.excludes(path))) {
                // Filters changed the inventory. Never export a guessed addition/deletion or
                // publish the contents of an existing file newly revealed by an ignore edit.
                truncated = true;
                unlistedChangeObserved = true;
                continue;
            }
            if (before != null && after != null
                    && !baselineTree.fileMetadata().get(path).equals(current.fileMetadata().get(path))) {
                // Content diff entries do not represent changes to file kind or permissions.
                truncated = true;
                unlistedChangeObserved = true;
            }
            if (Objects.equals(before, after)) {
                continue;
            }
            if (!WorkspacePaths.canPublishChangePath(path)) {
                // Retain the native tree fact, but do not export an invalid portable Diff path.
                truncated = true;
                unlistedChangeObserved = true;
                continue;
            }
            if (changed.size() >= MAX_FILE_RECORDS) {
                truncated = true;
                unlistedChangeObserved = true;
                break;
            }
            changed.put(path, after == null ? "absent" : after);
        }
        return new ChangeDiff(Map.copyOf(changed), truncated, unlistedChangeObserved);
    }

    private Map<String, Object> baselineMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("root", root);
        result.put("startedAt", startedAt.toString());
        result.put("git", baseline.toMap());
        result.put("project", project);
        result.put("tree", baselineTree.toMap());
        return result;
    }

    public static TreeSnapshot captureTree(WorkspacePaths paths, Path artifactDirectory, FaultInjector faults) {
        return captureTree(paths, artifactDirectory, faults, Set.of(), RepositoryOwnership.capture(paths.root()));
    }

    private static TreeSnapshot captureTree(WorkspacePaths paths, Path artifactDirectory, FaultInjector faults,
            Set<String> explicitlyChangedFiles, RepositoryOwnership ownership) {
        try {
            faults.hit(FaultPoint.WORKSPACE_CAPTURE, 0);
            List<PathFact> files = new ArrayList<>();
            Set<String> excluded = new LinkedHashSet<>();
            boolean[] complete = {true};
            String[] reason = {""};
            int[] entries = {0};
            WorkspaceIgnoreSnapshot rootIgnore = WorkspaceIgnoreSnapshot.open(paths.root(), paths.root());
            Set<String> explicit = Set.copyOf(explicitlyChangedFiles);
            Map<Path, WorkspaceIgnoreSnapshot> ignoreByDirectory = new HashMap<>();
            ignoreByDirectory.put(paths.root(), rootIgnore);
            Files.walkFileTree(paths.root(), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (!directory.equals(paths.root())) {
                        WorkspaceIgnoreSnapshot parentIgnore = ignoreByDirectory.get(directory.getParent());
                        if (parentIgnore == null) {
                            complete[0] = false;
                            reason[0] = "workspace ignore ancestry unavailable";
                            return FileVisitResult.TERMINATE;
                        }
                        String relative = paths.relative(directory);
                        boolean owned = ownership.ownsUnder(relative) || ownsUnder(explicit, relative);
                        if (isArtifactDirectory(directory, artifactDirectory) || vcsDirectory(directory)
                                || (!owned && ownership.canFilterUnownedPaths() && parentIgnore.ignores(directory, true))
                                || skipConventionalDirectory(directory, ownership, owned)) {
                            exclude(excluded, relative);
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        ignoreByDirectory.put(directory, parentIgnore.descend(directory));
                    }
                    if (!directory.equals(paths.root()) && ++entries[0] > MAX_TREE_FILES) {
                        complete[0] = false;
                        reason[0] = "path limit exceeded";
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    WorkspaceIgnoreSnapshot ignore = ignoreByDirectory.get(file.getParent());
                    if (ignore == null) {
                        complete[0] = false;
                        reason[0] = "workspace ignore ancestry unavailable";
                        return FileVisitResult.TERMINATE;
                    }
                    String relative = paths.relative(file);
                    boolean owned = ownership.owns(relative) || explicit.contains(relative);
                    if ((!owned && ownership.canFilterUnownedPaths() && ignore.ignores(file, false))
                            || (!owned && conventionalBuildPath(relative) && ownership.canFilterUnownedPaths())) {
                        exclude(excluded, relative);
                        return FileVisitResult.CONTINUE;
                    }
                    if (++entries[0] > MAX_TREE_FILES) {
                        complete[0] = false;
                        reason[0] = "path limit exceeded";
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attributes.isRegularFile() && !attributes.isSymbolicLink()) {
                        complete[0] = false;
                        reason[0] = "special workspace path cannot be hashed";
                        return FileVisitResult.CONTINUE;
                    }
                    try {
                        files.add(new PathFact(file, relative, fileMetadata(file, attributes), attributes.size(),
                                attributes.lastModifiedTime(), attributes.fileKey()));
                    } catch (IOException unreadable) {
                        complete[0] = false;
                        reason[0] = "workspace metadata unreadable";
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) {
                    if (!directory.equals(paths.root())) {
                        ignoreByDirectory.remove(directory);
                    }
                    if (failure != null) {
                        complete[0] = false;
                        reason[0] = "workspace path unreadable";
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    complete[0] = false;
                    reason[0] = "workspace path unreadable";
                    return FileVisitResult.CONTINUE;
                }
            });
            if (!"COMPLETE".equals(rootIgnore.facts().get("coverage"))) {
                complete[0] = false;
                reason[0] = "workspace ignore snapshot incomplete";
            }
            files.sort(Comparator.comparing(PathFact::relative));
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            update(digest, "compileflow-workspace-tree-v2");
            Map<String, String> fileDigests = new LinkedHashMap<>();
            Map<String, FileMetadata> metadata = new LinkedHashMap<>();
            long bytes = 0;
            int hashedFiles = 0;
            for (PathFact file : files) {
                String fingerprint;
                BasicFileAttributes before;
                try {
                    before = Files.readAttributes(file.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!sameFile(file, before) || !file.metadata().equals(fileMetadata(file.path(), before))) {
                        complete[0] = false;
                        reason[0] = "workspace path changed while hashing";
                        continue;
                    }
                } catch (IOException unreadable) {
                    complete[0] = false;
                    reason[0] = "workspace path unreadable";
                    continue;
                }
                if (file.metadata().kind() == FileKind.SYMBOLIC_LINK) {
                    try {
                        MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
                        update(fileDigest, "symlink");
                        update(fileDigest, Files.readSymbolicLink(file.path()).toString());
                        BasicFileAttributes after =
                                Files.readAttributes(file.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (!sameFile(before, after) || !file.metadata().equals(fileMetadata(file.path(), after))) {
                            complete[0] = false;
                            reason[0] = "symbolic link changed while hashing";
                            continue;
                        }
                        fingerprint = HexFormat.of().formatHex(fileDigest.digest());
                    } catch (IOException unreadable) {
                        complete[0] = false;
                        reason[0] = "symbolic link target unreadable";
                        continue;
                    }
                } else if (!before.isRegularFile()) {
                    complete[0] = false;
                    reason[0] = "special workspace path cannot be hashed";
                    continue;
                } else {
                    MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
                    try (SeekableByteChannel input =
                            Files.newByteChannel(file.path(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                        long size = input.size();
                        if (size > MAX_TREE_BYTES - bytes) {
                            complete[0] = false;
                            reason[0] = "byte limit exceeded";
                            break;
                        }
                        ByteBuffer buffer = ByteBuffer.allocate(8_192);
                        long readBytes = 0;
                        int read;
                        while ((read = input.read(buffer)) >= 0) {
                            if (read == 0) {
                                continue;
                            }
                            readBytes += read;
                            if (readBytes > size || readBytes > MAX_TREE_BYTES - bytes) {
                                complete[0] = false;
                                reason[0] = "workspace file changed while hashing";
                                break;
                            }
                            buffer.flip();
                            fileDigest.update(buffer);
                            buffer.clear();
                        }
                        if (!complete[0]) {
                            break;
                        }
                        BasicFileAttributes after =
                                Files.readAttributes(file.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (readBytes != size || input.size() != size || !sameFile(before, after)
                                || !file.metadata().equals(fileMetadata(file.path(), after))) {
                            complete[0] = false;
                            reason[0] = "workspace file changed while hashing";
                            break;
                        }
                        bytes += size;
                    } catch (IOException unreadable) {
                        complete[0] = false;
                        reason[0] = "workspace file unreadable";
                        continue;
                    }
                    fingerprint = HexFormat.of().formatHex(fileDigest.digest());
                }
                fileDigests.put(file.relative(), fingerprint);
                metadata.put(file.relative(), file.metadata());
                update(digest, file.relative());
                update(digest, file.metadata().kind().name());
                update(digest, file.metadata().posixPermissions());
                update(digest, fingerprint);
                hashedFiles++;
            }
            update(digest, complete[0] ? "complete" : "partial");
            return new TreeSnapshot(HexFormat.of().formatHex(digest.digest()), complete[0], hashedFiles, bytes,
                    reason[0], Instant.now(), fileDigests, metadata, excluded);
        } catch (IOException | NoSuchAlgorithmException failure) {
            return new TreeSnapshot("", false, 0, 0, failure.getClass().getSimpleName(), Instant.now(), Map.of(), Map.of());
        }
    }

    private static boolean isArtifactDirectory(Path directory, Path artifactDirectory) {
        return artifactDirectory != null && directory.toAbsolutePath().normalize().startsWith(artifactDirectory);
    }

    private static boolean vcsDirectory(Path directory) {
        String name = directory.getFileName().toString();
        return name.equals(".git") || name.equals(".hg") || name.equals(".svn");
    }

    private static boolean skipConventionalDirectory(Path directory, RepositoryOwnership ownership, boolean owned) {
        if (owned || !conventionalBuildDirectory(directory)) {
            return false;
        }
        return ownership.canFilterUnownedPaths();
    }

    private static boolean conventionalBuildDirectory(Path directory) {
        String name = directory.getFileName().toString();
        return name.equals(".gradle") || name.equals(".idea") || name.equals("target") || name.equals("build")
                || name.equals("out") || name.equals("node_modules");
    }

    private static boolean conventionalBuildPath(String relative) {
        for (String segment : relative.split("/")) {
            if (segment.equals(".gradle") || segment.equals(".idea") || segment.equals("target")
                    || segment.equals("build") || segment.equals("out") || segment.equals("node_modules")) {
                return true;
            }
        }
        return false;
    }

    private static boolean ownsUnder(Set<String> paths, String directory) {
        String prefix = directory.endsWith("/") ? directory : directory + "/";
        return paths.stream().anyMatch(path -> path.startsWith(prefix));
    }

    private record RepositoryOwnership(boolean repository, boolean complete, TreeSet<String> tracked) {
        private static RepositoryOwnership capture(Path root) {
            if (noRepositoryMarker(root)) return new RepositoryOwnership(false, true, new TreeSet<>());
            CommandResult inside = runGit(root, "rev-parse", "--is-inside-work-tree");
            if (!provesWorkTree(inside)) {
                return new RepositoryOwnership(false, provesNoWorkTree(root, inside), new TreeSet<>());
            }
            CommandResult listed = runGit(root, "ls-files", "-z", "--cached");
            if (listed.exitCode() != 0 || listed.truncated()) {
                return new RepositoryOwnership(true, false, new TreeSet<>());
            }
            TreeSet<String> paths = new TreeSet<>();
            String output = listed.output();
            int start = 0;
            for (int end = output.indexOf('\0'); end >= 0; end = output.indexOf('\0', start)) {
                if (end > start) {
                    paths.add(output.substring(start, end));
                }
                start = end + 1;
            }
            if (start < output.length()) {
                // A complete -z response always ends at a NUL boundary.
                return new RepositoryOwnership(true, false, new TreeSet<>());
            }
            return new RepositoryOwnership(true, true, paths);
        }

        private boolean canFilterUnownedPaths() {
            return complete;
        }

        private boolean owns(String path) {
            return complete && tracked.contains(path);
        }

        private boolean ownsUnder(String directory) {
            if (!complete) {
                return false;
            }
            String prefix = directory.endsWith("/") ? directory : directory + "/";
            String candidate = tracked.ceiling(prefix);
            return candidate != null && candidate.startsWith(prefix);
        }
    }

    private static FileMetadata fileMetadata(Path path, BasicFileAttributes attributes) throws IOException {
        FileKind kind = attributes.isSymbolicLink() ? FileKind.SYMBOLIC_LINK : FileKind.REGULAR_FILE;
        String permissions;
        try {
            permissions = PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
        } catch (UnsupportedOperationException unsupported) {
            permissions = "UNSUPPORTED";
        }
        return new FileMetadata(kind, permissions);
    }

    private static boolean sameFile(PathFact expected, BasicFileAttributes current) {
        return (expected.metadata().kind() == FileKind.SYMBOLIC_LINK
                        ? current.isSymbolicLink() : current.isRegularFile())
                && expected.size() == current.size()
                && expected.lastModifiedTime().equals(current.lastModifiedTime())
                && Objects.equals(expected.fileKey(), current.fileKey());
    }

    private static boolean sameFile(BasicFileAttributes before, BasicFileAttributes after) {
        return before.isSymbolicLink() == after.isSymbolicLink() && before.isRegularFile() == after.isRegularFile()
                && before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }

    private static void update(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    private static void exclude(Set<String> excluded, String path) {
        if (excluded.size() < MAX_TREE_FILES) excluded.add(path);
        else excluded.add("."); // Coverage overflow precludes any new absence claims.
    }

    public enum FileKind { REGULAR_FILE, SYMBOLIC_LINK }

    /** File facts distinct from the existing content fingerprint; unsupported is not an unreadable mode. */
    public record FileMetadata(FileKind kind, String posixPermissions) {
        public FileMetadata {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(posixPermissions, "posixPermissions");
            if (!posixPermissions.equals("UNSUPPORTED")
                    && !PosixFilePermissions.toString(PosixFilePermissions.fromString(posixPermissions))
                            .equals(posixPermissions)) {
                throw new IllegalArgumentException("Invalid POSIX file permissions");
            }
        }
    }

    public record TreeSnapshot(String digest, boolean complete, int files, long bytes, String unavailableReason,
            Instant capturedAt, Map<String, String> fileDigests, Map<String, FileMetadata> fileMetadata,
            Set<String> excluded) {
        public TreeSnapshot(String digest, boolean complete, int files, long bytes, String unavailableReason,
                Instant capturedAt, Map<String, String> fileDigests, Map<String, FileMetadata> fileMetadata) {
            this(digest, complete, files, bytes, unavailableReason, capturedAt, fileDigests, fileMetadata, Set.of("."));
        }

        boolean excludes(String path) {
            if (excluded.contains(".") || excluded.contains(path)) return true;
            for (int end = path.indexOf('/'); end >= 0; end = path.indexOf('/', end + 1)) {
                if (excluded.contains(path.substring(0, end))) return true;
            }
            return false;
        }

        public TreeSnapshot {
            excluded = Set.copyOf(excluded);
            fileDigests = Map.copyOf(fileDigests);
            fileMetadata = Map.copyOf(fileMetadata);
            if (!fileDigests.keySet().equals(fileMetadata.keySet())) {
                throw new IllegalArgumentException("File content and metadata paths must match");
            }
        }

        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("digest", digest);
            result.put("complete", complete);
            result.put("files", files);
            result.put("bytes", bytes);
            result.put("unavailableReason", unavailableReason);
            result.put("capturedAt", capturedAt.toString());
            result.put("limits", Map.of("files", MAX_TREE_FILES, "bytes", MAX_TREE_BYTES));
            return result;
        }
    }

    public record ProductSnapshot(Map<String, String> changedFiles, boolean changedFilesTruncated,
            List<Map<String, Object>> commands, boolean commandsTruncated, List<Map<String, Object>> patchRecovery,
            TreeSnapshot currentTree, String verifiedWorkspaceDigest, String verifiedCommandDigest, String verifiedKind,
            List<String> verifiedScopePaths, String verificationRelation, boolean unlistedChangeObserved) {
        public ProductSnapshot(Map<String, String> changedFiles, boolean changedFilesTruncated,
                List<Map<String, Object>> commands, boolean commandsTruncated, List<Map<String, Object>> patchRecovery,
                TreeSnapshot currentTree, String verifiedWorkspaceDigest, String verifiedCommandDigest, String verifiedKind,
                List<String> verifiedScopePaths, String verificationRelation) {
            this(changedFiles, changedFilesTruncated, commands, commandsTruncated, patchRecovery, currentTree,
                    verifiedWorkspaceDigest, verifiedCommandDigest, verifiedKind, verifiedScopePaths, verificationRelation, false);
        }
    }

    private record ChangeDiff(Map<String, String> files, boolean truncated, boolean unlistedChangeObserved) {}

    private record PathFact(Path path, String relative, FileMetadata metadata, long size, FileTime lastModifiedTime,
            Object fileKey) {}

    private static boolean provesWorkTree(CommandResult inside) {
        return inside.exitCode() == 0 && !inside.truncated() && inside.output().strip().equals("true");
    }

    private static boolean provesNoWorkTree(Path root, CommandResult inside) {
        if (inside.exitCode() == 0 && !inside.truncated()) {
            String result = inside.output().strip();
            if (result.equals("false")) {
                return true;
            }
            if (result.equals("true")) {
                return false;
            }
        }
        return noRepositoryMarker(root);
    }

    // Git inherits no external work-tree selection. Prove absence using the same bounded
    // ancestor walk before paying for a subprocess in ordinary non-repository workspaces.
    private static boolean noRepositoryMarker(Path root) {
        Path ancestor = root;
        for (int depth = 0; ancestor != null && depth < MAX_REPOSITORY_DISCOVERY_ANCESTORS; depth++) {
            try {
                Files.readAttributes(ancestor.resolve(".git"), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return false;
            } catch (NoSuchFileException absent) {
                ancestor = ancestor.getParent();
            } catch (IOException | SecurityException unavailable) {
                return false;
            }
        }
        return ancestor == null;
    }

    private record GitState(boolean repository, Optional<String> head, List<String> dirtyPaths,
            boolean dirtyPathsTruncated, boolean dirtyKnown, Optional<String> unavailableReason) {
        private static GitState capture(Path root) {
            if (noRepositoryMarker(root)) return new GitState(false, Optional.empty(), List.of(), false, true, Optional.empty());
            CommandResult inside = runGit(root, "rev-parse", "--is-inside-work-tree");
            if (!provesWorkTree(inside)) {
                boolean absent = provesNoWorkTree(root, inside);
                return new GitState(false, Optional.empty(), List.of(), false, absent,
                        absent ? inside.failure() : Optional.of("repository discovery unavailable"));
            }
            try {
                GitProcessBoundary.requireNoExecutableFilters(root);
            } catch (IllegalStateException unsafe) {
                return new GitState(true, Optional.empty(), List.of(), false, false,
                        Optional.of("repository Git filters are not supported by automatic evidence capture"));
            }
            CommandResult head = runGit(root, "rev-parse", "--verify", "HEAD");
            CommandResult status = runGit(root, "status", "--porcelain=v1", "--untracked-files=all");
            List<String> dirty =
                    status.exitCode() == 0 ? status.output().lines().limit(MAX_DIRTY_PATHS).toList() : List.of();
            long total = status.exitCode() == 0 ? status.output().lines().count() : 0L;
            Optional<String> reason = head.failure().isPresent() ? head.failure() : status.failure();
            return new GitState(true,
                    head.exitCode() == 0 && !head.output().isBlank() ? Optional.of(head.output().strip()) : Optional.empty(),
                    dirty, status.truncated() || total > MAX_DIRTY_PATHS, status.exitCode() == 0, reason);
        }

        private Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("repository", repository);
            result.put("head", head.orElse(null));
            result.put("dirty", dirtyKnown ? !dirtyPaths.isEmpty() : null);
            result.put("dirtyKnown", dirtyKnown);
            result.put("dirtyPaths", dirtyPaths);
            result.put("dirtyPathsTruncated", dirtyPathsTruncated);
            result.put("unavailableReason", unavailableReason.orElse(null));
            return result;
        }
    }

    /** Resolve Git's output from the actual command directory into workspace-relative paths. */
    public static List<String> checkedGitPaths(Path root, Path cwd) {
        if (!cwd.startsWith(root)) return List.of();
        // A clean nested checkout cannot certify the outer workspace. The workspace
        // itself may be a subdirectory of its repository.
        CommandResult top = runGit(cwd, "rev-parse", "--show-toplevel");
        if (top.exitCode() != 0 || top.truncated() || !top.output().endsWith("\n")) return List.of();
        try {
            Path repository = Path.of(top.output().substring(0, top.output().length() - 1));
            if (!root.startsWith(repository)) return List.of();
            CommandResult staged = runGit(cwd, "diff", "--cached", "--quiet", "--");
            if (staged.exitCode() != 0 || staged.truncated()) return List.of();

            // Plain diff uses repository-relative paths unless diff.relative limits
            // the check to cwd. In either case only publish names inside this workspace.
            CommandResult relative = runGit(cwd, "config", "--bool", "--get", "diff.relative");
            boolean unset = relative.exitCode() == 1 && relative.output().isEmpty();
            if (relative.truncated() || !unset && (relative.exitCode() != 0
                    || !Set.of("true\n", "false\n").contains(relative.output()))) return List.of();
            Path base = relative.output().equals("true\n") ? cwd : repository;
            CommandResult names = runGit(cwd, "diff", "--no-renames", "--name-only", "-z", "--");
            if (names.exitCode() != 0 || names.truncated() || !names.output().endsWith("\0")) return List.of();
            var paths = new ArrayList<String>();
            for (String name : names.output().split("\0")) {
                Path file = base.resolve(name);
                if (!file.startsWith(root)) continue;
                String path = root.relativize(file).toString().replace(root.getFileSystem().getSeparator(), "/");
                if (paths.size() >= MAX_FILE_RECORDS || !WorkspacePaths.canPublishChangePath(path)) return List.of();
                paths.add(path);
            }
            return List.copyOf(paths);
        } catch (java.nio.file.InvalidPathException unsupported) {
            return List.of();
        }
    }

    private static CommandResult runGit(Path root, String... arguments) {
        List<String> command = new ArrayList<>(arguments.length + 5);
        command.add("git");
        command.add("-c");
        command.add("core.fsmonitor=false");
        command.add("-C");
        command.add(root.toString());
        command.addAll(List.of(arguments));
        Process process = null;
        ExecutorService reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "longo-code-git");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            GitProcessBoundary.isolate(builder);
            builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
            builder.environment().put("GIT_TERMINAL_PROMPT", "0");
            process = builder.start();
            Process running = process;
            Future<byte[]> output = reader.submit(() -> running.getInputStream().readNBytes(MAX_GIT_OUTPUT_BYTES + 1));
            boolean exited = process.waitFor(Duration.ofSeconds(2).toMillis(), TimeUnit.MILLISECONDS);
            if (!exited) {
                terminate(process);
                return new CommandResult(-1, "", false, Optional.of("git command timed out"));
            }
            byte[] bytes = output.get(1, TimeUnit.SECONDS);
            boolean truncated = bytes.length > MAX_GIT_OUTPUT_BYTES;
            int length = Math.min(bytes.length, MAX_GIT_OUTPUT_BYTES);
            return new CommandResult(process.exitValue(), new String(bytes, 0, length, StandardCharsets.UTF_8),
                    truncated,
                    process.exitValue() == 0 ? Optional.empty() : Optional.of("git exited with " + process.exitValue()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (process != null) {
                terminate(process);
            }
            return new CommandResult(-1, "", false, Optional.of("git command interrupted"));
        } catch (Exception failure) {
            if (process != null) {
                terminate(process);
            }
            return new CommandResult(-1, "", false, Optional.of(failure.getClass().getSimpleName()));
        } finally {
            reader.shutdownNow();
        }
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private record CommandResult(int exitCode, String output, boolean truncated, Optional<String> failure) {}
}
