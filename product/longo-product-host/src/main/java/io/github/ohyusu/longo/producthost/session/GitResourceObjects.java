package io.github.ohyusu.longo.producthost.session;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.dircache.DirCacheCheckout;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.io.AutoCRLFInputStream;

/** Fixed local object import and checkout; no transports, clone, command runner or shared object database. */
final class GitResourceObjects {
    record ClosureReceipt(String baseCommit, String baseTree, long objectCount, long totalInflatedBytes, String closureDigest, long actualBytes) {
        Map<String,Object> facts() {
            return Map.of("phase", "SNAPSHOT_IMPORTED", "baseCommit", baseCommit, "baseTree", baseTree, "objectCount", objectCount,
                    "totalInflatedBytes", totalInflatedBytes, "closureDigest", closureDigest, "actualBytes", actualBytes);
        }
        boolean sameClosure(ClosureReceipt other) { return baseCommit.equals(other.baseCommit) && baseTree.equals(other.baseTree)
                && objectCount == other.objectCount && totalInflatedBytes == other.totalInflatedBytes && closureDigest.equals(other.closureDigest); }
    }
    record CheckoutReceipt(String baseCommit, String baseTree, String indexTree, long actualBytes, String policyDigest) {
        Map<String,Object> facts() { return Map.of("phase", "TARGET_MATERIALIZED", "baseCommit", baseCommit, "baseTree", baseTree,
                "indexTree", indexTree, "actualBytes", actualBytes, "policyDigest", policyDigest); }
    }
    record Entry(String path, FileMode mode, ObjectId objectId, long size) {}
    private record Pending(ObjectId id, int type, int depth) {}

    record DeliveryReceipt(Map<String,Object> facts) {
        DeliveryReceipt { facts = Map.copyOf(facts); }
    }
    static final class DeliveryFailure extends IOException {
        private final Map<String,Object> facts;
        DeliveryFailure(Exception cause, Map<String,Object> facts) {
            super(cause.getMessage(), cause); this.facts = Map.copyOf(facts);
        }
        Map<String,Object> facts() { return facts; }
    }

    /** Read-only closure identity for the reviewed commit, before the original delivery intent is sealed. */
    static ClosureReceipt inspectClosure(Path root, Path workspace, String commit,
            WorkspaceResourcePlan.MaterializationBudget limits, GitResourceSourceInspector inspector) throws IOException {
        inspector.inspect(root, workspace, Optional.of(commit), limits);
        try (var repository = GitResourceSourceInspector.open(root, root.resolve(".git"))) {
            return walk(repository, commit, new GitResourceFiles.Budget(limits), null, null);
        }
    }

