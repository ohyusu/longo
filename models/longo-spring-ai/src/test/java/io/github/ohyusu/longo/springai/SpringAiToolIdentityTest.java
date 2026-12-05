package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAiToolIdentityTest {
    @Test
    void maximumLengthProviderIdIsPreservedThroughTheNextRequest() {
        String id = "x".repeat(160);
        for (SpringAiInvocationMode mode : SpringAiInvocationMode.values()) {
            AtomicReference<Prompt> dispatched = new AtomicReference<>();
            ChatModel provider = new ChatModel() {
                @Override
                public ChatResponse call(Prompt prompt) {
                    dispatched.set(prompt);
                    return chunk(id, "{}", "tool_calls");
                }

                @Override
                public Flux<ChatResponse> stream(Prompt prompt) {
                    return Flux.just(call(prompt));
                }
            };
            SpringAiModel model = model(provider, mode);
            ModelResponse first = model
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join();
            assertThat(first.message().toolCalls().get(0).id().value()).isEqualTo(id);
            model
                .generate(new ModelRequest(List.of(request().messages().get(0), first.message()), List.of(), Map.of()), context(), ignored -> {})
                .toCompletableFuture()
                .join();
            AssistantMessage outgoing = (AssistantMessage) dispatched.get().getInstructions().get(1);
            assertThat(outgoing.getToolCalls().get(0).id()).isEqualTo(id);
        }
    }

    @Test
    void unrepresentableProviderIdsFailClosedWithoutCallingTheTransportClassifier() {
        for (String id : List.of("x".repeat(161), " call", "call ", " \t ")) {
            for (SpringAiInvocationMode mode : SpringAiInvocationMode.values()) {
                ChatModel provider = new ChatModel() {
                    @Override
                    public ChatResponse call(Prompt prompt) {
                        return chunk(id, "{}", "tool_calls");
                    }

                    @Override
                    public Flux<ChatResponse> stream(Prompt prompt) {
                        return Flux.just(call(prompt));
                    }
                };
                assertUnknown(model(provider, mode).generate(request(), context(), ignored -> {}));
            }
        }
    }

    @Test
    void distinctRawIdsCannotBecomeOneExecutableCallThroughHashNormalization() throws Exception {
        String raw = "x".repeat(161);
        String alias = "sha256-"
                + HexFormat
                    .of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        ChatModel provider = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("stream-only fixture");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.just(chunk(raw, "{", ""), chunk(alias, "}", "tool_calls"));
            }
        };
        assertUnknown(model(provider, SpringAiInvocationMode.STREAMING).generate(request(), context(), ignored -> {}));
    }

    @Test
    void invalidIdentityOverridesNonSuccessFinishEvidenceAndCustomRetryClassification() {
        for (SpringAiInvocationMode mode : SpringAiInvocationMode.values()) {
            AtomicInteger classifications = new AtomicInteger();
            ChatModel provider = new ChatModel() {
                @Override
                public ChatResponse call(Prompt prompt) {
                    return chunk("x".repeat(161), "{}", "length");
                }

                @Override
                public Flux<ChatResponse> stream(Prompt prompt) {
                    return Flux.just(call(prompt));
                }
            };
            SpringAiModel model = SpringAiModel
                .builder(provider)
                .invocationMode(mode)
                .executor(Runnable::run)
                .failureClassifier(failure -> {
                    classifications.incrementAndGet();
                    return new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "CUSTOM_RETRY",
                            "Custom transport classification", failure, Optional.empty());
                })
                .build();
            assertUnknown(model.generate(request(), context(), ignored -> {}));
            assertThat(classifications).hasValue(0);
        }
    }

    private static SpringAiModel model(ChatModel provider, SpringAiInvocationMode mode) {
        return SpringAiModel
            .builder(provider)
            .invocationMode(mode)
            .executor(Runnable::run)
            .failureClassifier(failure -> {
                throw new AssertionError("Adapter identity rejection is not a provider transport failure", failure);
            })
            .build();
    }

    private static void assertUnknown(CompletionStage<ModelResponse> result) {
        assertThatThrownBy(() -> result.toCompletableFuture().join()).satisfies(failure -> {
            assertThat(failure.getCause()).isInstanceOf(ModelExecutionException.class);
            ModelExecutionException cause = (ModelExecutionException) failure.getCause();
            assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
            assertThat(cause.errorCode()).isEqualTo("SPRING_AI_INVALID_RESPONSE");
        });
    }

    private static ChatResponse chunk(String id, String arguments, String finishReason) {
        AssistantMessage output = AssistantMessage
            .builder()
            .content("")
            .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", "refund", arguments)))
            .build();
        return new ChatResponse(List.of(
                        new Generation(output, ChatGenerationMetadata.builder().finishReason(finishReason).build())),
                ChatResponseMetadata.builder().id("response").model("test").build());
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "test")), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30), () -> false);
    }
}
