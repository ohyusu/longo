package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProductRetainedTaskLifecycleTest {
    @TempDir
    Path root;

    @Test
    void suspensionWaitsForAnEnteredTerminalPublisherBeforeClosingItsResources() throws Exception {
        Fixture fixture = fixture();
        var run = fixture.task.start(AgentRequest.text("Inspect"));
        fixture.runner.complete();
        assertThat(fixture.runner.publishing.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            var cleanup = fixture.task.suspendRetainedExecution().toCompletableFuture();
            assertThat(cleanup).isNotDone();
            assertThat(fixture.modelCloses).hasValue(0);
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(fixture.workspace)).isEmpty();
            fixture.runner.publish.countDown();
            assertThat(run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS)).isNotNull();
            cleanup.get(5, TimeUnit.SECONDS);
            assertThat(fixture.runner.publications).hasValue(1);
            assertThat(fixture.modelCloses).hasValue(1);
            WorkspaceRunLeases.acquireRunLease(fixture.workspace).close();
        } finally {
            fixture.runner.publish.countDown();
            fixture.task.suspendRetainedExecution().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void completedRuntimeWithAssessmentStillQueuedAlsoOwnsTheLeaseUntilPublication() throws Exception {
        Fixture fixture = fixture();
        var run = fixture.task.start(AgentRequest.text("Inspect"));
        fixture.runner.publish.countDown();
        CompletableFuture<Void> cleanup;
        synchronized (fixture.runner.runtime.workspace().mutationLock()) {
            fixture.runner.complete();
            assertThat(fixture.runner.result).isDone();
            assertThat(run.outcome().toCompletableFuture()).isNotDone();
            cleanup = fixture.task.suspendRetainedExecution().toCompletableFuture();
            assertThat(cleanup).isNotDone();
            assertThat(fixture.modelCloses).hasValue(0);
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(fixture.workspace)).isEmpty();
        }
        assertThat(run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS)).isNotNull();
        cleanup.get(5, TimeUnit.SECONDS);
        assertThat(fixture.runner.publications).hasValue(1);
        assertThat(fixture.modelCloses).hasValue(1);
    }

    @Test
    void waitingSuspensionDoesNotAwaitAnUnresolvedRunAndRejectsLatePublication() throws Exception {
        Fixture fixture = fixture();
        var run = fixture.task.start(AgentRequest.text("Wait for an operator"));
        fixture.task.suspendRetainedExecution().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(fixture.runner.result).isNotDone();
        assertThat(fixture.modelCloses).hasValue(1);
        WorkspaceRunLeases.acquireRunLease(fixture.workspace).close();
        fixture.runner.complete();
        assertThatThrownBy(() -> run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS))
            .hasRootCauseMessage("Product terminal projection was suspended; retained admission requires recovery");
        assertThat(fixture.runner.publications).hasValue(0);
        fixture.task.suspendRetainedExecution().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @CsvSource({"cancel, false", "complete, false", "fail, false", "timeout, false",
            "cancel, true", "complete, true", "fail, true", "timeout, true"})
    void finishingAnOutcomeWaitCannotSuppressTerminalPublication(String action, boolean minimalRuntimeStage)
            throws Exception {
        Fixture fixture = fixture();
        fixture.runner.minimalResultView = minimalRuntimeStage;
        var run = fixture.task.start(AgentRequest.text("Inspect"));
        try {
            var observer = run.outcome().toCompletableFuture();
            switch (action) {
                case "cancel" -> observer.cancel(false);
                case "complete" -> observer.complete(null);
                case "fail" -> observer.completeExceptionally(new IllegalStateException("Caller stopped waiting"));
                case "timeout" -> observer.orTimeout(0, TimeUnit.MILLISECONDS);
                default -> throw new AssertionError(action);
            }
            observer.handle((outcome, failure) -> null).get(5, TimeUnit.SECONDS);
            assertThat(fixture.runner.result).isNotDone();
            assertThat(fixture.runner.runtime.runLease().isReleased()).isFalse();
            assertThat(fixture.modelCloses).hasValue(0);
            fixture.runner.publish.countDown();
            fixture.runner.complete();
            assertThat(fixture.runner.publishing.await(5, TimeUnit.SECONDS))
                .as("The real task must still publish its terminal outcome after a caller finishes waiting")
                .isTrue();
            assertThat(run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS)).isNotNull();
            assertThat(fixture.runner.publications).hasValue(1);
            assertThat(fixture.runner.runtime.runLease().isReleased()).isTrue();
        } finally {
            fixture.runner.publish.countDown();
            fixture.task.suspendRetainedExecution().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private Fixture fixture() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_"
                        + "PROVIDER", "openai", "LONGO_MODEL", "fixture", "OPENAI_API_KEY", "fixture-secret",
                        "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY",
                        root.resolve("catalog").toString(), "LONGO_PRODUCT_STATE_FILE",
                        root.resolve("ui.json").toString()), workspace);
        AtomicInteger modelCloses = new AtomicInteger();
        RetainedRunner runner = new RetainedRunner();
        AgentModel unused = new AgentModel() {
            @Override
            public String id() {
                return "unused";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                throw new AssertionError("Fixture runner must not invoke a Provider");
            }
        };
        LongoCodeProductHost host =
                new LongoCodeProductHost(configuration, unused, modelCloses::incrementAndGet) {
            @Override
            protected AgentRunner createTaskRunner(ProductTaskRuntime runtime) {
                runner.runtime = runtime;
                return runner;
            }
        };
        ProductCodeTask task = (ProductCodeTask) host.open(
                new CodeTaskRequest(ignored -> new CompletableFuture<>(), CodeQuestionProvider.unavailable(),
                        Optional.empty(), CodeRunIntent.NORMAL, CodeApprovalPolicy.FULL_ACCESS));
        return new Fixture(task, runner, modelCloses, workspace,
                new ProductSessionStore(configuration.sessionDirectory(), workspace, configuration.modelProfile()));
    }

    private record Fixture(ProductCodeTask task, RetainedRunner runner, AtomicInteger modelCloses, Path workspace,
            ProductSessionStore sessions) {}

    private static final class RetainedRunner implements AgentRunner, AgentRunHandle, ProductRetainedExecution {
        private final RunId id = RunId.of("retained-fixture");
        private final CompletableFuture<AgentResult> result = new CompletableFuture<>();
        private final CountDownLatch publishing = new CountDownLatch(1);
        private final CountDownLatch publish = new CountDownLatch(1);
        private final AtomicInteger publications = new AtomicInteger();
        private ProductTaskRuntime runtime;
        private boolean minimalResultView;

        void complete() {
            Instant now = Instant.now();
            result.complete(
                    new AgentResult(id, RunTermination.COMPLETED, "Done", List.of(), ModelUsage.zero(), now, now,
                            Optional.empty(), Optional.empty()));
        }

        @Override
        public AgentRunHandle start(Agent agent, AgentRequest request) {
            return this;
        }

        @Override
        public RunId id() {
            return id;
        }

        @Override
        public AgentRunState state() {
            return result.isDone() ? AgentRunState.COMPLETED : AgentRunState.RUNNING_MODEL;
        }

        @Override
        public Flow.Publisher<AgentEvent> events() {
            return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long count) {}

                @Override
                public void cancel() {}
            });
        }

        @Override
        public CompletionStage<ControlResult> steer(AgentMessage message) {
            return CompletableFuture.completedFuture(ControlResult.rejected("fixture"));
        }

        @Override
        public CompletionStage<ControlResult> followUp(AgentMessage message) {
            return steer(message);
        }

        @Override
        public CompletionStage<ControlResult> cancel(String reason) {
            throw new AssertionError("Suspension must not cancel retained execution");
        }

        @Override
        public CompletionStage<AgentResult> result() {
            return minimalResultView ? result.minimalCompletionStage() : result.copy();
        }

        @Override
        public void close() {}

        @Override
        public void detached() {}

        @Override
        public void published(CodeRunOutcome outcome) {
            publishing.countDown();
            try {
                if (!publish.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Terminal publication was not released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            assertThat(runtime.runLease().isReleased()).isFalse();
            publications.incrementAndGet();
        }
    }
}
