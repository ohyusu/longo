package io.github.ohyusu.longo.producthost.workspace;

import java.util.HashSet;
import java.util.LinkedHashMap;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Creates task-owned linked worktrees below one private managed root.
 *
 * <p>The source checkout is never modified beyond Git's linked-worktree
 * metadata. New worktrees start from committed {@code HEAD}; dirty and
 * untracked source files are deliberately not copied. Ownership is published
 * atomically inside the linked worktree's private Git metadata and cannot be
 * replaced by a second Session.</p>
 */
public final class ProductManagedWorktreeService {
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_GIT_OUTPUT_BYTES = 1_048_576;
    private static final String OWNER_FILE = "longo-session.json";
    private static final String TASK_BRANCH_PREFIX = "longo/task-";
    private static final int OWNER_VERSION = 2;
    private static final int MAX_OWNER_BYTES = 4_096;
    private static final int MAX_REPOSITORY_LABEL_CHARACTERS = 64;
    private static final Set<String> OWNER_FIELDS = Set.of("version", "ownerSessionId", "repositoryRoot",
            "workspaceRelative", "baseBranch", "baseCommit", "sourceDirty", "taskBranch");
    private static final ObjectMapper JSON = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
    private final Path workspace;
    private final Path managedRoot;

    public ProductManagedWorktreeService(Path workspace, Path managedRoot) {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(managedRoot, "managedRoot");
        try {
            this.workspace = workspace.toRealPath();
            Path root = managedRoot.toAbsolutePath().normalize();
            Files.createDirectories(root);
            if (Files.isSymbolicLink(root)) {
                throw new IllegalStateException("The managed-worktree root cannot be a symbolic link");
            }
            this.managedRoot = root.toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Could not resolve the managed-worktree boundary", failure);
        }
    }

    /**
     * Creates, verifies and binds one dedicated-branch worktree for a fresh task.
     */
    public AppProtocol.ManagedWorktreeCreateResult create(SessionId sessionId) {
        return createWithOwnership(sessionId).result();
    }

    /**
     * Returns the worktree and whether this call created it, for Product binding cleanup.
     */
    public synchronized Creation createWithOwnership(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Path repository = requirePath(git(workspace, "rev-parse", "--show-toplevel"), "repository root");
        if (!workspace.startsWith(repository)) {
            throw new IllegalStateException("The canonical workspace is outside its Git repository");
        }
        GitProcessBoundary.requireNoExecutableFilters(repository);
        String head = requireOid(git(repository, "rev-parse", "--verify", "HEAD"));
        String branch = optionalText(git(repository, "symbolic-ref", "--quiet", "--short", "HEAD"));
        boolean dirty =
                !requireSuccess(git(repository, "status", "--porcelain=v1"), "repository status").text().isBlank();
        Path checkout = checkoutPath(repository, sessionId);
        Path targetWorkspace = checkout.resolve(repository.relativize(workspace));
        String taskBranch = taskBranch(sessionId.value());
        if (Files.exists(checkout, LinkOption.NOFOLLOW_LINKS)) {
            return new Creation(existing(checkout, targetWorkspace, repository, sessionId), false);
        }
        boolean created = false;
        try {
            prepareManagedParent(checkout);
            requireSuccess(git(repository, "worktree", "add", "--no-checkout", "-b", taskBranch, checkout.toString(),
                            head), "linked worktree creation");
            created = true;
            verifyManagedCheckout(checkout, repository);
            requireSuccess(git(checkout, "reset", "--hard", "--quiet", head), "filter-free worktree materialization");
            bindOwner(checkout, sessionId, repository, repository.relativize(workspace), branch, head, dirty, taskBranch);
            Path canonicalWorkspace = targetWorkspace.toRealPath();
            if (!canonicalWorkspace.startsWith(checkout.toRealPath())) {
                throw new IllegalStateException("The worktree workspace escaped its managed checkout");
            }
            return new Creation(new AppProtocol.ManagedWorktreeCreateResult(sessionId.value(),
                    canonicalWorkspace.toString(), repository.toString(), branch, head, dirty), true);
        } catch (RuntimeException | IOException failure) {
            if (created) {
                rollback(repository, checkout, taskBranch);
            }
            if (failure instanceof IllegalStateException invalid) {
                throw invalid;
            }
            throw new IllegalStateException("Could not create the managed worktree", failure);
        }
    }