    /** Called only under the original delivery attempt's gate and retained source/destination W group. */
    static DeliveryReceipt deliveryImportAndFf(WorkspaceResourcePlan plan, WorkspaceResourceDeliveryAuthority authority,
            GitResourceSourceInspector inspector) throws DeliveryFailure {
        var facts = new LinkedHashMap<String,Object>();
        facts.put("authorityDigest", authority.digest()); facts.put("phase", "NOT_STARTED");
        for (String flag : List.of("objectImportStarted", "objectsImported", "checkoutStarted", "checkoutCompleted", "refUpdateAttempted", "refUpdated")) facts.put(flag, false);
        try {
            authority.validateAgainst(plan);
            inspector.requireUnchanged(plan);
            var reviewed = inspector.inspect(authority.reviewedRepositoryRoot(), authority.reviewedWorkspace(),
                    Optional.of(authority.reviewedCommitOid()), plan.materializationBudget());
            if (!reviewed.checkoutPolicy().equals(plan.checkoutPolicySnapshot())) throw GitResourceFiles.failure("delivery-policy-mismatch");
            var budget = new GitResourceFiles.Budget(plan.materializationBudget());
            try (var source = GitResourceSourceInspector.open(authority.reviewedRepositoryRoot(), authority.reviewedGitDirectory());
                    var destination = GitResourceSourceInspector.open(authority.destinationRepositoryRoot(), authority.destinationGitCommonDirectory())) {
                GitResourceSourceInspector.applyPolicy(source.getConfig(), plan.checkoutPolicySnapshot());
                GitResourceSourceInspector.applyPolicy(destination.getConfig(), plan.checkoutPolicySnapshot());
                requireHead(destination, authority.destinationRef(), authority.expectedOldOid());
                var expected = walk(source, authority.reviewedCommitOid(), budget, null, null);
                if (!expected.baseTree().equals(authority.reviewedTreeOid()) || !expected.closureDigest().equals(authority.reviewedClosureDigest()))
                    throw GitResourceFiles.failure("delivery-reviewed-closure-mismatch");
                List<Entry> oldFiles, newFiles;
                String oldTree;
                try (var reader = source.newObjectReader()) {
                    newFiles = entries(reader, ObjectId.fromString(expected.baseTree()), budget, plan.checkoutPolicySnapshot());
                }
                requireWorkspace(newFiles, plan.sourceWorkspaceRelative());
                try (var reader = destination.newObjectReader()) {
                    oldTree = baseTree(reader, ObjectId.fromString(authority.expectedOldOid()), budget).name();
                    oldFiles = entries(reader, ObjectId.fromString(oldTree), budget, plan.checkoutPolicySnapshot());
                }
                requireClean(destination, oldFiles, plan.checkoutPolicySnapshot(), budget);
                try (var ancestry = new RevWalk(source)) {
                    if (!ancestry.isMergedInto(ancestry.parseCommit(ObjectId.fromString(authority.expectedOldOid())),
                            ancestry.parseCommit(ObjectId.fromString(authority.reviewedCommitOid())))) throw GitResourceFiles.failure("delivery-not-fast-forward");
                }
                // Reserve checkout and current destination before testing creation modes or importing objects.
                budget.reserve(GitResourceFiles.bytes(authority.destinationRepositoryRoot()) + 65536, authority.destinationRepositoryRoot());
                for (Entry file : newFiles) budget.reserve(Math.addExact(Math.multiplyExact(file.size(), 2), 8192), authority.destinationRepositoryRoot());
                GitCheckoutPermissions.inspect(authority.reviewedRepositoryRoot(), authority.destinationRepositoryRoot(),
                        oldFiles, newFiles, plan.checkoutPolicySnapshot(), budget);
                facts.put("phase", "OBJECT_IMPORT_STARTED"); facts.put("objectImportStarted", true);
                try (var inserter = destination.newObjectInserter()) {
                    if (!expected.sameClosure(walk(source, authority.reviewedCommitOid(), budget, inserter, authority.destinationRepositoryRoot())))
                        throw GitResourceFiles.failure("delivery-import-closure-mismatch");
                    inserter.flush();
                }
                if (!expected.sameClosure(walk(destination, authority.reviewedCommitOid(), budget, null, null)))
                    throw GitResourceFiles.failure("delivery-import-closure-mismatch");
                GitResourceFiles.forceTree(authority.destinationGitCommonDirectory().resolve("objects"));
                facts.put("phase", "OBJECTS_IMPORTED"); facts.put("objectsImported", true);
                // Recheck after import, before entering the non-atomic checkout/index/ref sequence.
                requireHead(destination, authority.destinationRef(), authority.expectedOldOid());
                requireClean(destination, oldFiles, plan.checkoutPolicySnapshot(), budget);
                DirCache index = DirCache.lock(destination, null);
                try {
                    requireIndex(index, oldFiles);
                    var permissions = GitCheckoutPermissions.inspect(authority.reviewedRepositoryRoot(), authority.destinationRepositoryRoot(),
                            oldFiles, newFiles, plan.checkoutPolicySnapshot(), budget);
                    var checkout = new DirCacheCheckout(destination, ObjectId.fromString(oldTree), index, ObjectId.fromString(expected.baseTree()));
                    checkout.setFailOnConflict(true);
                    facts.put("phase", "CHECKOUT_STARTED"); facts.put("checkoutStarted", true);
                    if (!GitResourceEnvironment.install().checkout(checkout, permissions)) throw GitResourceFiles.failure("delivery-checkout-incomplete");
                    facts.put("phase", "CHECKOUT_COMPLETED"); facts.put("checkoutCompleted", true);
                    requireClean(destination, newFiles, plan.checkoutPolicySnapshot(), budget);
                    permissions.verify();
                    GitResourceFiles.forceTree(authority.destinationRepositoryRoot());
                    requireHead(destination, authority.destinationRef(), authority.expectedOldOid());
                    var ref = destination.updateRef(authority.destinationRef());
                    ref.setExpectedOldObjectId(ObjectId.fromString(authority.expectedOldOid()));
                    ref.setNewObjectId(ObjectId.fromString(authority.reviewedCommitOid())); ref.disableRefLog();
                    facts.put("phase", "REF_UPDATE_STARTED"); facts.put("refUpdateAttempted", true);
                    var updated = ref.update();
                    if (updated != RefUpdate.Result.FAST_FORWARD && !(updated == RefUpdate.Result.NO_CHANGE && authority.expectedOldOid().equals(authority.reviewedCommitOid())))
                        throw GitResourceFiles.failure("delivery-ref-update-" + updated.name().toLowerCase(Locale.ROOT).replace('_', '-'));
                    facts.put("phase", "REF_UPDATED"); facts.put("refUpdated", true);
                    GitResourceFiles.forceTree(authority.destinationGitCommonDirectory());
                    requireHead(destination, authority.destinationRef(), authority.reviewedCommitOid());
                    requireClean(destination, newFiles, plan.checkoutPolicySnapshot(), budget);
                    permissions.verify();
                    budget.actual(authority.destinationRepositoryRoot());
                    facts.put("destinationHead", authority.reviewedCommitOid()); facts.put("destinationTree", expected.baseTree());
                    facts.put("destinationClean", true); facts.put("phase", "CONFIRMED");
                    return new DeliveryReceipt(facts);
                } finally { index.unlock(); }
            }
        } catch (Exception failure) {
            if (failure instanceof GitCheckoutPermissions.ProbeCleanupFailure) facts.put("phase", "PERMISSIONS_PROBE_CLEANUP_UNCONFIRMED");
            throw new DeliveryFailure(failure, facts);
        }
    }

