package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductSessionCatalogCapacityTest {
    private static final ProductModelProfile PROFILE = new ProductModelProfile(
            ProductHostConfiguration.Provider.DEEPSEEK, "capacity-fixture", "max", 131_072,
            ProductModelProfile.OutputBudgetMode.FIXED);
    @TempDir
    Path root;

    @Test
    void lastCatalogSlotIsSerializedWithoutBlockingExistingTasksOrDeletion() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path otherWorkspace = Files.createDirectory(root.resolve("other-workspace"));
        Path worktree = Files.createDirectory(root.resolve("worktree"));
        Path directory = root.resolve("sessions");
        ProductSessionStore catalog = new ProductSessionStore(directory, workspace, PROFILE);
        ProductSessionStore sameWorkspace = new ProductSessionStore(directory, workspace, PROFILE);
        ProductSessionStore other = new ProductSessionStore(directory, otherWorkspace, PROFILE);
        SessionId source = SessionId.of("capacity-source");
        SessionId incomplete = SessionId.of("capacity-incomplete");
        SessionId deletable = SessionId.of("capacity-deletable");
        SessionId branch = SessionId.of("capacity-existing-branch");
        SessionId bound = SessionId.of("capacity-existing-worktree");
        catalog.append(source, 0, entries(1)).toCompletableFuture().join();
        catalog.append(incomplete, 0, List.of(entries(1).get(0))).toCompletableFuture().join();
        catalog.append(deletable, 0, entries(1)).toCompletableFuture().join();
        var existingBranch = catalog.fork(source, branch);
        ProductExecutionEnvironment existingEnvironment = ProductExecutionEnvironment.worktree(worktree, bound);
        catalog.bindExecutionEnvironment(bound, existingEnvironment);
        byte[] originalJournal = Files.readAllBytes(dataPath(directory, source));

        // Retained, valid prepared packages establish the production boundary without
        // invoking a full directory scan for every historical fixture publication.
        fillPreparedPackages(directory, source, AppProtocolLimits.MAX_SESSION_CATALOG_ENTRIES - 1);
        SessionId racingRoot = SessionId.of("capacity-racing-root");
        SessionId racingFork = SessionId.of("capacity-racing-fork");
        SessionId racingWorktree = SessionId.of("capacity-racing-worktree");
        List<Runnable> attempts = List.of(
                () -> other.prepareForRun(racingRoot, CodeRunIntent.NORMAL),
                () -> catalog.fork(source, racingFork),
                () -> sameWorkspace.bindExecutionEnvironment(racingWorktree,
                        ProductExecutionEnvironment.worktree(worktree, racingWorktree)));
        CountDownLatch ready = new CountDownLatch(attempts.size());
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(attempts.size());
        List<Future<Boolean>> futures = new ArrayList<>();
        try {
            for (Runnable attempt : attempts) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("Concurrent publication was not released");
                    }
                    try {
                        attempt.run();
                        return true;
                    } catch (ProductCatalogFiles.CatalogFailure rejected) {
                        assertThat(rejected.reasonCode()).isEqualTo("session.catalog-package-limit");
                        return false;
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int admitted = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(30, TimeUnit.SECONDS)) {
                    admitted++;
                }
            }
            assertThat(admitted).isEqualTo(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(packageCount(directory)).isEqualTo(AppProtocolLimits.MAX_SESSION_CATALOG_ENTRIES);
        assertThat(Files.readAllBytes(dataPath(directory, source))).containsExactly(originalJournal);

        assertThat(catalog.prepare(source)).isEqualTo(PROFILE);
        assertThat(catalog.prepare(source, PROFILE)).isEqualTo(PROFILE);
        assertThat(catalog.prepareForRun(source, CodeRunIntent.NORMAL)).isEqualTo(PROFILE);
        assertThat(catalog.bindExecutionEnvironment(bound, existingEnvironment)).isEqualTo(PROFILE);
        assertThat(catalog.head(source).toCompletableFuture().join().version()).isEqualTo(2);
        assertThat(catalog.page(SessionCursor.start(source), 10).toCompletableFuture().join().entries())
                .containsExactlyElementsOf(entries(1));
        catalog.append(source, 2, entries(3)).toCompletableFuture().join();
        assertThat(catalog.fork(source, branch)).isEqualTo(existingBranch);
        assertThat(catalog.sessions(100)).extracting(CodeSessionSummary::sessionId)
                .contains(source, incomplete, deletable, branch);

        SessionId deniedPrepare = SessionId.of("capacity-denied-prepare");
        SessionId deniedProfile = SessionId.of("capacity-denied-profile");
        SessionId deniedRun = SessionId.of("capacity-denied-run");
        SessionId deniedWorktree = SessionId.of("capacity-denied-worktree");
        SessionId deniedFork = SessionId.of("capacity-denied-fork");
        SessionId deniedRecovery = SessionId.of("capacity-denied-recovery");
        assertFull(() -> catalog.prepare(deniedPrepare));
        assertFull(() -> catalog.prepare(deniedProfile, PROFILE));
        assertFull(() -> catalog.prepareForRun(deniedRun, CodeRunIntent.NORMAL));
        assertFull(() -> catalog.bindExecutionEnvironment(deniedWorktree,
                ProductExecutionEnvironment.worktree(worktree, deniedWorktree)));
        assertFull(() -> catalog.fork(source, deniedFork));
        assertFull(() -> catalog.recover(incomplete, deniedRecovery,
                io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile.INHERIT));
        for (SessionId denied : List.of(deniedPrepare, deniedProfile, deniedRun, deniedWorktree,
                deniedFork, deniedRecovery)) {
            assertThat(packagePath(directory, denied)).doesNotExist();
        }
        assertThat(packageCount(directory)).isEqualTo(AppProtocolLimits.MAX_SESSION_CATALOG_ENTRIES);

        ProductSessionStore.TaskDeletion deletion = catalog.deleteTask(deletable);
        assertThat(deletion.sessionIds()).containsExactly(deletable);
        assertThat(catalog.transcript(deletable, -1, 0, 10)).isEmpty();
        assertThat(catalog.pendingTaskDeletions().sessionIds()).containsExactly(deletable);
        // The fixture has no secondary Product state or managed checkout for this task.
        catalog.completeTaskDeletion(deletion);
        assertThat(packageCount(directory)).isEqualTo(AppProtocolLimits.MAX_SESSION_CATALOG_ENTRIES - 1L);
        SessionId replacement = SessionId.of("capacity-after-deletion");
        assertThat(catalog.prepareForRun(replacement, CodeRunIntent.NORMAL)).isEqualTo(PROFILE);
        assertThat(packageCount(directory)).isEqualTo(AppProtocolLimits.MAX_SESSION_CATALOG_ENTRIES);
        assertThat(catalog.fork(source, branch)).isEqualTo(existingBranch);
        assertThat(catalog.sessions(100)).extracting(CodeSessionSummary::sessionId)
                .contains(source, incomplete, branch).doesNotContain(deletable);
    }

    private static void assertFull(Runnable admission) {
        assertThatThrownBy(admission::run)
                .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
                .extracting("reasonCode").isEqualTo("session.catalog-package-limit");
    }

    private static void fillPreparedPackages(Path directory, SessionId source, int count) throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        ObjectNode metadata = (ObjectNode) mapper.readTree(
                Files.readAllBytes(packagePath(directory, source).resolve("metadata.json")));
        int remaining = Math.toIntExact(count - packageCount(directory));
        for (int index = 0; index < remaining; index++) {
            SessionId id = SessionId.of("capacity-retained-" + index);
            Path target = ProductCatalogFiles.catalogDirectory(packagePath(directory, id), "Retained capacity fixture");
            metadata.put("sessionId", id.value());
            Path manifest = target.resolve("metadata.json");
            Files.write(manifest, mapper.writeValueAsBytes(metadata), StandardOpenOption.CREATE_NEW);
            OwnerPrivateStateFiles.ownerOnlyFile(manifest);
        }
        assertThat(packageCount(directory)).isEqualTo(count);
    }

    private static long packageCount(Path directory) throws Exception {
        try (var entries = Files.list(packages(directory))) {
            return entries.count();
        }
    }

    private static Path packages(Path directory) {
        return directory.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION).resolve("sessions");
    }

    private static Path packagePath(Path directory, SessionId session) {
        return packages(directory).resolve(SessionStorageKey.of(session));
    }

    private static Path dataPath(Path directory, SessionId session) {
        return packagePath(directory, session).resolve(SessionStorageKey.of(session) + ".jsonl");
    }

    private static List<SessionEntry> entries(long sequence) {
        return List.of(
                new SessionEntry(sequence, RunId.of("capacity-run-" + sequence),
                        AgentMessage.user(MessageId.of("capacity-user-" + sequence), "Retain this task"),
                        Instant.parse("2026-08-09T09:00:00Z"), Map.of()),
                new SessionEntry(sequence + 1, RunId.of("capacity-run-" + sequence),
                        AgentMessage.assistant(MessageId.of("capacity-answer-" + sequence), "Task complete", List.of()),
                        Instant.parse("2026-08-09T09:00:01Z"), Map.of()));
    }
}
