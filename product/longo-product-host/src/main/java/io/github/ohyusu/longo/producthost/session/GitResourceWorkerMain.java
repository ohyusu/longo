package io.github.ohyusu.longo.producthost.session;

import static io.github.ohyusu.longo.api.identity.ExactTextDigests.updateFramed;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Dedicated fixed worker entrypoint. Never invoke main in the Product Host JVM: it always halts. */
public final class GitResourceWorkerMain {
    // Exactly one FD for this gate inode. Neither field is closed/unlocked; both live until Runtime.halt.
    private static FileChannel originalGate;
    private static FileLock originalGateLock;
    private GitResourceWorkerMain() {}

    public static void main(String[] arguments) {
        int exit = 70;
        try {
            requireStartup(); GitResourceEnvironment.install();
            if (arguments.length > 0 && arguments[0].equals("READ_ONLY_INSPECT")) startDeadline(30_000);
            if (arguments.length == 4 && arguments[0].equals("READ_ONLY_INSPECT") && arguments[1].equals("READY")) {
                verifyReady(WorkspaceResourcePlan.absolute(Path.of(arguments[2])), UUID.fromString(arguments[3]));
                emit(Map.of("outcome", "VERIFIED")); exit = 0;
            } else if (arguments.length == 5 && arguments[0].equals("READ_ONLY_INSPECT") && arguments[1].equals("CLOSURE")) {
                if (!arguments[4].matches("[0-9a-f]{40}")) throw GitResourceFiles.failure("base-identity-invalid");
                var facts = new LinkedHashMap<String,Object>(GitResourceObjects.inspectClosure(WorkspaceResourcePlan.absolute(Path.of(arguments[2])),
                        WorkspaceResourcePlan.absolute(Path.of(arguments[3])), arguments[4], inspectionBudget(), inspector()).facts());
                facts.put("phase", "CLOSURE_VERIFIED"); emit(facts); exit = 0;
            } else if (arguments.length == 5 && arguments[0].equals("READ_ONLY_INSPECT") && arguments[1].equals("FIXED")) {
                if (!arguments[4].matches("[0-9a-f]{40}")) throw GitResourceFiles.failure("base-identity-invalid");
                emitSnapshot(inspector().inspect(WorkspaceResourcePlan.absolute(Path.of(arguments[2])), WorkspaceResourcePlan.absolute(Path.of(arguments[3])),
                        Optional.of(arguments[4]), inspectionBudget())); exit = 0;
            } else if (arguments.length == 4 && arguments[0].equals("READ_ONLY_INSPECT") && arguments[1].equals("DESTINATION")) {
                emitSnapshot(inspector().inspectDestination(WorkspaceResourcePlan.absolute(Path.of(arguments[2])),
                        WorkspaceResourcePlan.absolute(Path.of(arguments[3])), inspectionBudget()));
                exit = 0;
            } else if (arguments.length != 3) throw GitResourceFiles.failure("worker-arguments-invalid");
            else if (arguments[0].equals("READ_ONLY_INSPECT")) {
                Path source = WorkspaceResourcePlan.absolute(Path.of(arguments[1]));
                Path workspace = WorkspaceResourcePlan.absolute(Path.of(arguments[2]));
                var snapshot = inspector().inspect(source, workspace, inspectionBudget());
                emitSnapshot(snapshot);
                exit = 0;
            } else if (arguments[0].equals("EXECUTE") || arguments[0].equals("REVOKE_AND_SETTLE")) {
                exit = gated(arguments[0], WorkspaceResourcePlan.absolute(Path.of(arguments[1])), UUID.fromString(arguments[2]));
            } else throw GitResourceFiles.failure("worker-mode-invalid");
        } catch (Throwable failure) {
            // A lost/unknown state write is never converted to settlement or rollback.
            try { emit(Map.of("outcome", "UNKNOWN", "reason", reason(failure))); } catch (Throwable ignored) { /* halt even if the output sink fails */ }
        }
        Runtime.getRuntime().halt(exit);
    }