    private static void requireHead(Repository repository, String branch, String commit) throws IOException {
        var head = repository.exactRef(Constants.HEAD); var ref = repository.exactRef(branch);
        if (head == null || !head.isSymbolic() || !head.getTarget().getName().equals(branch)
                || ref == null || ref.isSymbolic() || ref.getObjectId() == null || !ref.getObjectId().name().equals(commit))
            throw GitResourceFiles.failure("delivery-head-moved");
    }
    private static void requireIndex(DirCache index, List<Entry> files) throws IOException {
        if (index.getEntryCount() != files.size()) throw GitResourceFiles.failure("delivery-index-dirty");
        for (int n = 0; n < files.size(); n++) {
            var actual = index.getEntry(n); var expected = files.get(n);
            if (actual.getStage() != 0 || actual.isSkipWorkTree() || actual.isIntentToAdd() || actual.isAssumeValid()
                    || !actual.getPathString().equals(expected.path()) || !actual.getFileMode().equals(expected.mode())
                    || !actual.getObjectId().equals(expected.objectId())) throw GitResourceFiles.failure("delivery-index-dirty");
        }
    }
    private static void requireClean(Repository repository, List<Entry> files, WorkspaceResourcePlan.CheckoutPolicy policy,
            GitResourceFiles.Budget budget) throws IOException {
        requireIndex(DirCache.read(repository), files);
        verifyCheckout(repository, files, policy, budget);
        requireCheckoutLayout(repository.getWorkTree().toPath(), files);
    }

    static ClosureReceipt importSnapshot(WorkspaceResourcePlan plan, GitResourceSourceInspector inspector) throws IOException {
        inspector.requireUnchanged(plan);
        Path root = plan.targetRepositoryRoot();
        if (GitResourceFiles.present(root)) throw GitResourceFiles.failure("target-conflict");
        var budget = new GitResourceFiles.Budget(plan.materializationBudget());
        Path existingAncestor = targetParentAncestor(plan);
        budget.reserve(0, plan.sourceRepositoryRoot());
        try (Repository source = GitResourceSourceInspector.open(plan.sourceRepositoryRoot(), plan.sourceGitCommonDirectory())) {
            ClosureReceipt expected = walk(source, plan.sourceBaseCommit(), budget, null, null);
            try (var reader = source.newObjectReader()) {
                entries(reader, ObjectId.fromString(expected.baseTree()), budget, plan.checkoutPolicySnapshot());
            }
            // No target is created until the complete source closure and supported base semantics are known.
            budget.reserve(64 * 1024, existingAncestor);
            createTargetParents(plan, budget);
            initialize(plan);
            try (Repository target = GitResourceSourceInspector.open(root, plan.targetGitDirectory()); var inserter = target.newObjectInserter()) {
                ClosureReceipt imported = walk(source, plan.sourceBaseCommit(), budget, inserter, root);
                inserter.flush();
                ClosureReceipt verified = walk(target, plan.sourceBaseCommit(), budget, null, null);
                if (!expected.sameClosure(imported) || !expected.sameClosure(verified)) throw GitResourceFiles.failure("closure-mismatch");
                GitResourceFiles.forceTree(root); budget.actual(root);
                return new ClosureReceipt(expected.baseCommit(), expected.baseTree(), expected.objectCount(), expected.totalInflatedBytes(), expected.closureDigest(), GitResourceFiles.bytes(root));
            }
        }
    }

