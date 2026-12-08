package io.github.ohyusu.longo.producthost.session;

import java.nio.file.*;
import java.util.*;

/** Real local repositories; this fixture does not claim Host grant/settlement or target-verifier qualification. */
public final class GitResourceDeliveryFixture {
    public static void main(String[] arguments) throws Exception {
        Path destination = Path.of(arguments[0]), reviewed = Path.of(arguments[1]); String scenario = arguments[2];
        var inspector = new GitResourceSourceInspector(new GitResourceSourceInspector.ConfigurationSources(List.of(), List.of()));
        var budget = GitResourceWorkerFixture.budget(10000, 64L << 20);
        var snapshot = inspector.inspect(destination, destination, budget);
        if (snapshot.dirty()) throw new AssertionError("Initial destination is dirty");
        var plan = GitResourceWorkerFixture.plan(snapshot, reviewed, budget);
        var observed = inspector.inspect(reviewed, reviewed, budget);
        var closure = GitResourceObjects.inspectClosure(reviewed, reviewed, observed.baseCommit(), budget, inspector);
        var authority = new WorkspaceResourceDeliveryAuthority("delivery-fixture", "1".repeat(64), "2".repeat(64),
                plan.ownerSessionId(), "run-fixture", WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(plan)),
                reviewed, reviewed.resolve(".git"), reviewed, closure.baseCommit(), closure.baseTree(),
                scenario.equals("wrong-closure") ? "0".repeat(64) : closure.closureDigest(),
                destination, destination.resolve(".git"), destination, snapshot.baseBranch().orElseThrow(), snapshot.baseCommit());
        if (scenario.equals("dirty")) {
            Path file = destination.resolve("text.txt"); var mtime = Files.getLastModifiedTime(file);
            byte[] bytes = Files.readAllBytes(file); bytes[0] ^= 1; Files.write(file, bytes); Files.setLastModifiedTime(file, mtime);
        } else if (scenario.equals("moved")) {
            try (var repository = GitResourceSourceInspector.open(destination, destination.resolve(".git"))) {
                var parent = repository.resolve("HEAD^1");
                Files.writeString(destination.resolve(".git").resolve(snapshot.baseBranch().orElseThrow()), parent.name() + "\n");
            }
        } else if (scenario.equals("index-lock")) Files.writeString(destination.resolve(".git/index.lock"), "foreign index lock\n");
        else if (scenario.equals("ref-lock")) Files.writeString(destination.resolve(".git").resolve(snapshot.baseBranch().orElseThrow() + ".lock"), "foreign ref lock\n");
        else if (scenario.equals("reviewed-moved")) {
            Files.writeString(reviewed.resolve(".git/refs/heads/longo/task"), snapshot.baseCommit() + "\n");
            Files.writeString(reviewed.resolve("untracked-after-review.txt"), "not in original delivery\n");
        }
        var before = fingerprint(destination);
        var reviewedBefore = fingerprint(reviewed);
        var facts = new LinkedHashMap<String,Object>(); boolean success;
        try { facts.putAll(GitResourceObjects.deliveryImportAndFf(plan, authority, inspector).facts()); success = true; }
        catch (GitResourceObjects.DeliveryFailure failure) { facts.putAll(failure.facts()); facts.put("reason", failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage()); success = false; }
        if (!reviewedBefore.equals(fingerprint(reviewed))) throw new AssertionError("Delivery changed reviewed repository");
        if (scenario.equals("success") || scenario.equals("reviewed-moved")) {
            if (!success || !"CONFIRMED".equals(facts.get("phase")) || !Boolean.TRUE.equals(facts.get("destinationClean"))) throw new AssertionError(facts);
        } else {
            if (success || "CONFIRMED".equals(facts.get("phase"))) throw new AssertionError("False confirmed result " + facts);
            if (Set.of("dirty", "moved", "wrong-closure", "permissions-mismatch").contains(scenario)) {
                if (!before.equals(fingerprint(destination)) || !"NOT_STARTED".equals(facts.get("phase"))) throw new AssertionError("Write before rejection " + facts);
                if (scenario.equals("permissions-mismatch") && !"session.git-delivery-file-permissions-mismatch".equals(facts.get("reason")))
                    throw new AssertionError("Incorrect permission rejection " + facts);
                facts.put("destinationUnchanged", true);
            } else if (scenario.equals("index-lock")) {
                if (!"OBJECTS_IMPORTED".equals(facts.get("phase")) || !Boolean.TRUE.equals(facts.get("objectsImported"))
                        || !Boolean.FALSE.equals(facts.get("checkoutStarted"))) throw new AssertionError(facts);
            } else if (scenario.equals("ref-lock")) {
                if (!"REF_UPDATE_STARTED".equals(facts.get("phase")) || !Boolean.TRUE.equals(facts.get("checkoutCompleted"))
                        || !Boolean.FALSE.equals(facts.get("refUpdated"))) throw new AssertionError(facts);
            }
        }
        facts.put("observedSuccess", success);
        System.out.println(new String(WorkspaceResourceDocuments.encode(facts, 32768), java.nio.charset.StandardCharsets.UTF_8));
    }
    private static Map<String,String> fingerprint(Path root) throws Exception {
        var values = new TreeMap<String,String>();
        try (var walk = Files.walk(root)) {
            for (var file : walk.toList()) {
                String value = Files.isSymbolicLink(file) ? "link:" + Files.readSymbolicLink(file)
                        : Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? GitResourceFiles.digest(Files.readAllBytes(file)) : "directory";
                values.put(root.relativize(file).toString(), Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS) + ":" + value);
            }
        }
        return values;
    }
}
