package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class ProductTitleTaskLifecycleTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closingACompletedTaskWaitsForItsAdmittedTitleResources(boolean openingFactory) throws Exception {
        ProductHostConfiguration configuration = configuration();
        CountDownLatch titleEntered = new CountDownLatch(1);
        CountDownLatch titleReturn = new CountDownLatch(1);
        AtomicInteger titleCloses = new AtomicInteger();
        AtomicInteger titleCalls = new AtomicInteger();
        AgentModel titleModel = model((request, context) -> {
            titleCalls.incrementAndGet();
            if (!openingFactory) {
                titleEntered.countDown();
                await(titleReturn);
            }
            return CompletableFuture.completedFuture(answer("Late generated title"));
        });
        LongoCodeProductHost host = new LongoCodeProductHost(configuration,
                selected -> ProductModelHandle.borrowed(model((request, context) ->
                        CompletableFuture.completedFuture(answer("The requested explanation is complete."))),
                        ProductModelFactory.builtInCapabilityProfile(selected)),
                ProductModelFactory::builtInCapabilityProfile,
                Optional.of(selected -> {
                    ProductModelHandle handle = ProductModelHandle.owned(titleModel, titleCloses::incrementAndGet);
                    if (openingFactory) {
                        titleEntered.countDown();
                        await(titleReturn);
                    }
                    return handle;
                }));
        SessionId session = SessionId.of("title-resource-lifecycle");
        CodeTask task = host.open(request(session));
        CompletableFuture<CompletionStage<Void>> closeRequest = null;
        try {
            var run = task.start(AgentRequest.text("Explain the current project structure."));
            assertThat(titleEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS)).isNotNull();
            String originalTitle = host.sessions(10).get(0).title();

            closeRequest = CompletableFuture.supplyAsync(task::closeAsync);
            CompletableFuture<Void> cleanup = closeRequest.get(2, TimeUnit.SECONDS).toCompletableFuture();
            assertThat(cleanup).as("Task closure must include its still-owned title Provider handle").isNotDone();
            assertThat(titleCloses).hasValue(0);
            assertThat(task.closeAsync().toCompletableFuture().cancel(false)).isTrue();
            assertThat(task.closeAsync().toCompletableFuture())
                    .as("Cancelling one cleanup observer cannot close the title handle").isNotDone();

            titleReturn.countDown();
            cleanup.get(5, TimeUnit.SECONDS);
            assertThat(titleCloses).hasValue(1);
            assertThat(titleCalls).hasValue(openingFactory ? 0 : 1);
            assertThat(host.sessions(10).get(0).title()).isEqualTo(originalTitle);
        } finally {
            titleReturn.countDown();
            if (closeRequest != null) {
                closeRequest.get(5, TimeUnit.SECONDS).toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
            task.closeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void titleHandleCloseFailureRemainsObservableAfterOtherTaskResourcesAreReleased() throws Exception {
        ProductHostConfiguration configuration = configuration();
        CountDownLatch titleCloseEntered = new CountDownLatch(1);
        CountDownLatch titleCloseReturn = new CountDownLatch(1);
        CountDownLatch taskModelClosed = new CountDownLatch(1);
        AtomicInteger titleCloses = new AtomicInteger();
        LongoCodeProductHost host = new LongoCodeProductHost(configuration,
                selected -> ProductModelHandle.owned(model((request, context) ->
                        CompletableFuture.completedFuture(answer("The requested explanation is complete."))),
                        ProductModelFactory.builtInCapabilityProfile(selected), taskModelClosed::countDown),
                ProductModelFactory::builtInCapabilityProfile,
                Optional.of(selected -> ProductModelHandle.owned(model((request, context) ->
                        CompletableFuture.completedFuture(answer("Project structure"))), () -> {
                            titleCloses.incrementAndGet();
                            titleCloseEntered.countDown();
                            await(titleCloseReturn);
                            throw new IllegalStateException("fixture title handle close failure");
                        })));
        CodeTask task = host.open(request(SessionId.of("title-close-failure")));
        try {
            var run = task.start(AgentRequest.text("Explain the current project structure."));
            assertThat(titleCloseEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(run.outcome().toCompletableFuture().get(5, TimeUnit.SECONDS)).isNotNull();
            CompletableFuture<Void> cleanup = task.closeAsync().toCompletableFuture();
            assertThat(taskModelClosed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cleanup).isNotDone();
            try (var lease = WorkspaceRunLeases.acquireRunLease(configuration.workspace())) {
                assertThat(lease).isNotNull();
            }
            titleCloseReturn.countDown();
            assertThatThrownBy(() -> cleanup.get(5, TimeUnit.SECONDS))
                    .hasRootCauseMessage("fixture title handle close failure");
            assertThat(titleCloses).hasValue(1);
            assertThatThrownBy(() -> task.closeAsync().toCompletableFuture().join())
                    .hasRootCauseMessage("fixture title handle close failure");
        } finally {
            titleCloseReturn.countDown();
            task.closeAsync().handle((ignored, failure) -> null).toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static CodeTaskRequest request(SessionId session) {
        return new CodeTaskRequest(ignored -> CompletableFuture.completedFuture(
                new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "test", "Unexpected approval", Instant.now())),
                CodeQuestionProvider.unavailable(), Optional.of(session), CodeRunIntent.NORMAL,
                CodeApprovalPolicy.FULL_ACCESS);
    }

    private ProductHostConfiguration configuration() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY", root.resolve("sessions").toString(),
                "LONGO_PRODUCT_STATE_FILE", root.resolve("ui.json").toString()), workspace);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Title operation was not released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static ModelResponse answer(String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("lifecycle-response"), text, List.of()));
    }

    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> body) {
        return new AgentModel() {
            @Override public String id() { return "title-lifecycle-fixture"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return body.apply(request, context);
            }
        };
    }
}