    static CheckoutReceipt materialize(WorkspaceResourcePlan plan, ClosureReceipt expected) throws IOException {
        if (!expected.baseCommit().equals(plan.sourceBaseCommit())) throw GitResourceFiles.failure("import-receipt-mismatch");
        Path root = plan.targetRepositoryRoot(); Path git = plan.targetGitDirectory();
        requirePrivateCheckoutRoot(root); GitResourceFiles.canonicalDirectory(git);
        GitResourceSourceInspector.requireStorage(git);
        requireInitialized(plan);
        requireTargetObjectLayout(plan, expected.objectCount(), false);
        try (var children = Files.newDirectoryStream(root)) {
            for (Path child : children) if (!child.equals(git)) throw GitResourceFiles.failure("target-checkout-conflict");
        }
        if (GitResourceFiles.present(git.resolve("index")) || GitResourceFiles.present(git.resolve(plan.taskRef()))) throw GitResourceFiles.failure("target-ref-or-index-conflict");
        var budget = new GitResourceFiles.Budget(plan.materializationBudget());
        budget.reserve(GitResourceFiles.bytes(root) + 64 * 1024, root);
        try (Repository target = GitResourceSourceInspector.open(root, git); var reader = target.newObjectReader()) {
            ClosureReceipt current = walk(target, plan.sourceBaseCommit(), budget, null, null);
            if (!expected.sameClosure(current)) throw GitResourceFiles.failure("import-receipt-mismatch");
            List<Entry> files = entries(reader, ObjectId.fromString(current.baseTree()), budget, plan.checkoutPolicySnapshot());
            requireWorkspace(files, plan.sourceWorkspaceRelative());
            DirCache index = DirCache.lock(target, null);
            try {
                var builder = index.builder();
                for (Entry entry : files) {
                    budget.tick(); Path path = root.resolve(entry.path());
                    createParents(root, path.getParent(), budget);
                    budget.reserve(Math.addExact(Math.multiplyExact(entry.size(), 2), 8192), root);
                    if (entry.mode().equals(FileMode.SYMLINK) && plan.checkoutPolicySnapshot().symlinks()) {
                        if (entry.size() > 4096) throw GitResourceFiles.failure("symlink-target-budget");
                        String link = GitResourceFiles.utf8(reader.open(entry.objectId(), Constants.OBJ_BLOB).getBytes(4096));
                        if (link.isEmpty() || link.indexOf('\0') >= 0) throw GitResourceFiles.failure("symlink-target-unsupported");
                        Files.createSymbolicLink(path, Path.of(link)); GitResourceFiles.forceDirectory(path.getParent());
                    } else {
                        try (InputStream raw = reader.open(entry.objectId(), Constants.OBJ_BLOB).openStream();
                                InputStream input = checkoutStream(raw, entry.mode(), plan.checkoutPolicySnapshot());
                                OutputStream output = createCheckoutFile(path, entry.mode())) {
                            byte[] buffer = new byte[32 * 1024]; long count = 0; int read;
                            while ((read = input.read(buffer)) != -1) {
                                budget.tick(); count += read;
                                if (count > entry.size() * 2) throw GitResourceFiles.failure("checkout-size-mismatch"); output.write(buffer, 0, read);
                            }
                        }
                    }
                    var cacheEntry = new DirCacheEntry(entry.path()); cacheEntry.setFileMode(entry.mode()); cacheEntry.setObjectId(entry.objectId());
                    cacheEntry.setLength(Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size());
                    cacheEntry.setLastModified(Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant()); builder.add(cacheEntry);
                }
                builder.finish();
                String indexTree;
                try (var inserter = target.newObjectInserter()) { indexTree = index.writeTree(inserter).name(); inserter.flush(); }
                if (!indexTree.equals(current.baseTree())) throw GitResourceFiles.failure("index-tree-mismatch");
                index.write(); if (!index.commit()) throw GitResourceFiles.failure("index-publish-unknown");
                var ref = target.updateRef(plan.taskRef()); ref.setExpectedOldObjectId(ObjectId.zeroId()); ref.setNewObjectId(ObjectId.fromString(plan.sourceBaseCommit())); ref.disableRefLog();
                if (ref.update() != RefUpdate.Result.NEW) throw GitResourceFiles.failure("task-ref-publish-conflict");
                GitResourceFiles.canonicalDirectory(plan.executionWorkspace());
                verifyCheckout(target, files, plan.checkoutPolicySnapshot(), budget);
                GitResourceFiles.forceTree(root); budget.actual(root);
                return new CheckoutReceipt(current.baseCommit(), current.baseTree(), indexTree, GitResourceFiles.bytes(root), policyDigest(plan.checkoutPolicySnapshot()));
            } finally { index.unlock(); }
        }
    }

    static String policyDigest(WorkspaceResourcePlan.CheckoutPolicy policy) { return GitResourceFiles.digest(("git-resource-policy-v1\0" + policy).getBytes(StandardCharsets.UTF_8)); }

