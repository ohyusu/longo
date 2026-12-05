package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.code.CodeAgentRun;
import java.nio.file.StandardCopyOption;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductTaskLifecycleTest {
    @TempDir
    Path root;

    @Test
    void closeRetainsTheLeaseAndWorkspaceUntilProductSettlementCompletes() throws Exception {
        ProductHostConfiguration configuration = configuration();
        BlockingModel model = new BlockingModel();
        AtomicInteger modelCloses = new AtomicInteger();
        LongoCodeProductHost host =
                new LongoCodeProductHost(configuration, model, modelCloses::incrementAndGet);
        ProductSessionStore catalog = catalog(configuration);
        CodeTask task = host.open(request());
        CodeWorkspace workspace = workspace(task);
        var run = task.start(AgentRequest.text("Inspect the workspace"));
        assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            synchronized (workspace.mutationLock()) {
                run.cancel("Stop while the Product settlement section is occupied");
                awaitRuntimeTerminal(run);
                var cleanup = task.closeAsync().toCompletableFuture();
                var repeatedCleanup =
                        CompletableFuture
                    .supplyAsync(task::closeAsync)
                    .get(5, TimeUnit.SECONDS)
                    .toCompletableFuture();
                assertThat(cleanup).isNotDone();
                assertThat(repeatedCleanup).isNotDone();
                assertThat(run.outcome().toCompletableFuture()).isNotDone();
                assertThat(WorkspaceRunLeases.tryAcquireRunLease(configuration.workspace())).isEmpty();
                assertThat(modelCloses).hasValue(0);
            }
            assertThat(run.outcome().toCompletableFuture().get(10, TimeUnit.SECONDS)).isNotNull();
            task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertThat(modelCloses).hasValue(1);
            try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
                assertThat(lease).isNotNull();
            }
        } finally {
            task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void closeBeforeStartIsIdempotentAndPreventsAdmission() throws Exception {
        ProductHostConfiguration configuration = configuration();
        AtomicInteger modelCloses = new AtomicInteger();
        CodeTask task = new LongoCodeProductHost(configuration, new BlockingModel(), modelCloses::incrementAndGet)
            .open(request());
        task.close();
        task.close();
        task.closeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThatThrownBy(() -> task.start(AgentRequest.text("Too late")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");
        assertThat(modelCloses).hasValue(1);
        catalog(configuration);
        try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
            assertThat(lease).isNotNull();
        }
    }

    @Test
    void resourceCloseFailureIsReportedWithoutSkippingTheRemainingSafeReleases() throws Exception {
        ProductHostConfiguration configuration = configuration();
        AtomicInteger modelCloses = new AtomicInteger();
        CodeTask task = new LongoCodeProductHost(configuration, new BlockingModel(), () -> {
            modelCloses.incrementAndGet();
            throw new IllegalStateException("fixture provider close failure");
        }).open(request());
        assertThatThrownBy(() -> task.closeAsync().toCompletableFuture().join())
            .hasRootCauseMessage("fixture provider close failure");
        task.close();
        assertThat(modelCloses).hasValue(1);
        catalog(configuration);
        try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
            assertThat(lease).isNotNull();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void failedOpenPreservesTheOriginalFailureAndReleasesTheLease(boolean fatal, boolean sameFailure) throws Exception {
        ProductHostConfiguration configuration = configuration();
        Throwable original = fatal ? new LinkageError("fixture assembly failure")
                : new IllegalStateException("fixture assembly failure");
        Throwable cleanupFailure = sameFailure ? original : new IllegalStateException("fixture cleanup failure");
        AtomicInteger modelCloses = new AtomicInteger();
        var profile = io.github.ohyusu.longo.producthost.provider.ProductModelFactory
                .builtInCapabilityProfile(configuration);
        LongoCodeProductHost host = new LongoCodeProductHost(configuration,
                selected -> io.github.ohyusu.longo.producthost.provider.ProductModelHandle.owned(
                        new BlockingModel(), instrumentation -> {
                            if (original instanceof Error error) throw error;
                            throw (RuntimeException) original;
                        }, io.github.ohyusu.longo.producthost.provider.ProductProviderUsageNormalizer.totalsOnly(),
                        profile, Optional.empty(), () -> {
                            modelCloses.incrementAndGet();
                            if (cleanupFailure instanceof Error error) throw error;
                            throw (RuntimeException) cleanupFailure;
                        }), selected -> profile, Optional.empty()) {};
        Throwable observed = org.assertj.core.api.Assertions.catchThrowable(() -> host.open(request()));
        var released = WorkspaceRunLeases.tryAcquireRunLease(configuration.workspace());
        try {
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> assertThat(observed).isSameAs(original),
                    () -> assertThat(modelCloses).hasValue(1),
                    () -> assertThat(original.getSuppressed())
                            .containsExactly(sameFailure ? new Throwable[0] : new Throwable[] {cleanupFailure}),
                    () -> assertThat(released).as("A failed unpublished task must return its workspace lease").isPresent());
        } finally {
            released.ifPresent(WorkspaceRunLeases.RunLease::close);
        }
    }

    @Test
    void concurrentStartAndCloseNeverLoseAnAdmittedRunOrReleaseItsResourcesEarly() throws Exception {
        ProductHostConfiguration configuration = configuration();
        BlockingModel model = new BlockingModel();
        AtomicInteger modelCloses = new AtomicInteger();
        CodeTask task =
                new LongoCodeProductHost(configuration, model, modelCloses::incrementAndGet).open(request());
        CountDownLatch startTogether = new CountDownLatch(1);
        CompletableFuture<Void> admission = CompletableFuture.runAsync(() -> {
            try {
                startTogether.await();
                try {
                    task.start(AgentRequest.text("Concurrent admission"));
                } catch (IllegalStateException closedFirst) {
                    assertThat(closedFirst).hasMessageContaining("closed");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        });
        CompletableFuture<Void> close = CompletableFuture.runAsync(() -> {
            try {
                startTogether.await();
                task.close();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        });
        startTogether.countDown();
        CompletableFuture.allOf(admission, close).get(10, TimeUnit.SECONDS);
        task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(modelCloses).hasValue(1);
        catalog(configuration);
        try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
            assertThat(lease).isNotNull();
        }
    }

    @Test
    void headlessServiceAdmissionCannotBypassTaskClosure() throws Exception {
        ProductHostConfiguration configuration = configuration();
        BlockingModel model = new BlockingModel();
        CodeTask task = new LongoCodeProductHost(configuration, model).open(request());
        var run = task.service().start(AgentRequest.text("Use the headless facade"));
        assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
        task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS)).isNotNull();
        assertThatThrownBy(() -> task.service().start(AgentRequest.text("After close")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no longer admits");
        catalog(configuration);
        try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
            assertThat(lease).isNotNull();
        }
    }

    @Test
    void closeFindsAHeadlessRunAdmittedBeforeItsStartCallReturns() throws Exception {
        ProductHostConfiguration configuration = configuration();
        BlockingModel model = new BlockingModel();
        AtomicInteger modelCloses = new AtomicInteger();
        AtomicInteger runnerCloses = new AtomicInteger();
        CountDownLatch admitted = new CountDownLatch(1);
        CountDownLatch returnHandle = new CountDownLatch(1);
        LongoCodeProductHost host =
                new LongoCodeProductHost(configuration, model, modelCloses::incrementAndGet) {
            @Override
            protected AgentRunner createTaskRunner(ProductTaskRuntime runtime) {
                AgentRunner delegate = super.createTaskRunner(runtime);
                return new AgentRunner() {
                    @Override
                    public AgentRunHandle start(Agent agent, AgentRequest request) {
                        AgentRunHandle run = delegate.start(agent, request);
                        admitted.countDown();
                        try {
                            if (!returnHandle.await(10, TimeUnit.SECONDS)) {
                                throw new AssertionError("Start handle was not released");
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        }
                        return run;
                    }

                    @Override
                    public void close() {
                        runnerCloses.incrementAndGet();
                        delegate.close();
                    }
                };
            }
        };
        CodeTask task = host.open(request());
        var admission = CompletableFuture.supplyAsync(() -> task.service().start(AgentRequest.text("Headless race")));
        CompletableFuture<Void> closing = null;
        try {
            assertThat(admitted.await(5, TimeUnit.SECONDS)).isTrue();
            CountDownLatch closeInvoked = new CountDownLatch(1);
            AtomicReference<Thread> closeThread = new AtomicReference<>();
            closing = CompletableFuture.runAsync(() -> {
                closeThread.set(Thread.currentThread());
                closeInvoked.countDown();
                task.closeAsync().toCompletableFuture().join();
            });
            assertThat(closeInvoked.await(5, TimeUnit.SECONDS)).isTrue();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (closeThread.get().getState() != Thread.State.BLOCKED && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertThat(closeThread.get().getState()).isEqualTo(Thread.State.BLOCKED);
            assertThat(closeThread.get().getStackTrace()).anySatisfy(frame -> {
                assertThat(frame.getClassName()).isEqualTo("io.github.ohyusu.longo.code.CodeAgentService");
                assertThat(frame.getMethodName()).isEqualTo("stopAdmission");
            });
            assertThat(closing).isNotDone();
            catalog(configuration);
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(configuration.workspace())).isEmpty();
            assertThat(modelCloses).hasValue(0);
            returnHandle.countDown();
            var run = admission.get(5, TimeUnit.SECONDS);
            closing.get(10, TimeUnit.SECONDS);
            assertThat(run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS)).isNotNull();
            task.closeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(runnerCloses).hasValue(1);
            assertThat(modelCloses).hasValue(1);
            catalog(configuration);
            try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
                assertThat(lease).isNotNull();
            }
        } finally {
            returnHandle.countDown();
            admission.get(5, TimeUnit.SECONDS);
            task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (closing != null) {
                closing.get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void failedSettlementRetainsOwnershipUntilPositiveEvidenceAllowsResourceClosure() throws Exception {
        ProductHostConfiguration configuration = configuration();
        BlockingModel model = new BlockingModel();
        AtomicInteger modelCloses = new AtomicInteger();
        CodeTask task =
                new LongoCodeProductHost(configuration, model, modelCloses::incrementAndGet).open(request());
        CodeWorkspace workspace = workspace(task);
        var run = task.start(AgentRequest.text("Inspect"));
        try {
            assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
            workspace.commandDispatchStarted();
            run.cancel("A dispatched command has no settlement proof");
            assertThatThrownBy(() -> run.outcome().toCompletableFuture().get(10, TimeUnit.SECONDS))
                .hasRootCauseMessage(
                        "Workspace command settlement is unconfirmed; workspace ownership must be retained");
            catalog(configuration);
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(configuration.workspace())).isEmpty();
            assertThat(modelCloses).hasValue(0);
            assertThatThrownBy(workspace::requireMutationOpen).hasMessageContaining("no longer admits mutations");
            // Inject positive proof for this synthetic command before requesting
            // cleanup. The failed terminal outcome itself is never that proof.
            workspace.commandSettlementConfirmed();
            task.closeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
            task.closeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(run.outcome().toCompletableFuture()).isCompletedExceptionally();
            assertThat(modelCloses).hasValue(1);
            catalog(configuration);
            try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
                assertThat(lease).isNotNull();
            }
        } finally {
            workspace.commandSettlementConfirmed();
            task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void exceptionalProductAssessmentStillClosesResourcesAndReleasesASettledWorkspace() throws Exception {
        ProductHostConfiguration configuration = configuration();
        BlockingModel model = new BlockingModel();
        AtomicInteger modelCloses = new AtomicInteger();
        CodeTask task =
                new LongoCodeProductHost(configuration, model, modelCloses::incrementAndGet).open(request());
        var run = task.start(AgentRequest.text("Inspect"));
        assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
        // Inject assessment failure before the Host's outcome finalizer.
        workspace(task).close();
        task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(run.outcome().toCompletableFuture()).isCompletedExceptionally();
        assertThat(modelCloses).hasValue(1);
        catalog(configuration);
        try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
            assertThat(lease).isNotNull();
        }
    }

    @Test
    void realCommandCancellationSettlesBeforeClosingTheWorkspaceAndReleasingItsLease() throws Exception {
        ProductHostConfiguration configuration = configuration();
        // This child uses only JDK classes and the compiled test fixture.
        String classPath = Path
            .of(SlowTerminationCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI())
            .toString();
        String command = JsonMapper
            .builder()
            .build()
            .writeValueAsString(Map.of("argv",
                    List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classPath,
                            SlowTerminationCommand.class.getName()), "timeoutSeconds", 10));
        AgentModel model = new BlockingModel() {
            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "command-response"), "",
                        List.of(new ToolCall(ToolCallId.of("writer"), "run_command", command)))));
            }
        };
        CodeTask task = new LongoCodeProductHost(configuration, model).open(request());
        var run = task.start(AgentRequest.text("Run the local lifecycle fixture"));
        Path ready = configuration.workspace().resolve("ready");
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (!Files.exists(ready) && System.nanoTime() < until) {
                if (run.outcome().toCompletableFuture().isDone()) {
                    throw new AssertionError("Command ended before starting: " + run.await());
                }
                Thread.sleep(5);
            }
            assertThat(ready).exists();
            long pid = Long.parseLong(Files.readString(ready));
            var cleanup = task.closeAsync().toCompletableFuture();
            // If cancellation already fully settled on a slow test host, the
            // final assertions still check the invariant without timing guesses.
            catalog(configuration);
            var lease = WorkspaceRunLeases.tryAcquireRunLease(configuration.workspace());
            if (lease.isPresent()) {
                try (var acquired = lease.orElseThrow()) {
                    assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
                }
            }
            assertThat(run.outcome().toCompletableFuture().get(15, TimeUnit.SECONDS)).isNotNull();
            cleanup.get(15, TimeUnit.SECONDS);
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            catalog(configuration);
            try (var acquired = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
                assertThat(acquired).isNotNull();
            }
        } finally {
            task.closeAsync().toCompletableFuture().get(15, TimeUnit.SECONDS);
        }
    }

    public static final class SlowTerminationCommand {
        public static void main(String[] args) throws Exception {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
                while (System.nanoTime() < until) {
                    try {
                        Files.writeString(Path.of("settling"), "cleanup still owns the workspace");
                        Thread.sleep(5);
                    } catch (Exception ignored) {
                        return;
                    }
                }
            }));
            Files.writeString(Path.of("ready.pending"), Long.toString(ProcessHandle.current().pid()));
            Files.move(Path.of("ready.pending"), Path.of("ready"), StandardCopyOption.ATOMIC_MOVE);
            Thread.sleep(10_000);
        }
    }

    private ProductHostConfiguration configuration() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "openai",
                        "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                        "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY",
                        root.resolve("sessions").toString(), "LONGO_PRODUCT_STATE_FILE",
                        root.resolve("ui.json").toString()), workspace);
    }

    private static ProductSessionStore catalog(ProductHostConfiguration configuration) {
        return new ProductSessionStore(configuration.sessionDirectory(), configuration.workspace(),
                configuration.modelProfile());
    }

    private static CodeTaskRequest request() {
        ApprovalProvider reject =
                ignored -> CompletableFuture.completedFuture(
                        new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "test", "Unexpected approval",
                                Instant.now()));
        return new CodeTaskRequest(reject, CodeQuestionProvider.unavailable(), Optional.empty(), CodeRunIntent.NORMAL,
                CodeApprovalPolicy.FULL_ACCESS);
    }

    private static CodeWorkspace workspace(CodeTask task) throws Exception {
        var field = task.getClass().getDeclaredField("workspace");
        field.setAccessible(true);
        return (CodeWorkspace) field.get(task);
    }

    private static void awaitRuntimeTerminal(CodeAgentRun run) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!run.state().terminal() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertThat(run.state().terminal()).isTrue();
    }

    private static class BlockingModel implements AgentModel {
        private final CountDownLatch entered = new CountDownLatch(1);

        @Override
        public String id() {
            return "task-lifecycle-fixture";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            entered.countDown();
            return new CompletableFuture<>();
        }
    }
}
