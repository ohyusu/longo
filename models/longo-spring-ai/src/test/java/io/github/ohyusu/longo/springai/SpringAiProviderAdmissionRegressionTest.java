package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class SpringAiProviderAdmissionRegressionTest {
    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void accountedDispatchRejectsUnverifiedProviderBeforeMapping(SpringAiInvocationMode mode) {
        CountingProvider provider = new CountingProvider();
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(mode)
                .optionsFactory((request, tools) -> { throw new AssertionError("Options must not be evaluated"); })
                .executor(Runnable::run).build();
        ModelCallContext logical = context(new AtomicBoolean());
        assertThatThrownBy(() -> model.generate(request(), logical.physicalAttempt(1, logical.deadline()),
                ignored -> {}).toCompletableFuture().join())
                .hasCauseInstanceOf(ModelExecutionException.class)
                .satisfies(failure -> {
                    ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                    assertThat(cause.errorCode()).isEqualTo("SPRING_AI_SINGLE_ATTEMPT_UNVERIFIED");
                });
        assertThat(provider.calls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void verifiedHostConfigurationAdmitsOneProviderInvocation(SpringAiInvocationMode mode) {
        CountingProvider provider = new CountingProvider();
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(mode)
                .singlePhysicalAttemptGuaranteed().executor(Runnable::run).build();
        ModelCallContext logical = context(new AtomicBoolean());
        assertThat(model.generate(request(), logical.physicalAttempt(1, logical.deadline()),
                ignored -> {}).toCompletableFuture().join().message().requireTextOnly()).isEqualTo("answer");
        assertThat(provider.calls).hasValue(1);
    }

    @Test
    void tokenCancellationWhileQueuedDoesNotEnterProvider() {
        CountingProvider provider = new CountingProvider();
        AtomicReference<Runnable> queued = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        SpringAiModel model = SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.BLOCKING).executor(queued::set).build();
        var result = model.generate(request(), context(cancelled), ignored -> {}).toCompletableFuture();

        assertThat(queued.get()).isNotNull();
        cancelled.set(true);
        queued.get().run();

        assertThatThrownBy(result::join).hasCauseInstanceOf(AgentCancellationException.class);
        assertThat(provider.calls).hasValue(0);
    }

    @Test
    void cancellationDuringOptionsPreparationDoesNotEnterStreamingProvider() {
        CountingProvider provider = new CountingProvider();
        AtomicBoolean cancelled = new AtomicBoolean();
        SpringAiModel model = SpringAiModel.builder(provider)
                .optionsFactory((request, tools) -> {
                    cancelled.set(true);
                    return new DefaultSpringAiChatOptionsFactory().create(request, tools);
                }).build();

        assertThatThrownBy(() -> model.generate(request(), context(cancelled), ignored -> {})
                .toCompletableFuture().join()).hasCauseInstanceOf(AgentCancellationException.class);
        assertThat(provider.calls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void expiredContextDoesNotEnterProvider(SpringAiInvocationMode mode) {
        CountingProvider provider = new CountingProvider();
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(mode).executor(Runnable::run).build();
        ModelCallContext expired = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.EPOCH, () -> false);

        assertThatThrownBy(() -> model.generate(request(), expired, ignored -> {}).toCompletableFuture().join())
                .hasCauseInstanceOf(AgentCancellationException.class);
        assertThat(provider.calls).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({"BLOCKING,false", "BLOCKING,true", "STREAMING,false", "STREAMING,true"})
    void resourceToolPayloadCannotBeHiddenByStructuredJson(SpringAiInvocationMode mode, boolean structured) {
        CountingProvider provider = new CountingProvider();
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(mode).executor(Runnable::run).build();
        ToolResultPayload payload = ToolResultPayload.of(List.of(
                new ToolResultPayload.Text("Screenshot evidence"),
                new ToolResultPayload.Resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3}))),
                structured ? Optional.of("{\"width\":320}") : Optional.empty());
        ToolCall call = new ToolCall(ToolCallId.of("inspect-call"), "inspect", "{}");
        ModelRequest request = new ModelRequest(List.of(
                AgentMessage.user(MessageId.of("user"), "Inspect"),
                AgentMessage.assistant(MessageId.of("assistant"), "", List.of(call)),
                AgentMessage.tool(MessageId.of("tool"), call.id(), payload,
                        new ToolResultFact("inspect", ToolResult.Outcome.SUCCEEDED,
                                ToolResult.Disposition.CONTINUE, ""), Map.of())), List.of(), Map.of());

        assertThatThrownBy(() -> model.generate(request, context(new AtomicBoolean()), ignored -> {})
                .toCompletableFuture().join())
                .hasCauseInstanceOf(ModelExecutionException.class)
                .hasRootCauseMessage("Tool result payload contains non-text content")
                .satisfies(failure -> {
                    ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                    assertThat(cause.errorCode()).isEqualTo("SPRING_AI_INVALID_REQUEST");
                });
        assertThat(provider.calls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void cancellationThrownByProviderRetainsUnknownOutcome(SpringAiInvocationMode mode) {
        CountingProvider provider = new CountingProvider();
        provider.failure = new AgentCancellationException("Provider cancelled after entering its call");
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(mode).executor(Runnable::run).build();

        assertThatThrownBy(() -> model.generate(request(), context(new AtomicBoolean()), ignored -> {})
                .toCompletableFuture().join())
                .hasCauseInstanceOf(ModelExecutionException.class)
                .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                        .isEqualTo(ModelFailureKind.UNKNOWN));
        assertThat(provider.calls).hasValue(1);
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "test")), List.of(), Map.of());
    }

    private static ModelCallContext context(AtomicBoolean cancelled) {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"),
                Instant.now().plusSeconds(60), cancelled::get);
    }

    private static ChatResponse response() {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("answer").build(),
                ChatGenerationMetadata.builder().finishReason("stop").build())),
                ChatResponseMetadata.builder().id("response").model("test-model")
                        .usage(new DefaultUsage(1, 1)).build());
    }

    private static final class CountingProvider implements ChatModel {
        private final AtomicInteger calls = new AtomicInteger();
        private RuntimeException failure;

        @Override
        public ChatResponse call(Prompt prompt) {
            calls.incrementAndGet();
            if (failure != null) {
                throw failure;
            }
            return response();
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            calls.incrementAndGet();
            return failure == null ? Flux.just(response()) : Flux.error(failure);
        }
    }
}