    /** Content verification only. Call in an isolated worker JVM after the original writer has settled. */
    static void verifyReady(WorkspaceResourcePlan plan, ClosureReceipt imported, CheckoutReceipt checkout) throws IOException {
        requirePrivateCheckoutRoot(plan.targetRepositoryRoot()); GitResourceFiles.canonicalDirectory(plan.targetGitDirectory());
        GitResourceFiles.canonicalDirectory(plan.executionWorkspace());
        requireInitialized(plan); GitResourceSourceInspector.requireStorage(plan.targetGitDirectory());
        requireTargetObjectLayout(plan, imported.objectCount(), true);
        if (!checkout.baseCommit().equals(plan.sourceBaseCommit()) || !checkout.baseTree().equals(imported.baseTree())
                || !checkout.indexTree().equals(imported.baseTree()) || !checkout.policyDigest().equals(policyDigest(plan.checkoutPolicySnapshot()))) throw GitResourceFiles.failure("ready-receipt-mismatch");
        var budget = new GitResourceFiles.Budget(plan.materializationBudget());
        try (var repository = GitResourceSourceInspector.open(plan.targetRepositoryRoot(), plan.targetGitDirectory()); var reader = repository.newObjectReader()) {
            if (!imported.sameClosure(walk(repository, plan.sourceBaseCommit(), budget, null, null))) throw GitResourceFiles.failure("closure-mismatch");
            var ref = repository.exactRef(plan.taskRef());
            if (ref == null || ref.isSymbolic() || !ref.getObjectId().name().equals(plan.sourceBaseCommit())) throw GitResourceFiles.failure("task-ref-mismatch");
            var files = entries(reader, ObjectId.fromString(imported.baseTree()), budget, plan.checkoutPolicySnapshot());
            var index = DirCache.read(repository);
            if (index.getEntryCount() != files.size()) throw GitResourceFiles.failure("index-tree-mismatch");
            for (int n = 0; n < files.size(); n++) {
                var actual = index.getEntry(n); var expected = files.get(n);
                if (actual.getStage() != 0 || actual.isSkipWorkTree() || actual.isIntentToAdd() || actual.isAssumeValid()
                        || !actual.getPathString().equals(expected.path()) || !actual.getFileMode().equals(expected.mode())
                        || !actual.getObjectId().equals(expected.objectId())) throw GitResourceFiles.failure("index-tree-mismatch");
            }
            verifyCheckout(repository, files, plan.checkoutPolicySnapshot(), budget);
            requireCheckoutLayout(plan.targetRepositoryRoot(), files);
            if (GitResourceFiles.bytes(plan.targetRepositoryRoot()) != checkout.actualBytes()) throw GitResourceFiles.failure("target-bytes-changed");
            budget.actual(plan.targetRepositoryRoot());
        }
    }

    static ObjectId baseTree(ObjectReader reader, ObjectId commit, GitResourceFiles.Budget budget) throws IOException {
        byte[] bytes = metadata(reader, commit, Constants.OBJ_COMMIT, budget, 1);
        new ObjectChecker().check(commit, Constants.OBJ_COMMIT, bytes);
        String header = new String(bytes, 0, Math.min(bytes.length, 46), StandardCharsets.US_ASCII);
        if (!header.startsWith("tree ") || header.length() < 46 || header.charAt(45) != '\n') throw GitResourceFiles.failure("commit-tree-invalid");
        return ObjectId.fromString(header.substring(5, 45));
    }

