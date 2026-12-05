package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.evidence.ProductArtifactIngressStore;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

class ProductSessionBranchDeletionRaceTest {
    private static final ProductModelProfile PROFILE = new ProductModelProfile(
            ProductHostConfiguration.Provider.DEEPSEEK, "fixture", "max", 131_072,
            ProductModelProfile.OutputBudgetMode.FIXED);
    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void branchPublicationCannotEscapeConcurrentTaskDeletion(boolean recovery) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Path directory = temporary.resolve("sessions");
        Path state = temporary.resolve("state/product.json");
        ProductArtifactIngressStore ingress = new ProductArtifactIngressStore(state, workspace);
        ProductSessionStore first = new ProductSessionStore(directory, workspace, PROFILE, Optional.of(ingress));
        ProductSessionStore second = new ProductSessionStore(directory, workspace, PROFILE,
                Optional.of(new ProductArtifactIngressStore(state, workspace)));
        SessionId source = SessionId.of("source");
        SessionId target = SessionId.of("target");
        first.prepare(source);
        List<SessionEntry> entries = List.of(
                new SessionEntry(1, RunId.of("run"), AgentMessage.user(MessageId.of("user"), "Task"),
                        Instant.parse("2026-11-18T00:00:00Z"), Map.of()),
                new SessionEntry(2, RunId.of("run"), AgentMessage.assistant(MessageId.of("assistant"), "Done", List.of()),
                        Instant.parse("2026-11-18T00:00:01Z"), Map.of()));
        first.append(source, 0, recovery ? entries.subList(0, 1) : entries).toCompletableFuture().join();

        // Occupy the actual artifact-store lock. Fork takes this lock only after
        // the original source snapshot has been copied into its real staging package.
        String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(workspace.toString().getBytes(StandardCharsets.UTF_8)));
        Path artifactRoot = state.toAbsolutePath().normalize().getParent().resolve("artifacts").resolve(key);
        OwnerPrivateStateFiles.privateDirectory(artifactRoot, "Artifact test store");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Call<Void> lockOwner = call("artifact-lock-owner", () -> OwnerPrivateStateFiles.withLock(
                artifactRoot.resolve("store.lock"), "Artifact test lock", () -> {
                    held.countDown();
                    try {
                        if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("Artifact lock was not released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(interrupted);
                    }
                    return null;
                }));
        Call<CodeSessionFork> fork = null;
        Call<ProductSessionStore.TaskDeletion> deletion = null;
        try {
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            fork = call("branch-publication", () -> recovery
                    ? first.recover(source, target, CodeSessionForkModelProfile.INHERIT)
                    : first.fork(source, target));
            Call<CodeSessionFork> currentFork = fork;
            await(() -> currentFork.result().isDone()
                    || blockedIn(currentFork.thread(), ProductArtifactIngressStore.class.getName(),
                            "inheritSessionArtifacts"));
            assertThat(fork.result().isDone()).as("fork is paused at the real artifact lock after staging: %s",
                    fork.result().getNow(null)).isFalse();

            deletion = call("task-deletion", () -> second.deleteTask(source));
            Call<ProductSessionStore.TaskDeletion> currentDeletion = deletion;
            // Either deletion has completed, or its original physical catalog
            // mutex is contended. A generic I/O/future wait is not this barrier.
            await(() -> currentDeletion.result().isDone()
                    || blockedIn(currentDeletion.thread(), ProductCatalogFiles.class.getName(), "withPackageLock"));
            release.countDown();

            Outcome<CodeSessionFork> published = fork.result().get(5, TimeUnit.SECONDS);
            Outcome<ProductSessionStore.TaskDeletion> deleted = deletion.result().get(5, TimeUnit.SECONDS);
            assertThat(published.failure()).as("staged branch publication").isNull();
            ProductSessionStore reopened = new ProductSessionStore(directory, workspace, PROFILE);
            boolean sourcePresent = reopened.containsActive(source);
            boolean targetPresent = reopened.containsActive(target);
            assertThat(!sourcePresent && targetPresent)
                    .as("deletion must not leave an addressable branch whose protected source was removed").isFalse();
            if (recovery) {
                assertThat(deleted.failure()).isNull();
                assertThat(deleted.value().sessionIds()).containsExactly(target, source);
                assertThat(sourcePresent).isFalse();
                assertThat(targetPresent).isFalse();
            } else {
                assertThat(deleted.failure()).isInstanceOf(ProductCatalogFiles.CatalogFailure.class);
                assertThat(((ProductCatalogFiles.CatalogFailure) deleted.failure()).reasonCode())
                        .isEqualTo("session.delete-has-descendants");
                assertThat(sourcePresent).isTrue();
                assertThat(targetPresent).isTrue();
                assertThat(reopened.lineage(target, 10).orElseThrow().sessions()).hasSize(2);
            }
        } finally {
            release.countDown();
            finish(lockOwner);
            if (fork != null) finish(fork);
            if (deletion != null) finish(deletion);
        }
    }

    private static boolean blockedIn(Thread thread, String owner, String method) {
        if (thread.getState() != Thread.State.WAITING) return false;
        boolean acquiringMutex = false;
        boolean inOperation = false;
        for (StackTraceElement frame : thread.getStackTrace()) {
            acquiringMutex |= frame.getClassName().equals("java.util.concurrent.locks.ReentrantLock")
                    && frame.getMethodName().equals("lock");
            inOperation |= frame.getClassName().equals(owner) && frame.getMethodName().equals(method);
        }
        return acquiringMutex && inOperation;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("Real lock boundary was not reached");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static <T> Call<T> call(String name, Callable<T> operation) {
        CompletableFuture<Outcome<T>> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                result.complete(new Outcome<>(operation.call(), null));
            } catch (Throwable failure) {
                result.complete(new Outcome<>(null, failure));
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return new Call<>(thread, result);
    }

    private static void finish(Call<?> call) throws Exception {
        call.thread().join(5_000);
        assertThat(call.thread().isAlive()).as("test-owned thread completed: %s", call.thread().getName()).isFalse();
        if (call.thread().getName().equals("artifact-lock-owner")) {
            assertThat(call.result().get(1, TimeUnit.SECONDS).failure()).isNull();
        }
    }

    private record Call<T>(Thread thread, CompletableFuture<Outcome<T>> result) {}
    private record Outcome<T>(T value, Throwable failure) {}
}
