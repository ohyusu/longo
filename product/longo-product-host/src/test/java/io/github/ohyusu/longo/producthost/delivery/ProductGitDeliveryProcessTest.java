package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Real, isolated Git processes; the shim controls only the one armed dispatch. */
@EnabledOnOs({OS.LINUX, OS.MAC})
class ProductGitDeliveryProcessTest {
    @TempDir
    Path temporary;

    @Test
    @Timeout(40)
    void timedOutPushStaysUnknownAndStopsItsOriginalChild() throws Exception {
        runScenario("push-timeout");
    }

    @Test
    @Timeout(20)
    void interruptedPushStopsItsOriginalChildAndRestoresInterrupt() throws Exception {
        runScenario("push-interrupted");
    }

    @Test
    @Timeout(20)
    void interruptedCommitCannotBeReconciledAsNotCommittedFromOldHead() throws Exception {
        runScenario("commit-interrupted");
    }

    @Test
    @Timeout(20)
    void unconfirmedNonzeroPushIsNotARefRejection() throws Exception {
        runScenario("push-unconfirmed");
    }

    @Test
    @Timeout(20)
    void truncatedPushOutputCannotProveARefRejection() throws Exception {
        runScenario("push-truncated");
    }

    @Test
    @Timeout(20)
    void leavesABranchCreatedAfterTheFinalPushPreviewUntouched() throws Exception {
        runScenario("push-race-create");
    }

    @Test
    @Timeout(20)
    void leavesABranchAdvancedAfterTheFinalPushPreviewUntouched() throws Exception {
        runScenario("push-race-advance");
    }

    @Test
    @Timeout(20)
    void aCheckoutAtPublicationCannotReceiveTheReviewedCommitOrLoseItsStagedEdit() throws Exception {
        runScenario("commit-switch-branch");
    }

    @Test
    @Timeout(25)
    void killingOnlyTheHostCannotLeaveAnIndexWriterForAnotherCheckout() throws Exception {
        runScenario("index-host-exit");
    }

    private void runScenario(String mode) throws Exception {
        Path root = Files.createDirectory(temporary.resolve(mode));
        Path realGit = Arrays.stream(System.getenv("PATH").split(File.pathSeparator))
            .map(Path::of).map(path -> path.resolve("git")).filter(Files::isExecutable)
            .findFirst().orElseThrow().toRealPath();
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path bin = Files.createDirectory(root.resolve("bin"));
        Path shim = bin.resolve("git");
        String operation = mode.startsWith("commit-") ? "update-ref" : "push";
        if (mode.equals("index-host-exit")) {
            Files.writeString(shim, "#!/bin/sh\ncase \" $* \" in *' read-tree -i -m '*)\n"
                    + ": > " + shell(root.resolve("writer-started").toString()) + "\n"
                    + "while [ ! -f " + shell(root.resolve("resume-writer").toString()) + " ]; do sleep 0.05; done\n"
                    + ";; esac\nexec " + shell(realGit.toString()) + " --exec-path=" + shell(bin.toString()) + " \"$@\"\n");
        } else {
            Files.writeString(shim, "#!/bin/sh\nexport GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1\n"
                    + "if [ -f " + shell(root.resolve("arm").toString()) + " ] && [ \"$3\" = " + shell(operation)
                    + " ]; then\nexec " + shell(java) + " -cp " + shell(classpath) + " "
                    + shell(BlockedGit.class.getName()) + " " + shell(root.toString()) + " "
                    + shell(realGit.toString()) + " " + shell(mode) + " \"$@\"\nfi\nexec "
                    + shell(realGit.toString()) + " \"$@\"\n");
        }
        assertThat(shim.toFile().setExecutable(true, true)).isTrue();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath, Scenario.class.getName(), root.toString(),
                mode).redirectErrorStream(true).redirectOutput(root.resolve("scenario.log").toFile());
        builder.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        Process process = builder.start();
        try {
            if (mode.equals("index-host-exit")) {
                checkIndexAfterHostExit(root, process, realGit);
                return;
            }
            assertThat(process.waitFor(mode.endsWith("timeout") ? 32 : 15, TimeUnit.SECONDS))
                .as("Owned scenario hard deadline: %s", root).isTrue();
            assertThat(process.exitValue()).as(Files.readString(root.resolve("scenario.log"))).isZero();
        } finally {
            cleanup(root);
            if (process.isAlive()) {
                List<ProcessHandle> owned = process.descendants().toList();
                owned.forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        }
    }

