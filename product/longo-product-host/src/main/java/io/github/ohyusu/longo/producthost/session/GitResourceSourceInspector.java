package io.github.ohyusu.longo.producthost.session;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

/** Read-only candidate inspection. It supplies facts, never workspace or execution authority. */
final class GitResourceSourceInspector implements WorkspaceResourceAdmission.SourceInspection {
    private final ConfigurationSources configurations;

    record ConfigurationSources(List<Path> configFiles, List<Path> attributeFiles) {
        ConfigurationSources {
            configFiles = List.copyOf(configFiles); attributeFiles = List.copyOf(attributeFiles);
            if (configFiles.size() > 8 || attributeFiles.size() > 8) throw new IllegalArgumentException("Configuration source bound");
            configFiles.forEach(WorkspaceResourcePlan::absolute); attributeFiles.forEach(WorkspaceResourcePlan::absolute);
        }
        /** Candidate layout; platform qualification must establish these are the effective native Git sources. */
        static ConfigurationSources standard(Path home) {
            return new ConfigurationSources(List.of(Path.of("/etc/gitconfig"), Path.of("/opt/homebrew/etc/gitconfig"),
                    Path.of("/usr/local/etc/gitconfig"), home.resolve(".config/git/config"), home.resolve(".gitconfig")),
                    List.of(Path.of("/etc/gitattributes"), Path.of("/opt/homebrew/etc/gitattributes"),
                    Path.of("/usr/local/etc/gitattributes"), home.resolve(".config/git/attributes")));
        }
    }

    record Snapshot(Path repositoryRoot, Path gitCommonDirectory, String workspaceRelative, Optional<String> baseBranch,
            String baseCommit, String baseTree, boolean dirty, String capabilityDigest, WorkspaceResourcePlan.CheckoutPolicy checkoutPolicy) {}

    GitResourceSourceInspector(ConfigurationSources configurations) { this.configurations = Objects.requireNonNull(configurations); }

    Snapshot inspect(Path root, Path workspace, WorkspaceResourcePlan.MaterializationBudget limits) throws IOException {
        return inspect(root, workspace, Optional.empty(), limits);
    }

    Snapshot inspect(Path root, Path workspace, Optional<String> fixedBase, WorkspaceResourcePlan.MaterializationBudget limits) throws IOException {
        return inspect(root, workspace, fixedBase, limits, false);
    }

    Snapshot inspectDestination(Path root, Path workspace, WorkspaceResourcePlan.MaterializationBudget limits) throws IOException {
        return inspect(root, workspace, Optional.empty(), limits, true);
    }