    private static void emitSnapshot(GitResourceSourceInspector.Snapshot snapshot) throws IOException {
        emit(Map.of("repositoryRoot", snapshot.repositoryRoot().toString(), "gitCommonDirectory", snapshot.gitCommonDirectory().toString(),
                "workspaceRelative", snapshot.workspaceRelative(), "baseCommit", snapshot.baseCommit(), "baseTree", snapshot.baseTree(),
                "dirty", snapshot.dirty(), "capabilityDigest", snapshot.capabilityDigest(), "baseBranch", snapshot.baseBranch().orElse(""),
                "checkoutPolicy", Map.of("fileMode", snapshot.checkoutPolicy().fileMode(), "symlinks", snapshot.checkoutPolicy().symlinks(),
                        "autoCrlf", snapshot.checkoutPolicy().autoCrlf().name(), "eol", snapshot.checkoutPolicy().eol().name())));
    }

    private static void verifyReady(Path attemptPath, UUID attemptId) throws IOException {
        var grant = WorkspaceResourceAttempt.requireGrant(attemptPath, attemptId); requireRuntime(grant);
        if (grant.state().phase() != WorkspaceResourceAttempt.Phase.SETTLED
                || grant.state().binding().action() != WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE
                || grant.state().observedResult().isEmpty() || !grant.state().observedResult().orElseThrow().outcome().equals("SUCCESS"))
            throw GitResourceFiles.failure("ready-observation-unconfirmed");
        var facts = grant.state().observedResult().orElseThrow().facts();
        if (!"TARGET_MATERIALIZED".equals(facts.get("phase"))) throw GitResourceFiles.failure("ready-observation-unconfirmed");
        var imported = WorkspaceResourceAttempt.requireImportedClosure(attemptPath, grant.plan()).facts();
        var closure = new GitResourceObjects.ClosureReceipt((String) imported.get("baseCommit"), (String) imported.get("baseTree"),
                number(imported, "objectCount"), number(imported, "totalInflatedBytes"), (String) imported.get("closureDigest"), number(imported, "actualBytes"));
        var checkout = new GitResourceObjects.CheckoutReceipt((String) facts.get("baseCommit"), (String) facts.get("baseTree"), (String) facts.get("indexTree"),
                number(facts, "actualBytes"), (String) facts.get("policyDigest"));
        GitResourceObjects.verifyReady(grant.plan(), closure, checkout);
    }