    private void checkIndexAfterHostExit(Path root, Process host, Path git) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!Files.exists(root.resolve("writer-started")) && host.isAlive() && System.nanoTime() < deadline)
            Thread.sleep(10);
        assertThat(root.resolve("writer-started")).exists();
        Path repo = Path.of(Files.readString(root.resolve("repository")));
        var children = host.descendants().toList();
        try {
            host.destroyForcibly();
            assertThat(host.waitFor(2, TimeUnit.SECONDS)).isTrue();
            // The paused writer must keep the ref lock after Git has noticed the dead Host's closed pipes.
            Path headLock = repo.resolve(".git/HEAD.lock");
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (Files.exists(headLock) && System.nanoTime() < deadline) Thread.sleep(10);
            var checkout = new ProcessBuilder(git.toString(), "-C", repo.toString(), "-c", "core.filesRefLockTimeout=0",
                    "-c", "core.hooksPath=/dev/null", "switch", "other").redirectErrorStream(true).redirectOutput(root.resolve("switch.log").toFile()).start();
            assertThat(checkout.waitFor(3, TimeUnit.SECONDS)).isTrue();
            assertThat(checkout.exitValue()).as("a pending native index writer still owns HEAD").isNotZero();
            assertThat(ProductGitDeliveryServiceTest.git(repo, "branch", "--show-current").strip()).isEqualTo("main");
            Files.createFile(root.resolve("resume-writer"));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (Files.exists(headLock) && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(root.resolve("repository-hook-ran")).doesNotExist();
            ProductGitDeliveryServiceTest.git(repo, "switch", "other");
            assertThat(ProductGitDeliveryServiceTest.git(repo, "status", "--porcelain")).isBlank();
        } finally {
            Files.writeString(root.resolve("resume-writer"), "");
            children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        }
    }

    public static final class Scenario {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            String mode = args[1];
            var fixtureOwner = new ProductGitDeliveryServiceTest();
            fixtureOwner.temporary = root;
            var fixture = fixtureOwner.fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
            try {
                if (mode.equals("index-host-exit")) {
                    Files.writeString(root.resolve("repository"), fixture.repository().toString());
                    ProductGitDeliveryServiceTest.git(fixture.repository(), "branch", "other");
                    for (String name : List.of("reference-transaction", "post-index-change")) {
                        Path hook = fixture.repository().resolve(".git/hooks").resolve(name);
                        Files.writeString(hook, "#!/bin/sh\n: > " + shell(root.resolve("repository-hook-ran").toString()) + "\n");
                        assertThat(hook.toFile().setExecutable(true, true)).isTrue();
                    }
                    fixtureOwner.commit(fixture, "Original reviewed change");
                } else if (mode.equals("commit-switch-branch")) {
                    runCheckoutRace(root, fixture);
                } else if (mode.startsWith("commit-")) {
                    runCommit(root, mode, fixture);
                } else if (mode.startsWith("push-race-")) {
                    runPushRace(root, mode, fixtureOwner, fixture);
                } else {
                    runPush(root, mode, fixtureOwner, fixture);
                }
            } finally {
                cleanup(root);
            }
        }

        private static void runCheckoutRace(Path root, ProductGitDeliveryServiceTest.Fixture fixture) throws Exception {
            var preview = fixture.service().preview(fixture.previewParams());
            var params = new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(),
                    fixture.sessionId().value(), fixture.runId().value(), preview.headOid(), preview.treeOid(),
                    preview.previewDigest(), "Publish on the reviewed branch");
            Path repo = fixture.repository();
            ProductGitDeliveryServiceTest.git(repo, "branch", "other", preview.headOid());
            Files.writeString(root.resolve("arm"), "ready");
            var published = fixture.service().commit(params);
            assertThat(published.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
            var receipt = published.receipt().get(0);
            assertThat(receipt.branch()).isEqualTo("main");
            assertThat(ProductGitDeliveryServiceTest.git(repo, "rev-parse", "refs/heads/main").strip()).isEqualTo(receipt.commitOid());
            assertThat(ProductGitDeliveryServiceTest.git(repo, "rev-parse", "HEAD").strip()).isEqualTo(preview.headOid());
            assertThat(ProductGitDeliveryServiceTest.git(repo, "show", ":src/OrderService.java")).isEqualTo("separately staged\n");
            assertThat(fixture.service().reconcile(params).receipt()).containsExactly(receipt);
            assertThat(fixture.service().commit(params).receipt()).containsExactly(receipt);
        }

        private static void runCommit(Path root, String mode, ProductGitDeliveryServiceTest.Fixture fixture)
                throws Exception {
            var preview = fixture.service().preview(fixture.previewParams());
            var params = new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(),
                    fixture.sessionId().value(), fixture.runId().value(), preview.headOid(), preview.treeOid(),
                    preview.previewDigest(), "Interrupted reviewed change");
            var result = dispatch(root, mode, () -> fixture.service().commit(params));
            assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.UNKNOWN);
            assertChildStopped(root);
            assertStreamsStopped();
            assertThat(ProductGitDeliveryServiceTest.git(fixture.repository(), "rev-parse", "HEAD").strip())
                .isEqualTo(preview.headOid());
            assertThat(fixture.service().reconcile(params).outcome())
                .isEqualTo(AppProtocol.GitDeliveryCommitOutcome.UNKNOWN);
            Files.writeString(root.resolve("release"), "must not publish");
            assertThat(Files.exists(root.resolve("late-write"))).isFalse();
            System.out.println("commit=UNKNOWN reconcile=UNKNOWN originalChildStopped=true interruptRestored=true");
        }

        private static void runPushRace(Path root, String mode, ProductGitDeliveryServiceTest fixtureOwner,
                ProductGitDeliveryServiceTest.Fixture fixture) throws Exception {
            Path repository = fixture.repository();
            String base = ProductGitDeliveryServiceTest.git(repository, "rev-parse", "HEAD").strip();
            ProductGitDeliveryServiceTest.git(repository, "commit", "--allow-empty", "-m", "Intermediate work");
            var receipt = fixtureOwner.commit(fixture, "Reviewed delivery");
            Path remote = Files.createDirectory(root.resolve("remote.git"));
            ProductGitDeliveryServiceTest.git(remote, "init", "--bare");
            ProductGitDeliveryServiceTest.git(repository, "remote", "add", "origin", remote.toString());
            if (mode.endsWith("advance")) {
                ProductGitDeliveryServiceTest.git(repository, "push", "origin", base + ":refs/heads/main");
            }
            var preview = fixture.service().previewPush(fixture.pushPreviewParams());
            assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.READY);
            assertThat(preview.remoteOid()).isEqualTo(mode.endsWith("advance") ? base : "");
            var params = ProductGitDeliveryServiceTest.pushParams(fixture, preview);
            Files.writeString(root.resolve("competing-ref"), receipt.parentOid());

            var result = dispatch(root, mode, () -> fixture.service().push(params));

            assertThat(ProductGitDeliveryServiceTest.git(remote, "rev-parse", "refs/heads/main").strip())
                .as("Preserve the competing update made at dispatch").isEqualTo(receipt.parentOid());
            assertThat(result.outcome()).isEqualTo(AppProtocol.GitPushOutcome.STALE);
            assertThat(result.receipt()).isEmpty();
            var reopened = new ProductGitDeliveryService(repository, fixture.evidenceStore(),
                    java.util.Optional.empty(), AppProtocol.GitDeliveryTargetKind.LOCAL);
            assertThat(reopened.reconcilePush(params).outcome()).isEqualTo(AppProtocol.GitPushOutcome.UNKNOWN);
        }

        private static void runPush(Path root, String mode, ProductGitDeliveryServiceTest fixtureOwner,
                ProductGitDeliveryServiceTest.Fixture fixture) throws Exception {
            var receipt = fixtureOwner.commit(fixture, "Owned reviewed change");
            Path remote = Files.createDirectory(root.resolve("remote.git"));
            ProductGitDeliveryServiceTest.git(remote, "init", "--bare");
            ProductGitDeliveryServiceTest.git(fixture.repository(), "remote", "add", "origin", remote.toString());
            ProductGitDeliveryServiceTest.git(fixture.repository(), "push", "origin",
                    receipt.parentOid() + ":refs/heads/main");
            var preview = fixture.service().previewPush(fixture.pushPreviewParams());
            assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.READY);
            var params = ProductGitDeliveryServiceTest.pushParams(fixture, preview);

            var result = dispatch(root, mode, () -> fixture.service().push(params));

            assertThat(result.outcome()).isEqualTo(AppProtocol.GitPushOutcome.UNKNOWN);
            assertStreamsStopped();
            if (mode.endsWith("timeout") || mode.endsWith("interrupted")) {
                assertChildStopped(root);
                Files.writeString(root.resolve("release"), "must not publish");
                assertThat(Files.exists(root.resolve("late-write"))).isFalse();
            }
            assertThat(ProductGitDeliveryServiceTest.git(remote, "rev-parse", "refs/heads/main").strip())
                .isEqualTo(receipt.parentOid());
            assertThat(fixture.service().reconcilePush(params).outcome()).isEqualTo(AppProtocol.GitPushOutcome.UNKNOWN);
            // Only exact repository truth can complete reconciliation. This is a separate controlled write.
            ProductGitDeliveryServiceTest.git(remote, "fetch", "--no-write-fetch-head", fixture.repository().toString(),
                    receipt.commitOid());
            ProductGitDeliveryServiceTest.git(remote, "update-ref", "refs/heads/main", receipt.commitOid(),
                    receipt.parentOid());
            assertThat(fixture.service().reconcilePush(params).outcome())
                .isEqualTo(AppProtocol.GitPushOutcome.ALREADY_PUSHED);
            System.out.println(mode + "=UNKNOWN oldRefReconcile=UNKNOWN exactRefReconcile=ALREADY_PUSHED");
        }

        private static <T> T dispatch(Path root, String mode, java.util.function.Supplier<T> action) throws Exception {
            Files.writeString(root.resolve("arm"), mode);
            if (!mode.endsWith("interrupted")) {
                return action.get();
            }
            AtomicReference<T> result = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean interruptRestored = new AtomicBoolean();
            Thread worker = new Thread(() -> {
                try {
                    result.set(action.get());
                    interruptRestored.set(Thread.currentThread().isInterrupted());
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            }, "owned-git-interruption-fixture");
            worker.setDaemon(true);
            worker.start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((!Files.exists(root.resolve("helper.ready")) || !Files.exists(root.resolve("armed.ready")))
                        && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertThat(Files.exists(root.resolve("helper.ready"))).isTrue();
                assertThat(Files.exists(root.resolve("armed.ready"))).isTrue();
                worker.interrupt();
                worker.join(7_000);
                assertThat(worker.isAlive()).isFalse();
                assertThat(failure.get()).isNull();
                assertThat(interruptRestored.get()).isTrue();
                return result.get();
            } finally {
                worker.interrupt();
            }
        }
    }

    public static final class BlockedGit {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            String mode = args[2];
            if (mode.endsWith("unconfirmed")) {
                System.exit(1);
            }
            if (mode.endsWith("truncated")) {
                String refspec = args[args.length - 1];
                System.out.println("!\t" + refspec + "\t[remote rejected] (untrusted truncated response)");
                System.err.write(new byte[2 * 1_024 * 1_024 + 1]);
                System.exit(1);
            }
            List<String> command = new ArrayList<>();
            command.add(args[1]);
            command.addAll(Arrays.asList(args).subList(3, args.length));
            if (mode.equals("commit-switch-branch")) {
                Files.delete(root.resolve("arm"));
                Path repo = Path.of(args[4]);
                ProductGitDeliveryServiceTest.git(repo, "switch", "-q", "other");
                Files.writeString(repo.resolve("src/OrderService.java"), "separately staged\n");
                ProductGitDeliveryServiceTest.git(repo, "add", "--", "src/OrderService.java");
                System.exit(new ProcessBuilder(command).inheritIO().start().waitFor());
            }
            if (mode.startsWith("push-race-")) {
                // A second Git client publishes a common ancestor after Longo's last ls-remote.
                String competing = Files.readString(root.resolve("competing-ref"));
                int exited = new ProcessBuilder(args[1], "-C", args[4], "push", root.resolve("remote.git").toString(),
                        competing + ":refs/heads/main").inheritIO().start().waitFor();
                if (exited != 0) throw new IllegalStateException("Competing push did not complete");
                System.exit(new ProcessBuilder(command).inheritIO().start().waitFor());
            }
            String script = "trap '' TERM\n: > " + shell(root.resolve("helper.ready").toString())
                    + "\ni=0\nwhile [ ! -f " + shell(root.resolve("release").toString())
                    + " ] && [ \"$i\" -lt 2500 ]; do sleep .01; i=$((i+1)); done\n"
                    + "if [ -f " + shell(root.resolve("release").toString()) + " ]; then\n"
                    + String.join(" ", command.stream().map(ProductGitDeliveryProcessTest::shell).toList())
                    + "\nprintf '%s' \"$?\" > " + shell(root.resolve("late-write").toString()) + "\nfi\n";
            Process child = new ProcessBuilder("/bin/sh", "-c", script).inheritIO().start();
            record(root.resolve("helper.pid"), child.toHandle());
            record(root.resolve("wrapper.pid"), ProcessHandle.current());
            Files.writeString(root.resolve("armed.ready"), "ready");
            child.waitFor();
        }
    }

    private static void record(Path path, ProcessHandle process) throws Exception {
        Files.writeString(path, process.pid() + "\n" + process.info().startInstant().orElseThrow());
    }

    private static ProcessHandle recorded(Path path) throws Exception {
        if (!Files.exists(path)) {
            return null;
        }
        List<String> value = Files.readAllLines(path);
        ProcessHandle process = ProcessHandle.of(Long.parseLong(value.get(0))).orElse(null);
        return process != null && process.info().startInstant().filter(Instant.parse(value.get(1))::equals).isPresent()
                ? process : null;
    }

    private static void assertChildStopped(Path root) throws Exception {
        assertThat(Files.exists(root.resolve("helper.pid"))).isTrue();
        ProcessHandle helper = recorded(root.resolve("helper.pid"));
        assertThat(helper == null || !helper.isAlive()).as("Original owned helper must stop before return").isTrue();
    }

    private static void assertStreamsStopped() {
        assertThat(Thread.getAllStackTraces().keySet().stream()
            .filter(thread -> thread.isAlive() && thread.getName().equals("longo-product-git")))
            .as("Owned Git input/output workers must stop before return").isEmpty();
    }

    private static void cleanup(Path root) throws Exception {
        for (String file : List.of("helper.pid", "wrapper.pid")) {
            ProcessHandle handle = recorded(root.resolve(file));
            if (handle != null && handle.isAlive()) {
                handle.descendants().forEach(ProcessHandle::destroyForcibly);
                handle.destroyForcibly();
                handle.onExit().get(2, TimeUnit.SECONDS);
            }
        }
    }

    private static String shell(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