    /**
     * Product composition receipt; only a newly created worktree grants this call cleanup ownership.
     */
    public record Creation(AppProtocol.ManagedWorktreeCreateResult result, boolean created) {
        public Creation {
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * Proves that a persisted Session binding still names its exact managed checkout.
     */
    public void validate(ProductExecutionEnvironment environment) {
        ProductExecutionEnvironment exact = Objects.requireNonNull(environment, "environment");
        if (exact.kind() == ProductExecutionEnvironment.Kind.LOCAL) {
            if (!exact.workspace().equals(workspace)) {
                throw new IllegalStateException("Local execution must use the canonical project workspace");
            }
            return;
        }
        try {
            SessionId ownerSessionId = SessionId.of(exact.ownerSessionId());
            Path repository = requirePath(git(workspace, "rev-parse", "--show-toplevel"), "repository root");
            Path checkout = requirePath(git(exact.workspace(), "rev-parse", "--show-toplevel"), "worktree root");
            verifyManagedCheckout(checkout, repository);
            Path ownerPath = ownerPath(checkout);
            OwnerRecord owner = readOwner(ownerPath);
            if (!owner.ownerSessionId().equals(ownerSessionId.value())
                    || !checkout.equals(checkoutPath(repository, ownerSessionId))
                    || !owner.repositoryRoot().equals(repository.toString())
                    || !owner.workspaceRelative().equals(slash(repository.relativize(workspace)))
                    || !checkout.resolve(owner.workspaceRelative()).toRealPath().equals(exact.workspace())) {
                throw new IllegalStateException("Session execution binding does not match its managed-worktree owner");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Could not validate the Session execution worktree", failure);
        }
    }

    /**
     * Permanently removes one no-longer-referenced managed checkout and its
     * private task branch. The caller must first retire the owning task from
     * the Session catalog.
     */
    public synchronized void remove(ProductExecutionEnvironment environment) {
        ProductExecutionEnvironment exact = Objects.requireNonNull(environment, "environment");
        if (exact.kind() != ProductExecutionEnvironment.Kind.WORKTREE) {
            throw new IllegalArgumentException("Only managed worktrees can be removed");
        }
        if (!Files.exists(exact.workspace(), LinkOption.NOFOLLOW_LINKS)) {
            if (!exact.workspace().normalize().startsWith(managedRoot)) {
                throw new IllegalStateException("The missing managed worktree escaped its private root");
            }
            Path repository = requirePath(git(workspace, "rev-parse", "--show-toplevel"), "repository root");
            Path checkout = checkoutPath(repository, SessionId.of(exact.ownerSessionId()));
            Path relativeWorkspace = repository.relativize(workspace);
            if (!checkout.resolve(relativeWorkspace).equals(exact.workspace())) {
                throw new IllegalStateException("The missing workspace does not match its managed Session binding");
            }
            String taskBranch = taskBranch(exact.ownerSessionId());
            if (Files.exists(checkout, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    verifyManagedCheckout(checkout, repository);
                    verifyRemovalOwner(ownerPath(checkout), repository, exact.ownerSessionId());
                    requireSuccess(git(repository, "worktree", "remove", "--force", checkout.toString()),
                            "managed worktree removal");
                } catch (IOException failure) {
                    throw new IllegalStateException("Could not verify the managed worktree selected for removal",
                            failure);
                }
            } else {
                removeMissingRegistration(repository, checkout, exact.ownerSessionId());
            }
            GitResult existingBranch = git(repository, "show-ref", "--verify", "refs/heads/" + taskBranch);
            if (existingBranch.success()) {
                requireSuccess(git(repository, "branch", "-D", taskBranch), "orphaned managed task branch removal");
            }
            Path bucket = checkout.getParent();
            if (bucket != null && bucket.normalize().startsWith(managedRoot)) {
                try {
                    Files.deleteIfExists(bucket);
                } catch (IOException ignored) {
                    // A non-empty repository bucket is shared by other managed tasks.
                }
            }
            return;
        }
        validate(exact);
        Path repository = requirePath(git(workspace, "rev-parse", "--show-toplevel"), "repository root");
        Path checkout = requirePath(git(exact.workspace(), "rev-parse", "--show-toplevel"), "worktree root");
        OwnerRecord owner = readOwner(ownerPath(checkout));
        if (!owner.ownerSessionId().equals(exact.ownerSessionId())) {
            throw new IllegalStateException("The managed worktree owner changed before removal");
        }
        requireSuccess(git(repository, "worktree", "remove", "--force", checkout.toString()), "managed worktree removal");
        requireSuccess(git(repository, "branch", "-D", owner.taskBranch()), "managed task branch removal");
        Path bucket = checkout.getParent();
        if (bucket != null && bucket.normalize().startsWith(managedRoot)) {
            try {
                Files.deleteIfExists(bucket);
            } catch (IOException ignored) {
                // A non-empty repository bucket is shared by other managed tasks.
            }
        }
    }

    private void verifyRemovalOwner(Path marker, Path repository, String ownerSessionId) {
        OwnerRecord owner = readOwner(marker);
        if (!owner.ownerSessionId().equals(ownerSessionId) || !owner.repositoryRoot().equals(repository.toString())
                || !owner.workspaceRelative().equals(slash(repository.relativize(workspace)))) {
            throw new IllegalStateException("The managed worktree owner changed before removal");
        }
    }

    private void removeMissingRegistration(Path repository, Path checkout, String ownerSessionId) {
        // A repository-wide prune would discard the private indexes of unrelated offline worktrees.
        String registrations = requireSuccess(git(repository, "worktree", "list", "--porcelain", "-z"),
                "worktree registration lookup").text();
        String target = "worktree " + checkout.toString().replace(java.io.File.separatorChar, '/') + "\0";
        String branch = "branch refs/heads/" + taskBranch(ownerSessionId);
        boolean found = false;
        for (String registration : registrations.split("\0\0")) {
            if (!registration.startsWith(target)) {
                continue;
            }
            if (found || !List.of(registration.split("\0")).contains(branch)) {
                throw new IllegalStateException("The missing worktree registration no longer matches its task");
            }
            found = true;
        }
        if (!found) {
            return;
        }
        verifyRemovalOwner(missingOwnerPath(repository, checkout), repository, ownerSessionId);
        if (!Files.notExists(checkout, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("The missing worktree registration no longer matches its task");
        }
        requireSuccess(git(repository, "worktree", "remove", checkout.toString()), "missing managed worktree removal");
    }

    private static Path missingOwnerPath(Path repository, Path checkout) {
        // Git can suffix the private directory name. Its gitdir backlink identifies the actual checkout.
        Path common = requirePath(git(repository, "rev-parse", "--git-common-dir"), "source common Git directory");
        Path worktrees = common.resolve("worktrees");
        if (!Files.isDirectory(worktrees, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Could not locate the missing worktree registration");
        }
        try (var registrations = Files.newDirectoryStream(worktrees)) {
            Path marker = null;
            for (Path registration : registrations) {
                Path backlink = registration.resolve("gitdir");
                if (!Files.isDirectory(registration, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(backlink, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(backlink) > MAX_GIT_OUTPUT_BYTES) {
                    continue;
                }
                Path gitFile = registration.resolve(Files.readString(backlink).stripTrailing()).normalize();
                if (gitFile.equals(checkout.resolve(".git"))) {
                    if (marker != null) {
                        throw new IllegalStateException("The missing worktree registration is ambiguous");
                    }
                    marker = registration.resolve(OWNER_FILE);
                }
            }
            if (marker != null) {
                return checkedOwnerPath(marker);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Could not verify the missing worktree registration", failure);
        }
        throw new IllegalStateException("Could not locate the missing worktree registration");
    }

    private AppProtocol.ManagedWorktreeCreateResult existing(Path checkout, Path targetWorkspace, Path repository,
            SessionId sessionId) {
        try {
            verifyManagedCheckout(checkout, repository);
            OwnerRecord owner = readOwner(ownerPath(checkout));
            Path canonicalWorkspace = targetWorkspace.toRealPath();
            if (!owner.ownerSessionId().equals(sessionId.value())
                    || !owner.repositoryRoot().equals(repository.toString())
                    || !owner.workspaceRelative().equals(slash(repository.relativize(workspace)))
                    || !checkout.resolve(owner.workspaceRelative()).toRealPath().equals(canonicalWorkspace)) {
                throw new IllegalStateException("The existing managed worktree has a different immutable owner");
            }
            return result(owner, canonicalWorkspace);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not restore the existing managed worktree", failure);
        }
    }

    private void prepareManagedParent(Path checkout) throws IOException {
        Files.createDirectories(managedRoot);
        if (Files.isSymbolicLink(managedRoot)) {
            throw new IllegalStateException("The managed-worktree root cannot be a symbolic link");
        }
        Path canonicalRoot = managedRoot.toRealPath();
        Path bucket = checkout.getParent();
        if (bucket == null) {
            throw new IllegalStateException("The managed worktree target has no repository bucket");
        }
        if (Files.exists(bucket, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(bucket) || !Files.isDirectory(bucket, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("The managed worktree bucket is not a real directory");
            }
        } else {
            Files.createDirectory(bucket);
        }
        if (!bucket.toRealPath().getParent().equals(canonicalRoot)) {
            throw new IllegalStateException("The managed worktree bucket escaped its private root");
        }
    }

    private Path checkoutPath(Path repository, SessionId sessionId) {
        String repositoryDigest = ExactTextDigests.sha256(repository.toString());
        String sessionDigest = ExactTextDigests.sha256(sessionId.value());
        String repositoryName = repository.getFileName() == null ? "workspace" : repository.getFileName().toString();
        String safeName =
                repositoryName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        if (safeName.isEmpty()) {
            safeName = "workspace";
        }
        // The readable prefix is not ownership; leave room for the exact-identity digest suffix.
        safeName = safeName.substring(0, Math.min(safeName.length(), MAX_REPOSITORY_LABEL_CHARACTERS));
        return managedRoot
            .resolve(repositoryDigest.substring(0, 4))
            .resolve(safeName + "-" + sessionDigest.substring(0, 12));
    }

    private void verifyManagedCheckout(Path checkout, Path repository) throws IOException {
        Path root = managedRoot.toRealPath();
        Path canonical = checkout.toRealPath();
        Path relative = root.relativize(canonical);
        if (!canonical.startsWith(root) || relative.getNameCount() != 2
                || !relative.getName(0).toString().matches("[0-9a-f]{4}")) {
            throw new IllegalStateException("Git created a checkout outside the managed layout");
        }
        Path topLevel = requirePath(git(canonical, "rev-parse", "--show-toplevel"), "worktree root");
        Path gitDirectory = requirePath(git(canonical, "rev-parse", "--git-dir"), "worktree Git directory");
        Path commonDirectory = requirePath(git(canonical, "rev-parse", "--git-common-dir"), "common Git directory");
        Path sourceCommonDirectory =
                requirePath(git(repository, "rev-parse", "--git-common-dir"), "source common Git directory");
        if (!topLevel.equals(canonical) || gitDirectory.equals(commonDirectory)
                || !commonDirectory.equals(sourceCommonDirectory)) {
            throw new IllegalStateException("Git did not create the expected linked worktree");
        }
    }

    private void bindOwner(Path checkout, SessionId sessionId, Path repository, Path workspaceRelative,
            String baseBranch, String baseCommit, boolean sourceDirty, String taskBranch) throws IOException {
        Path ownerPath = ownerPath(checkout);
        if (!Files.notExists(ownerPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("The managed worktree already has an owner");
        }
        byte[] contents;
        try {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("version", OWNER_VERSION);
            value.put("ownerSessionId", sessionId.value());
            value.put("repositoryRoot", repository.toString());
            value.put("workspaceRelative", slash(workspaceRelative));
            value.put("baseBranch", baseBranch);
            value.put("baseCommit", baseCommit);
            value.put("sourceDirty", sourceDirty);
            value.put("taskBranch", taskBranch);
            contents = JSON.writeValueAsBytes(value);
        } catch (Exception failure) {
            throw new IOException("Could not encode worktree ownership", failure);
        }
        if (contents.length > MAX_OWNER_BYTES) {
            throw new IllegalStateException("Worktree ownership exceeds its encoded byte limit");
        }
        Files.createDirectories(ownerPath.getParent());
        Path temporary = Files.createTempFile(ownerPath.getParent(), ".longo-owner-", ".tmp");
        try {
            Files.write(temporary, contents, StandardOpenOption.TRUNCATE_EXISTING);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try {
                Files.move(temporary, ownerPath, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, ownerPath);
            } catch (FileAlreadyExistsException conflict) {
                throw new IllegalStateException("The managed worktree was concurrently assigned", conflict);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path ownerPath(Path checkout) {
        GitResult ownerPathResult =
                requireSuccess(git(checkout, "rev-parse", "--git-path", OWNER_FILE), "worktree owner path");
        try {
            return checkedOwnerPath(resolveGitPath(checkout, ownerPathResult.text().strip()));
        } catch (IOException failure) {
            throw new IllegalStateException("Could not resolve the worktree owner path", failure);
        }
    }

    private static Path checkedOwnerPath(Path owner) throws IOException {
        try (var markers = Files.newDirectoryStream(owner.getParent(), "*-session.json")) {
            for (Path marker : markers) {
                if (!marker.equals(owner)) {
                    throw new IllegalStateException("The managed worktree has an unrecognized Session owner record");
                }
            }
        }
        return owner;
    }

    private static OwnerRecord readOwner(Path ownerPath) {
        try {
            if (!Files.isRegularFile(ownerPath, LinkOption.NOFOLLOW_LINKS) || Files.size(ownerPath) < 1
                    || Files.size(ownerPath) > MAX_OWNER_BYTES) {
                throw new IllegalStateException("The managed worktree has no valid Session owner");
            }
            JsonNode owner = JSON.readTree(Files.readAllBytes(ownerPath));
            if (owner == null || !owner.isObject() || owner.size() != OWNER_FIELDS.size()
                    || !fieldNames(owner).equals(OWNER_FIELDS) || !owner.path("version").isInt()
                    || owner.path("version").intValue() != OWNER_VERSION || !owner.path("ownerSessionId").isString()
                    || !owner.path("repositoryRoot").isString() || !owner.path("workspaceRelative").isString()
                    || !owner.path("baseBranch").isString() || !owner.path("baseCommit").isString()
                    || !owner.path("sourceDirty").isBoolean() || !owner.path("taskBranch").isString()) {
                throw new IllegalStateException("The managed worktree owner record is invalid");
            }
            OwnerRecord record = new OwnerRecord(owner.path("ownerSessionId").stringValue(),
                    owner.path("repositoryRoot").stringValue(), owner.path("workspaceRelative").stringValue(),
                    owner.path("baseBranch").stringValue(), owner.path("baseCommit").stringValue(),
                    owner.path("sourceDirty").booleanValue(), owner.path("taskBranch").stringValue());
            SessionId.of(record.ownerSessionId());
            Path relativeWorkspace = Path.of(record.workspaceRelative());
            if (!Path.of(record.repositoryRoot()).isAbsolute() || relativeWorkspace.isAbsolute()
                    || relativeWorkspace.startsWith("..") || !relativeWorkspace.normalize().equals(relativeWorkspace)
                    || !slash(relativeWorkspace).equals(record.workspaceRelative())
                    || !record.baseCommit().matches("[0-9a-f]{40,64}") || record.baseBranch().length() > 512
                    || !record.taskBranch().equals(taskBranch(record.ownerSessionId()))) {
                throw new IllegalStateException("The managed worktree owner record contains invalid values");
            }
            return record;
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof IllegalStateException invalid) {
                throw invalid;
            }
            throw new IllegalStateException("Could not validate the managed-worktree owner", failure);
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.propertyNames().forEach(names::add);
        return Set.copyOf(names);
    }

    private static AppProtocol.ManagedWorktreeCreateResult result(OwnerRecord owner, Path workspace) {
        return new AppProtocol.ManagedWorktreeCreateResult(owner.ownerSessionId(), workspace.toString(),
                owner.repositoryRoot(), owner.baseBranch(), owner.baseCommit(), owner.sourceDirty());
    }

    private static String slash(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static Path resolveGitPath(Path checkout, String value) throws IOException {
        Path path = Path.of(value);
        Path unresolved = (path.isAbsolute() ? path : checkout.resolve(path)).normalize();
        Path parent = unresolved.getParent();
        if (parent == null) {
            throw new IOException("Worktree owner path has no parent");
        }
        return parent.toRealPath().resolve(unresolved.getFileName());
    }

    private void rollback(Path repository, Path checkout, String taskBranch) {
        if (!checkout.normalize().startsWith(managedRoot)) {
            return;
        }
        git(repository, "worktree", "remove", "--force", checkout.toString());
        git(repository, "branch", "-D", taskBranch);
    }

    private static Path requirePath(GitResult result, String operation) {
        String value = requireSuccess(result, operation).text().strip();
        if (value.isEmpty() || value.indexOf('\0') >= 0) {
            throw new IllegalStateException("Git returned an invalid " + operation);
        }
        try {
            Path path = Path.of(value);
            Path resolved = path.isAbsolute() ? path : result.directory().resolve(path);
            return resolved.toRealPath();
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("Could not resolve the Git " + operation, failure);
        }
    }

    private static String requireOid(GitResult result) {
        String value = requireSuccess(result, "HEAD identity").text().strip();
        if (!value.matches("[0-9a-f]{40,64}")) {
            throw new IllegalStateException("Git returned an invalid HEAD identity");
        }
        return value;
    }

    private static String optionalText(GitResult result) {
        if (!result.success()) {
            return "";
        }
        String value = result.text().strip();
        return value.indexOf('\0') >= 0 || value.length() > 512 ? "" : value;
    }

    private static GitResult requireSuccess(GitResult result, String operation) {
        if (!result.success() || result.truncated()) {
            throw new IllegalStateException("Git could not complete " + operation);
        }
        return result;
    }

    private static GitResult git(Path directory, String... arguments) {
        List<String> command = new ArrayList<>(arguments.length + 11);
        command.add("git");
        command.add("-C");
        command.add(directory.toString());
        command.add("-c");
        command.add("safe.bareRepository=explicit");
        command.add("-c");
        command.add("core.hooksPath=" + (isWindows() ? "NUL" : "/dev/null"));
        command.add("-c");
        command.add("core.fsmonitor=");
        command.addAll(List.of(arguments));
        Process process = null;
        ExecutorService reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "longo-managed-worktree-git");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            GitProcessBoundary.isolate(builder);
            process = builder.start();
            Process running = process;
            Future<Captured> captured = reader.submit(() -> drain(running.getInputStream()));
            process.getOutputStream().close();
            if (!process.waitFor(GIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                terminate(process);
                return new GitResult(directory, -1, "Git command timed out", false);
            }
            Captured output = captured.get(1, TimeUnit.SECONDS);
            return new GitResult(directory, process.exitValue(), output.text(), output.truncated());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (process != null) {
                terminate(process);
            }
            return new GitResult(directory, -1, "Git command was interrupted", false);
        } catch (Exception failure) {
            if (process != null) {
                terminate(process);
            }
            return new GitResult(directory, -1, failure.getClass().getSimpleName(), false);
        } finally {
            reader.shutdownNow();
        }
    }

    private static Captured drain(InputStream input) throws IOException {
        ByteArrayOutputStream retained = new ByteArrayOutputStream(16 * 1_024);
        byte[] buffer = new byte[16 * 1_024];
        long observed = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            observed += read;
            int remaining = MAX_GIT_OUTPUT_BYTES - retained.size();
            if (remaining > 0) {
                retained.write(buffer, 0, Math.min(read, remaining));
            }
        }
        return new Captured(retained.toString(StandardCharsets.UTF_8), observed > MAX_GIT_OUTPUT_BYTES);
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

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String taskBranch(String sessionId) {
        return TASK_BRANCH_PREFIX + ExactTextDigests.sha256(sessionId).substring(0, 12);
    }

    private record Captured(String text, boolean truncated) {}

    private record OwnerRecord(String ownerSessionId, String repositoryRoot, String workspaceRelative, String baseBranch,
            String baseCommit, boolean sourceDirty, String taskBranch) {}

    public record HandoffReadiness(boolean ready, String branch, String reasonCode, String explanation) {}

    private record GitResult(Path directory, int exitCode, String text, boolean truncated) {
        private boolean success() {
            return exitCode == 0;
        }
    }
}
