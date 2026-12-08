package io.github.ohyusu.longo.producthost.session;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real original creation, worker, independent settlement and readiness publication. */
class WorkspaceResourceReadyModeTest {
    @TempDir Path temporary;

    @org.junit.jupiter.api.BeforeEach void fixedRuntimeIsExplicit() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("cfa.worker.jdk") != null
                && System.getProperty("cfa.worker.classpath") != null,
                "Real worker qualification requires an explicit frozen JDK17/runtime bundle");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADD_EXECUTABLE", "REMOVE_EXECUTABLE", "UNCHANGED", "IGNORE_FILEMODE", "ROOT_NOT_PRIVATE"})
    void originalReadyPublicationRespectsTheAdmittedFileModePolicy(String scenario) throws Exception {
        var factory = new WorkspaceResourceAdmissionTest();
        factory.temporary = temporary;
        try (var fixture = factory.fixture()) {
            Path source = fixture.plan().sourceRepositoryRoot();
            git(source, "init", "-b", "main");
            git(source, "config", "core.filemode", scenario.equals("IGNORE_FILEMODE") ? "false" : "true");
            Files.writeString(source.resolve("workspace/tracked.txt"), "clean\n");
            Files.writeString(source.resolve("workspace/script.sh"), "#!/bin/sh\nexit 0\n");
            Files.setPosixFilePermissions(source.resolve("workspace/tracked.txt"),
                    PosixFilePermissions.fromString("rw-------"));
            Files.setPosixFilePermissions(source.resolve("workspace/script.sh"),
                    PosixFilePermissions.fromString("rwx------"));
            git(source, "add", "--all");
            git(source, "-c", "user.name=Resource Test", "-c", "user.email=resource@example.invalid",
                    "commit", "--no-gpg-sign", "-m", "base");
            var budget = new WorkspaceResourcePlan.MaterializationBudget(32L << 20, 64L << 20,
                    10000, 8L << 20, 128L << 20, 30, 10000, 15000, 1L << 20,
                    new BigDecimal("0.000001"), 1);
            Path jdk = Path.of(Objects.requireNonNull(System.getProperty("cfa.worker.jdk")));
            List<Path> classpath = Arrays.stream(
                    Objects.requireNonNull(System.getProperty("cfa.worker.classpath")).split(java.io.File.pathSeparator))
                    .map(Path::of).toList();
            Path home = Path.of(System.getProperty("user.home"));
            var snapshot = GitResourceWorkerLauncher.inspectSource(jdk, classpath, home,
                    source, source.resolve("workspace"), budget);
            var original = fixture.plan();
            var plan = new WorkspaceResourcePlan(original.storeId(), original.layoutVersion(),
                    original.ownerSessionId(), original.ownerKey(), original.resourceOperationId(),
                    snapshot.repositoryRoot(), snapshot.gitCommonDirectory(), snapshot.workspaceRelative(),
                    snapshot.baseBranch(), snapshot.baseCommit(), snapshot.dirty(), snapshot.capabilityDigest(),
                    snapshot.checkoutPolicy(), original.targetRepositoryRoot(), original.targetGitDirectory(),
                    original.executionWorkspace(), original.taskRef(), budget, original.createdAt());
            var worker = new GitResourceWorkerLauncher(jdk, classpath, home, fixture.data(), plan);
            var committed = new WorkspaceResourceAdmission(fixture.store(), fixture.access(), (session, selected) -> {
                assertEquals(fixture.created().result().sessionRef(), session);
                assertEquals(plan, selected);
            }, worker).prepare(fixture.created().lookupRef(), fixture.created().result().sessionRef(), plan, "");
            AtomicInteger executes = new AtomicInteger();
            AtomicInteger observations = new AtomicInteger();
            var workerFacts = new java.util.concurrent.atomic.AtomicReference<String>("");
            boolean rootNotPrivate = scenario.equals("ROOT_NOT_PRIVATE");
            Path changed = rootNotPrivate ? plan.targetRepositoryRoot() : plan.executionWorkspace().resolve(
                    scenario.equals("REMOVE_EXECUTABLE") ? "script.sh" : "tracked.txt");
            String changedMode = switch (scenario) {
                case "REMOVE_EXECUTABLE", "UNCHANGED" -> "rw-------";
                case "ROOT_NOT_PRIVATE" -> "rwxr-xr-x";
                default -> "rwx------";
            };
            var checked = new WorkspaceResourceExecution.FixedWorker() {
                public WorkspaceResourceExecution.RuntimeBinding binding() {
                    return worker.binding();
                }
                public void execute(Path attempt, UUID id) {
                    executes.incrementAndGet();
                    worker.execute(attempt, id);
                    try {
                        workerFacts.set(WorkspaceResourceAttempt.read(attempt).observedResult().toString());
                    } catch (java.io.IOException failure) {
                        throw new IllegalStateException(failure);
                    }
                }
                public void revokeAndSettle(Path attempt, UUID id) {
                    worker.revokeAndSettle(attempt, id);
                }
                public void verifyReady(Path attempt, UUID id, WorkspaceResourcePlan selected,
                        WorkspaceResourceAttempt.ObservedResult observed) {
                    try {
                        // A separate actor changes only the mode after the original writer settled.
                        // The actual read-only worker must detect it before READY can be published.
                        if (observations.getAndIncrement() == 0) {
                            assertEquals(WorkspaceResourceAttempt.Phase.SETTLED,
                                    WorkspaceResourceAttempt.read(attempt).phase());
                            var timestamp = Files.getLastModifiedTime(changed);
                            Files.setPosixFilePermissions(changed, PosixFilePermissions.fromString(changedMode));
                            Files.setLastModifiedTime(changed, timestamp);
                        }
                    } catch (java.io.IOException failure) {
                        throw new IllegalStateException(failure);
                    }
                    worker.verifyReady(attempt, id, selected, observed);
                }
            };
            var execution = new WorkspaceResourceExecution(fixture.store(), (session, selected) -> {}, checked);
            var imported = execution.advance(committed);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED, imported.outcome(),
                    () -> imported.diagnostic() + " " + workerFacts.get());
            var result = execution.advance(committed);
            boolean reject = rootNotPrivate || scenario.equals("ADD_EXECUTABLE") || scenario.equals("REMOVE_EXECUTABLE");
            assertEquals(reject ? WorkspaceResourceExecution.Outcome.RECONCILE : WorkspaceResourceExecution.Outcome.READY,
                    result.outcome(), () -> result.diagnostic().toString());
            assertEquals(PosixFilePermissions.fromString(changedMode), Files.getPosixFilePermissions(changed));
            var metadata = WorkspaceResourceDocuments.read(
                    Files.readAllBytes(committed.originalPackage().resolve("metadata.json")), 32768);
            String readiness = WorkspaceResourceDocuments.string(
                    WorkspaceResourceDocuments.object(metadata, "resourceRelation"), "workspacePreparation");
            if (reject) {
                assertNotEquals("READY", readiness);
                assertEquals(rootNotPrivate || scenario.equals("ADD_EXECUTABLE"), Files.isExecutable(changed));
                String originalMode = rootNotPrivate || scenario.equals("REMOVE_EXECUTABLE") ? "rwx------" : "rw-------";
                Files.setPosixFilePermissions(changed, PosixFilePermissions.fromString(originalMode));
                assertEquals(WorkspaceResourceExecution.Outcome.READY, execution.advance(committed).outcome());
            } else {
                assertEquals("READY", readiness);
            }
            assertEquals(2, executes.get(), "reconciliation reuses the original settled attempts");
            assertEquals(1, fixture.sessions().size());
            assertEquals(0, fixture.models().get());
        }
    }

    private static String git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("/usr/bin/git", "-c", "core.hooksPath=/dev/null",
                "-c", "core.attributesFile=/dev/null", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