    private static int gated(String mode, Path attemptPath, UUID attemptId) throws IOException {
        var before = WorkspaceResourceAttempt.requireGrant(attemptPath, attemptId);
        requireRuntime(before);
        originalGate = FileChannel.open(before.gatePath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        originalGateLock = originalGate.tryLock(0, Long.MAX_VALUE, false);
        if (originalGateLock == null) { emit(Map.of("outcome", "ACTIVE_OR_UNKNOWN")); return 75; }
        var grant = WorkspaceResourceAttempt.requireGrant(attemptPath, attemptId);
        if (!before.equals(grant)) throw GitResourceFiles.failure("grant-changed");
        requireRuntime(grant);
        var state = grant.state();
        if (mode.equals("REVOKE_AND_SETTLE")) {
            if (state.phase() != WorkspaceResourceAttempt.Phase.SETTLED) {
                if (state.phase() != WorkspaceResourceAttempt.Phase.REVOKED) {
                    var revoked = state.revoked(); WorkspaceResourceAttempt.transition(attemptPath, state, revoked); state = revoked;
                }
                WorkspaceResourceAttempt.transition(attemptPath, state, state.settled());
            }
            emit(Map.of("outcome", "SETTLED", "attemptId", attemptId.toString())); return 0;
        }
        if (state.phase() != WorkspaceResourceAttempt.Phase.PREPARED) throw GitResourceFiles.failure("attempt-not-prepared");
        var entered = state.entered("jvm:" + ProcessHandle.current().pid() + ":" + UUID.randomUUID());
        WorkspaceResourceAttempt.transition(attemptPath, state, entered);
        startDeadline(grant.plan().materializationBudget().attemptDeadlineMillis());
        WorkspaceResourceAttempt.ObservedResult result;
        try {
            Map<String,Object> facts = switch (state.binding().action()) {
                case SNAPSHOT_IMPORT -> GitResourceObjects.importSnapshot(grant.plan(), inspector()).facts();
                case TARGET_MATERIALIZE -> {
                    var f = WorkspaceResourceAttempt.requireImportedClosure(attemptPath, grant.plan()).facts();
                    var receipt = new GitResourceObjects.ClosureReceipt((String) f.get("baseCommit"), (String) f.get("baseTree"),
                            number(f, "objectCount"), number(f, "totalInflatedBytes"), (String) f.get("closureDigest"), number(f, "actualBytes"));
                    yield GitResourceObjects.materialize(grant.plan(), receipt).facts();
                }
                case DELIVERY_IMPORT_AND_FF -> GitResourceObjects.deliveryImportAndFf(grant.plan(),
                        state.binding().deliveryAuthority().orElseThrow(), inspector()).facts();
            };
            result = new WorkspaceResourceAttempt.ObservedResult("SUCCESS", facts);
        } catch (GitResourceObjects.DeliveryFailure failed) {
            var facts = new LinkedHashMap<String,Object>(failed.facts()); facts.put("reason", reason(failed));
            result = new WorkspaceResourceAttempt.ObservedResult("FAILED", facts);
        } catch (Exception failed) {
            result = new WorkspaceResourceAttempt.ObservedResult("FAILED", Map.of("reason", reason(failed)));
        }
        WorkspaceResourceAttempt.transition(attemptPath, entered, entered.observed(result));
        emit(Map.of("outcome", "OBSERVED", "result", result.outcome(), "attemptId", attemptId.toString()));
        return result.outcome().equals("SUCCESS") ? 0 : 1;
    }

    private static long number(Map<String,Object> facts, String name) throws IOException {
        Object value = facts.get(name); if (!(value instanceof Number number) || number.longValue() < 0) throw GitResourceFiles.failure("receipt-invalid"); return number.longValue();
    }
    private static GitResourceSourceInspector inspector() {
        return new GitResourceSourceInspector(GitResourceSourceInspector.ConfigurationSources.standard(Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()));
    }
    private static void requireStartup() throws IOException {
        if (Runtime.version().feature() != 17) throw GitResourceFiles.failure("jdk-not-qualified-candidate-17");
        for (String variable : System.getenv().keySet()) {
            if (variable.startsWith("GIT_") || Set.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH", "XDG_CONFIG_HOME").contains(variable)) throw GitResourceFiles.failure("ambient-runtime-options-denied");
        }
        for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (!argument.matches("-Xmx[1-9][0-9]*[kKmMgG]?") && !argument.startsWith("-Duser.home=") && !argument.equals("-XX:+DisableAttachMechanism")) throw GitResourceFiles.failure("jvm-option-denied");
        }
    }
    private static void requireRuntime(WorkspaceResourceAttempt.Grant grant) throws IOException {
        var binding = grant.state().binding();
        if (!binding.workerBuildDigest().equals(workerBuildDigest()) || !binding.policyDigest().equals(GitResourceObjects.policyDigest(grant.plan().checkoutPolicySnapshot()))
                || !binding.platformBinding().equals(platformBinding(grant.dataDirectory()))) throw GitResourceFiles.failure("runtime-binding-mismatch");
        if (Runtime.getRuntime().maxMemory() > grant.plan().materializationBudget().maxWorkerHeapBytes()) throw GitResourceFiles.failure("heap-binding-mismatch");
    }

    /** Exact artifact/JDK fingerprint for candidate launcher assembly; not a platform qualification claim. */
    static String workerBuildDigest() throws IOException {
        if (Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator, -1)).anyMatch(String::isEmpty)) throw GitResourceFiles.failure("classpath-entry-empty");
        List<Path> classpath = Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator, -1))
                .map(Path::of).map(path -> path.toAbsolutePath().normalize()).toList();
        return workerBuildDigest(Path.of(System.getProperty("java.home")), classpath);
    }
    static String workerBuildDigest(Path jdkHome, List<Path> classpath) throws IOException {
        if (classpath.isEmpty() || classpath.size() > 128) throw GitResourceFiles.failure("classpath-bound");
        MessageDigest digest = GitResourceFiles.sha256();
        updateFramed(digest, "cfa.git-worker-build/2");
        for (Path artifact : List.of(jdkHome.resolve("release"), jdkHome.resolve("bin/java"), jdkHome.resolve("lib/modules"))) hashFile(digest, artifact.toRealPath());
        updateFramed(digest, Integer.toString(classpath.size()));
        for (Path artifact : classpath) {
            updateFramed(digest, artifact.toString());
            if (Files.isDirectory(artifact, LinkOption.NOFOLLOW_LINKS)) {
                updateFramed(digest, "directory");
                try (var files = Files.walk(artifact)) {
                    var entries = files.sorted().toList();
                    updateFramed(digest, Integer.toString(entries.size()));
                    for (Path file : entries) {
                        if (Files.isSymbolicLink(file)) throw GitResourceFiles.failure("runtime-artifact-invalid");
                        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                            updateFramed(digest, "file");
                            hashFile(digest, file);
                        } else if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                            updateFramed(digest, "directory");
                            updateFramed(digest, file.toString());
                        } else throw GitResourceFiles.failure("runtime-artifact-invalid");
                    }
                }
            } else {
                updateFramed(digest, "archive");
                hashFile(digest, artifact);
                // A regular classpath entry is an archive regardless of its filename extension.
                // Its manifest must not add artifacts outside the exact caller-supplied list.
                try (var archive = new java.util.jar.JarFile(artifact.toFile(), false)) {
                    for (var entries = archive.entries(); entries.hasMoreElements();) {
                        var entry = entries.nextElement();
                        if (!entry.getName().equalsIgnoreCase("META-INF/MANIFEST.MF")) continue;
                        byte[] metadata;
                        try (InputStream input = archive.getInputStream(entry)) { metadata = input.readNBytes(1_048_577); }
                        if (metadata.length > 1_048_576) throw GitResourceFiles.failure("runtime-manifest-budget");
                        var manifest = new java.util.jar.Manifest(new java.io.ByteArrayInputStream(metadata));
                        String implicit = manifest.getMainAttributes().getValue(java.util.jar.Attributes.Name.CLASS_PATH);
                        if (implicit != null && !implicit.isEmpty()) throw GitResourceFiles.failure("runtime-implicit-classpath");
                    }
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    private static void hashFile(MessageDigest digest, Path file) throws IOException {
        if (!file.toRealPath().equals(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw GitResourceFiles.failure("runtime-artifact-invalid");
        updateFramed(digest, file.toString());
        // A fixed-size content digest keeps arbitrary binary bytes inside this file's boundary.
        MessageDigest content = GitResourceFiles.sha256();
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) { byte[] buffer = new byte[65536]; int count; while ((count = input.read(buffer)) != -1) content.update(buffer, 0, count); }
        digest.update(content.digest());
    }
    static String platformBinding(Path dataDirectory) throws IOException {
        return "candidate-java17-java-file-lock:" + System.getProperty("os.name") + ":" + System.getProperty("os.version") + ":"
                + System.getProperty("os.arch") + ":" + Files.getFileStore(dataDirectory).type();
    }
    private static void startDeadline(long millis) {
        Thread deadline = new Thread(() -> {
            long start = System.nanoTime();
            while ((System.nanoTime() - start) / 1_000_000 < millis) java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
            Runtime.getRuntime().halt(124);
        }, "compileflow-git-deadline"); deadline.setDaemon(true); deadline.start();
    }
    private static String reason(Throwable failure) {
        String value = failure.getMessage();
        return value != null && value.matches("session\\.[a-z0-9.-]{1,120}") ? value : "session.git-worker-failed-" + failure.getClass().getSimpleName();
    }
    private static void emit(Map<String,Object> facts) throws IOException {
        byte[] bytes = WorkspaceResourceDocuments.encode(facts, 1024 * 1024); System.out.write(bytes); System.out.write('\n'); System.out.flush();
    }
    private static WorkspaceResourcePlan.MaterializationBudget inspectionBudget() {
        return new WorkspaceResourcePlan.MaterializationBudget(20L << 30, 80L << 30, 2_000_000, 256L << 20, 512L << 20,
                256, 1_000_000, 30_000, 1, new BigDecimal("0.000001"), 2);
    }
}