    private static ClosureReceipt walk(Repository repository, String base, GitResourceFiles.Budget budget, ObjectInserter destination, Path target) throws IOException {
        var queue = new ArrayDeque<Pending>(); var visited = new HashSet<ObjectId>();
        queue.add(new Pending(ObjectId.fromString(base), Constants.OBJ_COMMIT, 0));
        MessageDigest closure = GitResourceFiles.sha256(); long count = 0, inflated = 0; String baseTree = null;
        try (var reader = repository.newObjectReader()) {
            while (!queue.isEmpty()) {
                Pending pending = queue.removeFirst(); if (!visited.add(pending.id())) continue;
                requireLoosePath(repository.getCommonDirectory().toPath().resolve("objects"), pending.id());
                ObjectLoader loader = reader.open(pending.id(), pending.type()); long size = loader.getSize();
                budget.object(++count, size, pending.type());
                if (queue.size() > budget.limits.maxObjects() || queue.size() > budget.limits.maxWorkerHeapBytes() / 1024) throw GitResourceFiles.failure("memory-budget");
                if (pending.depth() > budget.limits.maxTreeDepth()) throw GitResourceFiles.failure("tree-depth-budget");
                inflated = Math.addExact(inflated, size);
                closure.update((pending.id().name() + " " + pending.type() + " " + size + "\n").getBytes(StandardCharsets.US_ASCII));
                if (pending.type() != Constants.OBJ_BLOB) {
                    byte[] bytes = loader.getBytes((int) Math.min(Integer.MAX_VALUE - 1L, budget.limits.maxWorkerHeapBytes() / 8));
                    new ObjectChecker().setSafeForMacOS(true).setSafeForWindows(true).check(pending.id(), pending.type(), bytes);
                    if (pending.type() == Constants.OBJ_COMMIT) {
                        int offset = 0;
                        while (offset < bytes.length && bytes[offset] != '\n') {
                            int end = offset; while (end < bytes.length && bytes[end] != '\n') end++;
                            String line = new String(bytes, offset, end - offset, StandardCharsets.US_ASCII);
                            if (line.startsWith("tree ")) {
                                ObjectId tree = ObjectId.fromString(line.substring(5)); queue.add(new Pending(tree, Constants.OBJ_TREE, 0)); if (baseTree == null) baseTree = tree.name();
                            } else if (line.startsWith("parent ")) queue.add(new Pending(ObjectId.fromString(line.substring(7)), Constants.OBJ_COMMIT, 0));
                            offset = end + 1;
                        }
                    } else if (pending.type() == Constants.OBJ_TREE) {
                        int offset = 0;
                        while (offset < bytes.length) {
                            int space = offset; while (bytes[space] != ' ') space++;
                            int mode = Integer.parseInt(new String(bytes, offset, space - offset, StandardCharsets.US_ASCII), 8);
                            int nul = space + 1; while (bytes[nul] != 0) nul++;
                            ObjectId child = ObjectId.fromRaw(bytes, nul + 1); FileMode fileMode = FileMode.fromBits(mode);
                            if (!fileMode.equals(FileMode.GITLINK)) queue.add(new Pending(child, fileMode.getObjectType(), pending.depth() + 1));
                            offset = nul + 21;
                        }
                    } else throw GitResourceFiles.failure("object-type-unsupported");
                }
                if (destination != null) {
                    // Conservative peak charge includes compressed temporary + final object and filesystem overhead.
                    budget.reserve(Math.addExact(Math.multiplyExact(size + size / 1000 + 128, 2), 8192), target);
                    try (InputStream input = new DeadlineInputStream(loader.openStream(), budget)) {
                        if (!destination.insert(pending.type(), size, input).equals(pending.id())) throw GitResourceFiles.failure("object-identity-mismatch");
                    }
                } else {
                    try (InputStream input = new DeadlineInputStream(loader.openStream(), budget); var formatter = new ObjectInserter.Formatter()) {
                        if (!formatter.idFor(pending.type(), size, input).equals(pending.id())) throw GitResourceFiles.failure("object-identity-mismatch");
                    }
                }
            }
        }
        if (baseTree == null) throw GitResourceFiles.failure("base-tree-missing");
        return new ClosureReceipt(base, baseTree, count, inflated, HexFormat.of().formatHex(closure.digest()), target == null ? 0 : GitResourceFiles.bytes(target));
    }

    static List<Entry> entries(ObjectReader reader, ObjectId tree, GitResourceFiles.Budget budget, WorkspaceResourcePlan.CheckoutPolicy policy) throws IOException {
        var result = new ArrayList<Entry>(); var paths = new HashSet<String>(); long count = 0;
        budget.object(1, reader.getObjectSize(tree, Constants.OBJ_TREE), Constants.OBJ_TREE);
        try (var walk = new TreeWalk(reader)) {
            walk.addTree(tree); walk.setRecursive(false);
            while (walk.next()) {
                budget.paths(++count, walk.getDepth() + 1);
                byte[] rawPath = walk.getRawPath(); String path = GitResourceFiles.utf8(rawPath);
                if (rawPath.length > 4096) throw GitResourceFiles.failure("path-length-budget");
                new ObjectChecker().setSafeForMacOS(true).setSafeForWindows(true).checkPath(path);
                String identity = Normalizer.normalize(path, Normalizer.Form.NFD).toLowerCase(Locale.ROOT);
                if (!paths.add(identity)) throw GitResourceFiles.failure("checkout-path-collision");
                if (walk.isSubtree()) { budget.object(count, reader.getObjectSize(walk.getObjectId(0), Constants.OBJ_TREE), Constants.OBJ_TREE); walk.enterSubtree(); continue; }
                FileMode mode = walk.getFileMode(0);
                if (!Set.of(FileMode.REGULAR_FILE, FileMode.EXECUTABLE_FILE, FileMode.SYMLINK).contains(mode)) throw GitResourceFiles.failure("submodule-or-mode-unsupported");
                ObjectId oid = walk.getObjectId(0); long size = reader.getObjectSize(oid, Constants.OBJ_BLOB); budget.object(count, size, Constants.OBJ_BLOB);
                if (walk.getNameString().equals(".gitattributes")) {
                    if (mode.equals(FileMode.SYMLINK) || size > 256 * 1024) throw GitResourceFiles.failure("attributes-not-qualified");
                    GitResourceSourceInspector.requireSupportedAttributes(reader.open(oid, Constants.OBJ_BLOB).getBytes(256 * 1024));
                }
                if (mode.equals(FileMode.SYMLINK) && policy.symlinks() && size > 4096) throw GitResourceFiles.failure("symlink-target-budget");
                result.add(new Entry(path, mode, oid, size));
            }
        }
        return result;
    }

