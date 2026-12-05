package io.github.ohyusu.longo.producthost.session;

import java.nio.file.*;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.*;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.session.file.SessionStorageKey;

/** Package-level implementation fixture. The process/gate contract is tested separately through main. */
public final class GitResourceWorkerFixture {
    public static void main(String[] arguments) throws Exception {
        Path source = Path.of(arguments[0]), output = Path.of(arguments[1]);
        var budget = budget(10000, 64L << 20);
        var inspector = new GitResourceSourceInspector(new GitResourceSourceInspector.ConfigurationSources(List.of(), List.of()));
        var snapshot = inspector.inspect(source, source, budget);
        if (!snapshot.dirty()) throw new AssertionError("Source dirty/untracked fixture was not observed");
        var first = plan(snapshot, output.resolve("first"), budget);
        var second = plan(snapshot, output.resolve("second"), budget);
        var closure1 = GitResourceObjects.importSnapshot(first, inspector);
        var closure2 = GitResourceObjects.importSnapshot(second, inspector);
        if (!closure1.sameClosure(closure2)) throw new AssertionError("Independent closure differs");
        Files.move(source, source.resolveSibling(source.getFileName() + "-moved"));
        var checkout1 = GitResourceObjects.materialize(first, closure1);
        var checkout2 = GitResourceObjects.materialize(second, closure2);
        GitResourceObjects.verifyReady(first, closure1, checkout1);
        GitResourceObjects.verifyReady(second, closure2, checkout2);
        Path text = first.targetRepositoryRoot().resolve("text.txt");
        byte[] original = Files.readAllBytes(text); var timestamp = Files.getLastModifiedTime(text);
        byte[] changed = original.clone(); changed[0] ^= 1; Files.write(text, changed); Files.setLastModifiedTime(text, timestamp);
        try { GitResourceObjects.verifyReady(first, closure1, checkout1); throw new AssertionError("Same-size/mtime content change accepted"); }
        catch (java.io.IOException expected) { if (!expected.getMessage().equals("session.git-checkout-content-mismatch")) throw expected; }
        if (!java.util.Arrays.equals(Files.readAllBytes(text), changed)) throw new AssertionError("Read-only verifier changed target");
        Files.write(text, original); Files.setLastModifiedTime(text, timestamp);
        var result = new LinkedHashMap<String,Object>();
        result.put("first", checkout1.facts()); result.put("second", checkout2.facts()); result.put("closure", closure1.facts());
        result.put("sourceDirty", snapshot.dirty()); result.put("sourceCapabilityDigest", snapshot.capabilityDigest());
        result.put("sameSizeAndMtimeContentTamperRejectedWithoutWrites", true);
        System.out.println(new String(WorkspaceResourceDocuments.encode(result, 65536), java.nio.charset.StandardCharsets.UTF_8));
    }
    static WorkspaceResourcePlan.MaterializationBudget budget(long objects, long bytes) {
        return new WorkspaceResourcePlan.MaterializationBudget(bytes, bytes * 4, objects, 4L << 20, 128L << 20,
                32, 10000, 30000, 1, new BigDecimal("0.000001"), 2);
    }
    static WorkspaceResourcePlan plan(GitResourceSourceInspector.Snapshot source, Path target, WorkspaceResourcePlan.MaterializationBudget budget) {
        SessionId owner = SessionId.of("fixture-" + target.getFileName());
        return new WorkspaceResourcePlan(UUID.randomUUID(), 1, owner, SessionStorageKey.of(owner), UUID.randomUUID(),
                source.repositoryRoot(), source.gitCommonDirectory(), source.workspaceRelative(), source.baseBranch(), source.baseCommit(), source.dirty(),
                source.capabilityDigest(), source.checkoutPolicy(), target, target.resolve(".git"), target, "refs/heads/compileflow/task", budget, Instant.now());
    }
}