    private Snapshot inspect(Path root, Path workspace, Optional<String> fixedBase,
            WorkspaceResourcePlan.MaterializationBudget limits, boolean preparingCheckout) throws IOException {
        GitResourceEnvironment.install();
        var budget = new GitResourceFiles.Budget(limits);
        GitResourceFiles.canonicalDirectory(root); GitResourceFiles.canonicalDirectory(workspace);
        if (!workspace.startsWith(root)) throw GitResourceFiles.failure("workspace-outside-repository");
        Path git = root.resolve(".git");
        if (!Files.isDirectory(git, LinkOption.NOFOLLOW_LINKS)) throw GitResourceFiles.failure("linked-or-bare-repository-unsupported");
        GitResourceFiles.canonicalDirectory(git);
        requireStorage(git);
        MessageDigest fingerprint = GitResourceFiles.sha256();
        update(fingerprint, root.toString()); update(fingerprint, git.toString());
        Config effective = new Config();
        int systemFiles = 0;
        for (Path path : configurations.configFiles()) {
            if (path.startsWith("/etc") || path.startsWith("/opt/homebrew/etc") || path.startsWith("/usr/local/etc")) {
                if (GitResourceFiles.present(path) && ++systemFiles > 1) throw GitResourceFiles.failure("system-config-ambiguous");
            }
            effective = readConfig(path, effective, fingerprint);
        }
        effective = readConfig(git.resolve("config"), effective, fingerprint);
        for (Path path : configurations.attributeFiles()) requireNoAttributes(path, fingerprint);
        requireNoAttributes(git.resolve("info/attributes"), fingerprint);
        WorkspaceResourcePlan.CheckoutPolicy policy = policy(effective);
        update(fingerprint, policy.toString()); update(fingerprint, "git-resource-policy-v1");
        scanWorktree(root, git, budget, fingerprint);
        Path indexPath = git.resolve("index");
        if (GitResourceFiles.present(indexPath) && GitResourceFiles.read(indexPath, (int) Math.min(Integer.MAX_VALUE - 1L, limits.maxWorkerHeapBytes() / 8)).length == 0)
            throw GitResourceFiles.failure("index-invalid");
        try (Repository repository = open(root, git)) {
            applyPolicy(repository.getConfig(), policy);
            ObjectId base = fixedBase.map(ObjectId::fromString).orElseGet(() -> {
                try { return repository.resolve("HEAD"); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            });
            if (base == null) throw GitResourceFiles.failure("base-unborn");
            String tree;
            try (var reader = repository.newObjectReader()) {
                tree = GitResourceObjects.baseTree(reader, base, budget).name();
                var files = GitResourceObjects.entries(reader, ObjectId.fromString(tree), budget, policy);
                // Check the exact index, checkout bytes and paths the fast-forward will require.
                // Ordinary source observations must still permit ignored build outputs after verification.
                if (preparingCheckout) GitResourceObjects.requireClean(repository, files, policy, budget);
            }
            update(fingerprint, base.name()); update(fingerprint, tree);
            boolean dirty;
            try { dirty = !Git.wrap(repository).status().call().isClean(); }
            catch (org.eclipse.jgit.api.errors.GitAPIException e) { throw new IOException("session.git-status-unavailable", e); }
            String branch = repository.getFullBranch();
            String relative = root.equals(workspace) ? "." : root.relativize(workspace).toString();
            return new Snapshot(root, git, relative, branch != null && branch.startsWith("refs/heads/") ? Optional.of(branch) : Optional.empty(),
                    base.name(), tree, dirty, HexFormat.of().formatHex(fingerprint.digest()), policy);
        }
    }

    @Override public void requireUnchanged(WorkspaceResourcePlan plan) {
        try {
            Snapshot current = inspect(plan.sourceRepositoryRoot(), plan.sourceRepositoryRoot().resolve(plan.sourceWorkspaceRelative()).normalize(),
                    Optional.of(plan.sourceBaseCommit()), plan.materializationBudget());
            if (!current.gitCommonDirectory().equals(plan.sourceGitCommonDirectory()) || !current.capabilityDigest().equals(plan.sourceCapabilityDigest())
                    || !current.checkoutPolicy().equals(plan.checkoutPolicySnapshot())) throw GitResourceFiles.failure("source-capability-changed");
        } catch (IOException failure) { throw new IllegalStateException("session.source-inspection-rejected", failure); }
    }

    static Repository open(Path root, Path git) throws IOException {
        return new FileRepositoryBuilder().setFS(GitResourceEnvironment.install()).setGitDir(git.toFile()).setGitCommonDir(git.toFile())
                .setObjectDirectory(git.resolve("objects").toFile()).setWorkTree(root.toFile()).setIndexFile(git.resolve("index").toFile())
                .setMustExist(true).build();
    }

    static void requireStorage(Path git) throws IOException {
        for (String relative : List.of("commondir", "gitdir", "shallow", "objects/info/alternates", "objects/info/http-alternates", "info/grafts",
                "info/sparse-checkout", "config.worktree", "reftable")) {
            if (GitResourceFiles.present(git.resolve(relative))) throw GitResourceFiles.failure("unsupported-storage-" + relative.replace('/', '-'));
        }
        if (GitResourceFiles.present(git.resolve("refs/replace"))) throw GitResourceFiles.failure("replace-refs-unsupported");
        if (GitResourceFiles.present(git.resolve("packed-refs"))) {
            String refs = GitResourceFiles.utf8(GitResourceFiles.read(git.resolve("packed-refs"), 8 * 1024 * 1024));
            if (refs.contains(" refs/replace/")) throw GitResourceFiles.failure("replace-refs-unsupported");
        }
        for (String relative : List.of("objects", "refs")) GitResourceFiles.canonicalDirectory(git.resolve(relative));
        Path packs = git.resolve("objects/pack");
        if (GitResourceFiles.present(packs)) {
            GitResourceFiles.canonicalDirectory(packs);
            try (var files = Files.newDirectoryStream(packs)) {
                for (Path file : files) {
                    if (Files.isSymbolicLink(file)) throw GitResourceFiles.failure("object-path-symlink");
                    if (file.getFileName().toString().endsWith(".promisor")) throw GitResourceFiles.failure("partial-clone-unsupported");
                }
            }
        }
    }

    private static Config readConfig(Path path, Config parent, MessageDigest fingerprint) throws IOException {
        update(fingerprint, path.toString());
        if (!GitResourceFiles.present(path)) { update(fingerprint, "ABSENT"); return parent; }
        byte[] bytes = GitResourceFiles.read(path, 256 * 1024); fingerprint.update(bytes);
        Config config = new Config(parent) {
            @Override protected byte[] readIncludedConfig(String path) throws org.eclipse.jgit.errors.ConfigInvalidException {
                throw new org.eclipse.jgit.errors.ConfigInvalidException("session.git-config-include-unsupported");
            }
        };
        try { config.fromText(GitResourceFiles.utf8(bytes)); }
        catch (org.eclipse.jgit.errors.ConfigInvalidException failure) { throw new IOException("session.git-config-unsupported", failure); }
        for (String section : config.getSections()) {
            if (Set.of("include", "includeif", "filter", "lfs").contains(section.toLowerCase(Locale.ROOT))) throw GitResourceFiles.failure("config-" + section + "-unsupported");
        }
        for (String name : config.getNames("extensions")) {
            String value = config.getString("extensions", null, name);
            if (!(name.equalsIgnoreCase("objectformat") && value.equalsIgnoreCase("sha1"))
                    && !(name.equalsIgnoreCase("refstorage") && value.equalsIgnoreCase("files"))) throw GitResourceFiles.failure("config-extension-unsupported");
        }
        for (String name : List.of("attributesfile", "worktree", "fsmonitor", "sparsecheckout", "sparsecheckoutcone", "alternaterefscommand")) {
            if (config.getString("core", null, name) != null) throw GitResourceFiles.failure("config-core-" + name + "-unsupported");
        }
        for (String remote : config.getSubsections("remote")) {
            if (config.getString("remote", remote, "promisor") != null || config.getString("remote", remote, "partialclonefilter") != null) throw GitResourceFiles.failure("partial-clone-unsupported");
        }
        if (config.getBoolean("core", "bare", false) || config.getInt("core", "repositoryformatversion", 0) > 1) throw GitResourceFiles.failure("repository-format-unsupported");
        return config;
    }

    private static WorkspaceResourcePlan.CheckoutPolicy policy(Config config) throws IOException {
        try {
            String autocrlf = Optional.ofNullable(config.getString("core", null, "autocrlf")).orElse("false");
            String eol = Optional.ofNullable(config.getString("core", null, "eol")).orElse("native");
            return new WorkspaceResourcePlan.CheckoutPolicy(config.getBoolean("core", "filemode", true), config.getBoolean("core", "symlinks", true),
                    WorkspaceResourcePlan.AutoCrlf.valueOf(autocrlf.toUpperCase(Locale.ROOT)), WorkspaceResourcePlan.Eol.valueOf(eol.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException invalid) { throw new IOException("session.git-checkout-policy-unsupported", invalid); }
    }

    static void applyPolicy(Config config, WorkspaceResourcePlan.CheckoutPolicy policy) {
        config.setBoolean("core", null, "filemode", policy.fileMode()); config.setBoolean("core", null, "symlinks", policy.symlinks());
        config.setString("core", null, "autocrlf", policy.autoCrlf().name().toLowerCase(Locale.ROOT));
        config.setString("core", null, "eol", policy.eol().name().toLowerCase(Locale.ROOT));
    }

    private static void requireNoAttributes(Path path, MessageDigest fingerprint) throws IOException {
        update(fingerprint, path.toString());
        if (!GitResourceFiles.present(path)) { update(fingerprint, "ABSENT"); return; }
        byte[] bytes = GitResourceFiles.read(path, 256 * 1024); fingerprint.update(bytes); requireSupportedAttributes(bytes);
    }

    static void requireSupportedAttributes(byte[] bytes) throws IOException {
        // The first worker profile has no attribute transformations. Rejection precedes target mutation.
        for (String line : GitResourceFiles.utf8(bytes).split("\\R")) {
            String text = line.strip(); if (!text.isEmpty() && !text.startsWith("#")) throw GitResourceFiles.failure("attributes-not-qualified");
        }
    }

    private static void scanWorktree(Path root, Path git, GitResourceFiles.Budget budget, MessageDigest fingerprint) throws IOException {
        final long[] paths = {0};
        var attributes = new TreeSet<Path>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (directory.equals(git)) return FileVisitResult.SKIP_SUBTREE;
                budget.paths(++paths[0], root.relativize(directory).getNameCount());
                if (!directory.equals(root) && GitResourceFiles.present(directory.resolve(".git"))) throw GitResourceFiles.failure("nested-repository-unsupported");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                budget.paths(++paths[0], root.relativize(file).getNameCount());
                if (attrs.isRegularFile() && attrs.size() > budget.limits.maxInflatedObjectBytes()) throw GitResourceFiles.failure("worktree-file-budget");
                if (file.getFileName().toString().equals(".gitattributes")) attributes.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        for (Path attribute : attributes) requireNoAttributes(attribute, fingerprint);
    }

    private static void update(MessageDigest digest, String text) { digest.update(text.getBytes(StandardCharsets.UTF_8)); digest.update((byte) 0); }
}