    private static byte[] metadata(ObjectReader reader, ObjectId id, int type, GitResourceFiles.Budget budget, long count) throws IOException {
        ObjectLoader loader = reader.open(id, type); budget.object(count, loader.getSize(), type);
        return loader.getBytes((int) Math.min(Integer.MAX_VALUE - 1L, budget.limits.maxWorkerHeapBytes() / 8));
    }
    private static InputStream checkoutStream(InputStream raw, FileMode mode, WorkspaceResourcePlan.CheckoutPolicy policy) {
        return !mode.equals(FileMode.SYMLINK) && policy.autoCrlf() == WorkspaceResourcePlan.AutoCrlf.TRUE ? new AutoCRLFInputStream(raw, true) : raw;
    }
    private static void verifyCheckout(Repository repository, List<Entry> entries, WorkspaceResourcePlan.CheckoutPolicy policy, GitResourceFiles.Budget budget) throws IOException {
        try (var reader = repository.newObjectReader()) {
            for (Entry entry : entries) {
                Path file = repository.getWorkTree().toPath().resolve(entry.path()); budget.tick();
                if (policy.fileMode() && !entry.mode().equals(FileMode.SYMLINK)
                        && Files.isExecutable(file) != entry.mode().equals(FileMode.EXECUTABLE_FILE))
                    throw GitResourceFiles.failure("checkout-mode-mismatch");
                if (entry.mode().equals(FileMode.SYMLINK) && policy.symlinks()) {
                    if (!Files.isSymbolicLink(file) || !Files.readSymbolicLink(file).toString().equals(GitResourceFiles.utf8(reader.open(entry.objectId()).getBytes(4096)))) throw GitResourceFiles.failure("checkout-content-mismatch");
                } else {
                    try (InputStream raw = reader.open(entry.objectId()).openStream(); InputStream expected = checkoutStream(raw, entry.mode(), policy);
                            InputStream actual = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                        byte[] a = new byte[32768], b = new byte[32768]; int n;
                        while ((n = expected.readNBytes(a, 0, a.length)) > 0) { budget.tick(); int m = actual.readNBytes(b, 0, n); if (m != n || !Arrays.equals(a, 0, n, b, 0, n)) throw GitResourceFiles.failure("checkout-content-mismatch"); }
                        if (actual.read() != -1) throw GitResourceFiles.failure("checkout-content-mismatch");
                    }
                }
            }
        }
    }
    private static void requireWorkspace(List<Entry> entries, String relative) throws IOException {
        if (!relative.equals(".") && entries.stream().noneMatch(entry -> entry.path().startsWith(relative + "/"))) throw GitResourceFiles.failure("workspace-not-in-base-tree");
    }

    private static OutputStream createCheckoutFile(Path path, FileMode mode) throws IOException {
        // Apply the checkout's creation mask atomically, inside its owner-only root.
        var requested = PosixFilePermissions.fromString(mode.equals(FileMode.EXECUTABLE_FILE) ? "rwxrwxrwx" : "rw-rw-rw-");
        return Channels.newOutputStream(Files.newByteChannel(path,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(requested)));
    }

    private static void requirePrivateCheckoutRoot(Path root) throws IOException {
        GitResourceFiles.canonicalDirectory(root);
        if (!Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------"))) {
            throw GitResourceFiles.failure("target-checkout-root-not-private");
        }
    }

