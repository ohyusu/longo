package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductSessionDeletionAdmissionHostTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherHostCannotRetireAnOpenTaskOrItsRecoveryFamily(boolean recovery) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Path data = temporary.resolve("sessions");
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(
                Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                        "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", data.toString()), workspace);
        ProductSessionStore sessions = new ProductSessionStore(data, workspace, configuration.modelProfile());
        SessionId source = SessionId.of("source");
        SessionId active = recovery ? SessionId.of("recovery") : source;
        List<SessionEntry> history = List.of(
                new SessionEntry(1, RunId.of("original"), AgentMessage.user(MessageId.of("input"), "Retain this task"),
                        Instant.parse("2026-11-18T00:00:00Z"), Map.of()),
                new SessionEntry(2, RunId.of("original"),
                        AgentMessage.assistant(MessageId.of("answer"), "Completed", List.of()),
                        Instant.parse("2026-11-18T00:00:01Z"), Map.of()));
        sessions.append(source, 0, recovery ? history.subList(0, 1) : history).toCompletableFuture().join();
        try (LongoCodeProductHost first = host(configuration);
             LongoCodeProductHost second = host(configuration)) {
            if (recovery) first.recoverSession(source, active, CodeSessionForkModelProfile.INHERIT);
            CodeTaskRequest request = CodeTaskRequest.forSession(
                    approval -> CompletableFuture.completedFuture(new ApprovalDecision(
                            ApprovalDecision.Outcome.REJECTED, "fixture", "No effects are requested", Instant.now())),
                    active, recovery ? CodeRunIntent.RECOVERY : CodeRunIntent.NORMAL);
            try (var task = first.open(request)) {
                // This is the production task lifetime and its physical workspace lease.
                // No Provider request or synthetic connection-local busy flag is involved.
                assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
                Throwable rejected = catchThrowable(() -> second.deleteSession(source));
                ProductSessionStore reopened = new ProductSessionStore(data, workspace, configuration.modelProfile());
                assertThat(reopened.containsActive(source)).as("an admitted task keeps its original source package").isTrue();
                assertThat(rejected).isInstanceOf(IllegalStateException.class);
                assertThat(reopened.containsActive(active)).isTrue();
                assertThat(reopened.pendingTaskDeletions().sessionIds()).isEmpty();
                assertThat(reopened.head(source).toCompletableFuture().join().version()).isEqualTo(recovery ? 1 : 2);
            }
            assertThat(second.deleteSession(source).deleted()).isTrue();
            assertThat(new ProductSessionStore(data, workspace, configuration.modelProfile()).containsActive(source))
                    .isFalse();
        }
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void idleAndArchivedTasksCanBeDeleted(boolean archived) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        ProductHostConfiguration configuration = configuration(workspace, temporary.resolve("sessions"));
        ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(), workspace,
                configuration.modelProfile());
        SessionId id = SessionId.of("idle");
        seed(sessions, id);
        if (archived) assertThat(sessions.archive(id, true)).isTrue();
        try (LongoCodeProductHost host = host(configuration)) {
            var outcome = host.deleteSession(id);
            assertThat(outcome.deleted()).isTrue();
            assertThat(outcome.cleanupPending()).isFalse();
            assertThat(sessions.pendingTaskDeletions().sessionIds()).isEmpty();
            assertThat(sessions.containsActive(id)).isFalse();
        }
    }

    @org.junit.jupiter.api.Test
    void retiredWorktreeKeepsItsOriginalIdentityUntilMissingCheckoutCleanupSettles() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("repository")).toRealPath();
        git(workspace, "init", "-b", "main");
        git(workspace, "config", "user.name", "Fixture");
        git(workspace, "config", "user.email", "fixture@example.invalid");
        Files.writeString(workspace.resolve("README.md"), "fixture\n");
        git(workspace, "add", "README.md");
        git(workspace, "commit", "--no-gpg-sign", "-m", "Fixture");
        ProductHostConfiguration configuration = configuration(workspace, temporary.resolve("sessions"));
        SessionId id = SessionId.of("worktree-task");
        try (LongoCodeProductHost host = host(configuration)) {
            Path execution = Path.of(host.createManagedWorktree(id).orElseThrow().workspacePath());
            ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(), workspace,
                    configuration.modelProfile());
            seed(sessions, id);
            String branch = git(execution, "symbolic-ref", "--short", "HEAD").strip();
            Path otherCheckout = temporary.resolve("other-checkout");
            git(workspace, "worktree", "add", "--force", otherCheckout.toString(), branch);

            // Git removes the task checkout, but refuses to delete a branch
            // still checked out elsewhere. The actual cleanup must remain pending.
            var deleted = host.deleteSession(id);
            assertThat(deleted.deleted()).isTrue();
            assertThat(deleted.cleanupPending()).isTrue();
            assertThat(execution).doesNotExist();
            assertThat(sessions.pendingTaskDeletions().sessionIds()).containsExactly(id);
            assertThatThrownBy(() -> sessions.prepare(id))
                    .as("a pending retirement must not authorize a new package with the same identity")
                    .isInstanceOf(IllegalStateException.class);

            git(workspace, "worktree", "remove", "--force", otherCheckout.toString());
            host.deleteSession(id);
            assertThat(sessions.pendingTaskDeletions().sessionIds()).isEmpty();
            assertThat(sessions.containsActive(id)).isFalse();
            assertThat(git(workspace, "branch", "--list", branch)).isBlank();
        }
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pendingRetirementCannotBeRepublishedAsEitherBranchKind(boolean recovery) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        ProductHostConfiguration configuration = configuration(workspace, temporary.resolve("sessions"));
        ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(), workspace,
                configuration.modelProfile());
        SessionId source = SessionId.of("branch-source");
        SessionId target = SessionId.of("retired-target");
        if (recovery) {
            sessions.append(source, 0, List.of(new SessionEntry(1, RunId.of("incomplete"),
                    AgentMessage.user(MessageId.of("original"), "Incomplete task"),
                    Instant.parse("2026-11-18T00:00:00Z"), Map.of()))).toCompletableFuture().join();
        } else {
            seed(sessions, source);
        }
        seed(sessions, target);
        sessions.deleteTask(target);
        Throwable rejected = catchThrowable(() -> {
            if (recovery) sessions.recover(source, target, CodeSessionForkModelProfile.INHERIT);
            else sessions.fork(source, target);
        });
        assertThat(sessions.containsActive(target)).as("the original retirement stays unpublished").isFalse();
        assertThat(rejected).isInstanceOf(IllegalStateException.class);
        assertThat(sessions.containsActive(source)).isTrue();
        assertThat(sessions.pendingTaskDeletions().sessionIds()).containsExactly(target);
    }

    @org.junit.jupiter.api.Test
    void anotherProcessLeaseRejectsDeletionBeforeAnyRetirement() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        ProductHostConfiguration configuration = configuration(workspace, temporary.resolve("sessions"));
        ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(), workspace,
                configuration.modelProfile());
        SessionId id = SessionId.of("cross-process");
        seed(sessions, id);
        Path ready = temporary.resolve("lease-ready");
        Path output = temporary.resolve("lease-holder.log");
        Process owner = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + System.getProperty("user.home"), "-cp", System.getProperty("java.class.path"),
                ProductSessionDeletionAdmissionHostTest.class.getName(), workspace.toString(), ready.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try (LongoCodeProductHost host = host(configuration)) {
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (!Files.exists(ready) && owner.isAlive() && System.nanoTime() < deadline) {
                    java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1));
                }
                assertThat(ready).as("child acquired the real OS workspace lease: %s", Files.readString(output)).exists();
                assertThatThrownBy(() -> host.deleteSession(id)).isInstanceOf(IllegalStateException.class);
                assertThat(sessions.containsActive(id)).isTrue();
                assertThat(sessions.head(id).toCompletableFuture().join().version()).isEqualTo(2);
                assertThat(sessions.pendingTaskDeletions().sessionIds()).isEmpty();
            } finally {
                owner.getOutputStream().close();
                if (!owner.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    owner.destroyForcibly();
                    owner.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            }
            assertThat(owner.exitValue()).as(Files.readString(output)).isZero();
            assertThat(host.deleteSession(id).deleted()).isTrue();
        }
    }

    @org.junit.jupiter.api.Test
    void changedBindingAndClosedLeaseCannotRetireTheCurrentPackage() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("repository")).toRealPath();
        git(workspace, "init", "-b", "main");
        git(workspace, "config", "user.name", "Fixture");
        git(workspace, "config", "user.email", "fixture@example.invalid");
        Files.writeString(workspace.resolve("README.md"), "fixture\n");
        git(workspace, "add", "README.md");
        git(workspace, "commit", "--no-gpg-sign", "-m", "Fixture");
        ProductHostConfiguration configuration = configuration(workspace, temporary.resolve("sessions"));
        ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(), workspace,
                configuration.modelProfile());
        SessionId id = SessionId.of("rebound");
        seed(sessions, id);
        Path original = sessions.deletionEnvironment(id).orElseThrow().workspace();
        try (LongoCodeProductHost host = host(configuration)) {
            host.deleteSession(id);
            Path current = Path.of(host.createManagedWorktree(id).orElseThrow().workspacePath());
            seed(sessions, id);
            try (var stale = WorkspaceRunLeases.acquireDeletionLease(original)) {
                assertThatThrownBy(() -> sessions.deleteTask(id, stale)).isInstanceOf(IllegalStateException.class);
            }
            var closed = WorkspaceRunLeases.acquireDeletionLease(current);
            closed.close();
            assertThatThrownBy(() -> sessions.deleteTask(id, closed)).isInstanceOf(IllegalStateException.class);
            assertThat(sessions.deletionEnvironment(id).orElseThrow().workspace()).isEqualTo(current);
            assertThat(current).isDirectory();
            assertThat(sessions.head(id).toCompletableFuture().join().version()).isEqualTo(2);
            assertThat(sessions.pendingTaskDeletions().sessionIds()).isEmpty();
            assertThat(host.deleteSession(id).deleted()).isTrue();
        }
    }

    @org.junit.jupiter.api.Test
    void deletedWorkspaceAncestorCannotRebindTheOriginalLease() throws Exception {
        Path parent = Files.createDirectory(temporary.resolve("original-parent")).toRealPath();
        Path original = Files.createDirectory(parent.resolve("workspace")).toRealPath();
        Path foreign = Files.createDirectory(temporary.resolve("foreign-parent")).toRealPath();
        try (var lease = WorkspaceRunLeases.acquireDeletionLease(original)) {
            Files.delete(original);
            Files.delete(parent);
            Files.createSymbolicLink(parent, foreign);
            assertThatThrownBy(() -> lease.requireHeld(original)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> WorkspaceRunLeases.acquireDeletionLease(original))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(Files.readSymbolicLink(parent)).isEqualTo(foreign);
            assertThat(foreign.resolve("workspace")).doesNotExist();
        }
    }

    public static void main(String[] arguments) throws Exception {
        try (var lease = WorkspaceRunLeases.acquireRunLease(Path.of(arguments[0]))) {
            Files.writeString(Path.of(arguments[1]), "held");
            System.in.read();
        }
    }

    private static ProductHostConfiguration configuration(Path workspace, Path data) {
        return ProductHostConfiguration.fromEnvironment(
                Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                        "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", data.toString()), workspace);
    }

    private static void seed(ProductSessionStore sessions, SessionId id) {
        sessions.append(id, 0, List.of(
                new SessionEntry(1, RunId.of("original"), AgentMessage.user(MessageId.of("input"), "Task"),
                        Instant.parse("2026-11-18T00:00:00Z"), Map.of()),
                new SessionEntry(2, RunId.of("original"),
                        AgentMessage.assistant(MessageId.of("answer"), "Completed", List.of()),
                        Instant.parse("2026-11-18T00:00:01Z"), Map.of()))).toCompletableFuture().join();
    }

    private static String git(Path directory, String... arguments) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null",
                "-c", "core.attributesFile=/dev/null", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertThat(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as("%s: %s", command, output).isZero();
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    private static LongoCodeProductHost host(ProductHostConfiguration configuration) {
        ProductModelCapabilityProfile profile = ProductModelCapabilityProfile.unknown();
        AgentModel model = new AgentModel() {
            @Override public String id() { return "no-provider-call"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                throw new AssertionError("Opening a task must not dispatch a Provider request");
            }
        };
        return new LongoCodeProductHost(configuration,
                selected -> ProductModelHandle.borrowed(model, profile), selected -> profile, Optional.empty());
    }
}