    private static void createParents(Path root, Path path, GitResourceFiles.Budget budget) throws IOException {
        if (path.equals(root)) return;
        createParents(root, path.getParent(), budget);
        if (!GitResourceFiles.present(path)) { budget.reserve(8192, root); GitResourceFiles.mkdir(path); }
        else GitResourceFiles.canonicalDirectory(path);
    }
    private static String config(WorkspaceResourcePlan plan) {
        var config = new Config(); config.setInt("core", null, "repositoryformatversion", 0); config.setBoolean("core", null, "bare", false);
        config.setBoolean("core", null, "logallrefupdates", false); GitResourceSourceInspector.applyPolicy(config, plan.checkoutPolicySnapshot()); return config.toText();
    }
    private static void initialize(WorkspaceResourcePlan plan) throws IOException {
        Path root = plan.targetRepositoryRoot(), git = plan.targetGitDirectory(); GitResourceFiles.mkdir(root); GitResourceFiles.mkdir(git);
        for (String directory : List.of("objects", "objects/info", "objects/pack", "refs", "refs/heads", WorkspaceResourcePlan.TASK_REF_DIRECTORY)) GitResourceFiles.mkdir(git.resolve(directory));
        GitResourceFiles.writeNew(git.resolve("config"), config(plan).getBytes(StandardCharsets.UTF_8));
        GitResourceFiles.writeNew(git.resolve("HEAD"), ("ref: " + plan.taskRef() + "\n").getBytes(StandardCharsets.US_ASCII));
    }
    private static Path targetParentAncestor(WorkspaceResourcePlan plan) throws IOException {
        Path parent = plan.targetRepositoryRoot().getParent();
        if (GitResourceFiles.present(parent)) { GitResourceFiles.canonicalDirectory(parent); return parent; }
        Path store = parent.getParent(), managed = store == null ? null : store.getParent(), ancestor = managed == null ? null : managed.getParent();
        String sourceKey = GitResourceFiles.digest(plan.sourceRepositoryRoot().toString().getBytes(StandardCharsets.UTF_8));
        if (ancestor == null || !parent.getFileName().toString().equals(sourceKey) || !store.getFileName().toString().equals(plan.storeId().toString())
                || !managed.getFileName().toString().equals("managed-workspaces")) throw GitResourceFiles.failure("target-parent-layout-invalid");
        GitResourceFiles.canonicalDirectory(ancestor); return ancestor;
    }
    private static void createTargetParents(WorkspaceResourcePlan plan, GitResourceFiles.Budget budget) throws IOException {
        Path parent = plan.targetRepositoryRoot().getParent();
        if (GitResourceFiles.present(parent)) { GitResourceFiles.canonicalDirectory(parent); return; }
        Path store = parent.getParent(), managed = store.getParent(); targetParentAncestor(plan);
        for (Path directory : List.of(managed, store, parent)) {
            budget.reserve(8192, directory.getParent());
            try { GitResourceFiles.mkdir(directory); }
            catch (FileAlreadyExistsException concurrentSibling) { GitResourceFiles.canonicalDirectory(directory); }
            if (!Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------")))
                throw GitResourceFiles.failure("target-parent-not-private");
        }
    }
    private static void requireInitialized(WorkspaceResourcePlan plan) throws IOException {
        if (!Arrays.equals(GitResourceFiles.read(plan.targetGitDirectory().resolve("config"), 65536), config(plan).getBytes(StandardCharsets.UTF_8))
                || !Arrays.equals(GitResourceFiles.read(plan.targetGitDirectory().resolve("HEAD"), 4096), ("ref: " + plan.taskRef() + "\n").getBytes(StandardCharsets.US_ASCII))) throw GitResourceFiles.failure("target-initialization-mismatch");
    }
    private static void requireLoosePath(Path objects, ObjectId id) throws IOException {
        Path prefix = objects.resolve(id.name().substring(0, 2));
        if (GitResourceFiles.present(prefix)) {
            GitResourceFiles.canonicalDirectory(prefix); Path object = prefix.resolve(id.name().substring(2));
            if (GitResourceFiles.present(object) && (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS) || !object.toRealPath().equals(object))) throw GitResourceFiles.failure("object-path-symlink");
        }
    }
    private static void requireTargetObjectLayout(WorkspaceResourcePlan plan, long expectedObjects, boolean checkedOut) throws IOException {
        Path git = plan.targetGitDirectory(); final long[] objects = {0};
        Files.walkFileTree(git, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                String relative = git.relativize(directory).toString();
                if (!relative.isEmpty() && !Set.of("objects", "objects/info", "objects/pack", "refs", "refs/heads", WorkspaceResourcePlan.TASK_REF_DIRECTORY).contains(relative)
                        && !relative.matches("objects/[0-9a-f]{2}")) throw GitResourceFiles.failure("target-unknown-prefix");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                String relative = git.relativize(file).toString();
                boolean object = relative.matches("objects/[0-9a-f]{2}/[0-9a-f]{38}");
                if (!attrs.isRegularFile() || ((Number) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() != 1
                        || !(object || relative.equals("config") || relative.equals("HEAD") || (checkedOut && (relative.equals("index") || relative.equals(plan.taskRef())))))
                    throw GitResourceFiles.failure("target-unknown-prefix");
                if (object && ++objects[0] > expectedObjects) throw GitResourceFiles.failure("target-extra-objects");
                return FileVisitResult.CONTINUE;
            }
        });
        if (objects[0] != expectedObjects) throw GitResourceFiles.failure("target-object-count-mismatch");
    }
    private static void requireCheckoutLayout(Path root, List<Entry> entries) throws IOException {
        var expected = new HashSet<String>(); for (Entry entry : entries) expected.add(entry.path());
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, java.nio.file.attribute.BasicFileAttributes attrs) {
                return directory.equals(root.resolve(".git")) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                if (!expected.remove(root.relativize(file).toString())) throw GitResourceFiles.failure("target-unexpected-worktree-entry");
                return FileVisitResult.CONTINUE;
            }
        });
        if (!expected.isEmpty()) throw GitResourceFiles.failure("target-missing-worktree-entry");
    }
    private static final class DeadlineInputStream extends FilterInputStream {
        private final GitResourceFiles.Budget budget;
        DeadlineInputStream(InputStream input, GitResourceFiles.Budget budget) { super(input); this.budget = budget; }
        @Override public int read() throws IOException { budget.tick(); return in.read(); }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException { budget.tick(); return in.read(bytes, offset, Math.min(length, 32768)); }
    }
}
