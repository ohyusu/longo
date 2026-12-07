package io.github.ohyusu.longo.springai;

import java.util.concurrent.ExecutionException;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAiResponseIntegrityTest {
    @Test
    void responseIdentityCannotChangeBetweenToolArgumentChunks() {
        assertUnknown(chunk("A", "model", "", "{\"amount\":"), chunk("B", "model", "tool_calls", "100}"), "response ID");
    }

    @Test
    void modelIdentityCannotChangeBetweenToolArgumentChunks() {
        assertUnknown(chunk("A", "model", "", "{\"amount\":"), chunk("A", "other-model", "tool_calls", "100}"), "model");
    }

    @Test
    void conflictingTerminalEvidenceCannotBecomeCompleteOrKnownFailure() {
        assertUnknown(chunk("A", "model", "length", "{\"amount\":"), chunk("A", "model", "tool_calls", "100}"),
                "finish reason");
    }

    @Test
    void reusedToolIdentityCannotBecomeKnownFailureFromTheSameChunksFinishReason() {
        for (String finish : List.of("length", "content_filter")) {
            ChatResponse conflicting = new ChatResponse(List.of(
                            new Generation(AssistantMessage
                                        .builder()
                                        .content("")
                                        .toolCalls(List.of(
                                                new AssistantMessage.ToolCall("call1", "function", "other", "{}")))
                                        .build(), ChatGenerationMetadata.builder().finishReason(finish).build())),
                    ChatResponseMetadata.builder().id("A").model("model").build());
            assertUnknown(chunk("A", "model", "", "{}"), conflicting, "another name");
        }
    }

    @Test
    void outputAfterTerminalEvidenceIsNotAdmitted() {
        assertUnknown(chunk("A", "model", "tool_calls", "{\"amount\":100}"), chunk("A", "model", "", "0"),
                "after terminal");
    }

    @Test
    void consistentMetadataAndUsageTrailerPreserveOneCompleteResponse() {
        ModelResponse response = stream(chunk("A", "model", "_UNKNOWN", "{\"amount\":"),
                chunk("A", "model", "tool_calls", "100}"), chunk("A", "model", "TOOL_CALLS", null),
                new ChatResponse(List.of(),
                        ChatResponseMetadata.builder().id("A").model("model").usage(new DefaultUsage(7, 3)).build()));
        assertThat(response.status()).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(response.providerResponseId()).contains("A");
        assertThat(response.message().toolCalls()).hasSize(1);
        assertThat(response.message().toolCalls().get(0).input().raw()).isEqualTo("{\"amount\":100}");
        assertThat(response.usage().inputTokens()).isEqualTo(7);
        assertThat(response.usage().outputTokens()).isEqualTo(3);
    }

    @Test
    void changedIdentityOnUsageOnlyTrailerIsRejected() {
        assertUnknown(chunk("A", "model", "tool_calls", "{}"),
                new ChatResponse(List.of(),
                        ChatResponseMetadata.builder().id("B").model("model").usage(new DefaultUsage(7, 3)).build()),
                "response ID");
    }

    @Test
    void unusableBlockingResponseRetainsExplicitNonSuccessEvidence() {
        ChatResponse response = new ChatResponse(List.of(
                        new Generation(AssistantMessage
                                    .builder()
                                    .content("")
                                    .toolCalls(List.of(new AssistantMessage.ToolCall("", "function", "refund", "{}")))
                                    .build(), ChatGenerationMetadata.builder().finishReason("length").build())),
                ChatResponseMetadata.builder().id("A").usage(new DefaultUsage(11, 2)).build());
        ChatModel stub = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return response;
            }
        };
        assertThatThrownBy(() -> SpringAiModel
            .builder(stub)
            .invocationMode(SpringAiInvocationMode.BLOCKING)
            .executor(Runnable::run)
            .build()
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                assertThat(cause.providerResponseId()).contains("A");
                assertThat(cause.usage().inputTokens()).isEqualTo(11);
                assertThat(cause.usage().outputTokens()).isEqualTo(2);
            });
    }

    @Test
    void invalidVisibleResponseCannotBorrowNonSuccessEvidenceFromThinkingBlock() {
        var thinking = new Generation(AssistantMessage.builder().content("hidden")
                .properties(Map.of("thinking", true)).build(), ChatGenerationMetadata.builder().finishReason("length").build());
        var answer = new Generation(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call", "function", "", "{}"))).build(),
                ChatGenerationMetadata.builder().finishReason("tool_calls").build());
        var response = new ChatResponse(List.of(thinking, answer));
        ChatModel stub = new ChatModel() {
            @Override public ChatResponse call(Prompt prompt) { return response; }
        };
        assertThatThrownBy(() -> SpringAiModel.builder(stub).invocationMode(SpringAiInvocationMode.BLOCKING)
                .executor(Runnable::run).build().generate(request(), context(), ignored -> {}).toCompletableFuture().join())
                .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                        .isEqualTo(ModelFailureKind.UNKNOWN));
    }

    @Test
    void unusableBlockingResponsePreservesUsageWithoutInventingTerminalKnowledge() {
        for (Usage usage : List.of(new DefaultUsage(7, 3), malformedUsage())) {
            var metadata = ChatResponseMetadata.builder().id("A").usage(usage).build();
            ChatResponse response = new ChatResponse(List.of(), metadata);
            ChatModel stub = new ChatModel() {
                @Override
                public ChatResponse call(Prompt prompt) {
                    return response;
                }
            };
            assertThatThrownBy(() -> SpringAiModel
                .builder(stub)
                .invocationMode(SpringAiInvocationMode.BLOCKING)
                .executor(Runnable::run)
                .build()
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .get(1, TimeUnit.SECONDS))
                .satisfies(failure -> {
                    ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                    assertThat(cause.errorCode()).isEqualTo("SPRING_AI_INVALID_RESPONSE");
                    assertThat(cause.providerResponseId()).contains("A");
                    assertThat(cause.usage()).isEqualTo(
                            usage.getPromptTokens() < 0 ? ModelUsage.unreported() : ModelUsage.tokens(7, 3));
                });
        }
    }

    @Test
    void unterminatedStreamRetainsObservedUsage() {
        assertThatThrownBy(() -> stream(usageTrailer())).satisfies(failure -> {
            ModelExecutionException cause = (ModelExecutionException) failure.getCause();
            assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
            assertThat(cause.errorCode()).isEqualTo("SPRING_AI_STREAM_OUTCOME_UNKNOWN");
            assertThat(cause.providerResponseId()).contains("A");
            assertThat(cause.usage()).isEqualTo(ModelUsage.tokens(7, 3));
        });
    }

    @Test
    void failedStreamRetainsObservedUsageAndTransportCause() {
        IllegalStateException transportFailure = new IllegalStateException("connection closed");
        assertThatThrownBy(() -> stream(Flux.concat(Flux.just(usageTrailer()), Flux.error(transportFailure)),
                SpringAiFailureClassifier.conservative()))
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                assertThat(cause.errorCode()).isEqualTo("SPRING_AI_CALL_OUTCOME_UNKNOWN");
                assertThat(cause.getCause()).isSameAs(transportFailure);
                assertThat(cause.providerResponseId()).contains("A");
                assertThat(cause.usage()).isEqualTo(ModelUsage.tokens(7, 3));
            });
        assertThatThrownBy(() -> stream(usageTrailer(),
                new ChatResponse(List.of(), ChatResponseMetadata.builder().id("A").usage(malformedUsage()).build())))
            .satisfies(failure -> {
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                assertThat(cause.getCause()).isInstanceOf(IllegalArgumentException.class);
                assertThat(cause.providerResponseId()).contains("A");
                assertThat(cause.usage()).isEqualTo(ModelUsage.tokens(7, 3));
            });
    }

    @Test
    void classifierEvidenceIsCompletedWithoutAddingOrOverwritingTheSameCallsFacts() {
        IllegalStateException transportFailure = new IllegalStateException("connection closed");
        ModelUsage partial = new ModelUsage(2, 3, new BigDecimal("0.12"), false, true, true);
        ModelUsage complete = new ModelUsage(7, 3, new BigDecimal("0.12"));
        for (ModelUsage known : List.of(partial, complete)) {
            ModelExecutionException classified = new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "PROVIDER_FAILURE", "provider detail", transportFailure, Optional.empty(),
                    Optional.of(Duration.ofSeconds(2)), known);
            assertThatThrownBy(() -> stream(Flux.concat(Flux.just(usageTrailer()), Flux.error(transportFailure)), ignored -> classified))
                .satisfies(failure -> {
                    ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                    assertThat(cause.errorCode()).isEqualTo(classified.errorCode());
                    assertThat(cause.getMessage()).isEqualTo(classified.getMessage());
                    assertThat(cause.getCause()).isSameAs(transportFailure);
                    assertThat(cause.retryAfter()).isEqualTo(classified.retryAfter());
                    assertThat(cause.providerResponseId()).contains("A");
                    assertThat(cause.usage()).isEqualTo(complete);
                });
        }
        for (ModelExecutionException classified :
                List.of(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "PROVIDER_FAILURE",
                                "provider detail", transportFailure, Optional.of("B"),
                                Optional.of(Duration.ofSeconds(2)), complete),
                        new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "PROVIDER_FAILURE",
                                "provider detail", transportFailure, Optional.of("A"),
                                Optional.of(Duration.ofSeconds(2)), new ModelUsage(9, 3, new BigDecimal("0.12"))),
                        new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "PROVIDER_FAILURE",
                                "provider detail", transportFailure, Optional.of("A"),
                                Optional.of(Duration.ofSeconds(2)),
                                new ModelUsage(9, 3, new BigDecimal("0.12"), false, true, true)))) {
            assertThatThrownBy(() -> stream(Flux.concat(Flux.just(usageTrailer()), Flux.error(transportFailure)), ignored -> classified))
                .satisfies(failure -> {
                    ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                    assertThat(cause.errorCode()).isEqualTo(classified.errorCode());
                    assertThat(cause.getMessage()).isEqualTo(classified.getMessage());
                    assertThat(cause.getCause()).isSameAs(transportFailure);
                    assertThat(cause.retryAfter()).isEqualTo(classified.retryAfter());
                    assertThat(cause.providerResponseId()).isEqualTo(classified.providerResponseId());
                    assertThat(cause.usage()).isEqualTo(classified.usage());
                    assertThat(cause.getSuppressed())
                        .anySatisfy(diagnostic -> assertThat(diagnostic)
                            .hasMessageContaining("conflicts with observed response evidence"));
                });
        }
    }

    @Test
    void oversizedProviderIdentityCannotBreakFailureCompletion() {
        String oversizedId = "x".repeat(513);
        var metadata = ChatResponseMetadata.builder().id(oversizedId).usage(new DefaultUsage(7, 3)).build();
        ChatResponse trailer = new ChatResponse(List.of(), metadata);
        ChatResponse terminal = new ChatResponse(List.of(
                        new Generation(AssistantMessage.builder().content("answer").build(),
                                ChatGenerationMetadata.builder().finishReason("stop").build())), metadata);
        IllegalStateException transportFailure = new IllegalStateException("connection closed");
        for (String scenario : List.of("transport", "incomplete", "invalid-stream", "invalid-blocking")) {
            ChatModel stub = new ChatModel() {
                @Override
                public ChatResponse call(Prompt prompt) {
                    return terminal;
                }

                @Override
                public Flux<ChatResponse> stream(Prompt prompt) {
                    Flux<ChatResponse> responses = switch (scenario) {
                        case "transport" -> Flux.concat(Flux.just(trailer), Flux.error(transportFailure));
                        case "incomplete" -> Flux.just(trailer);
                        default -> Flux.just(terminal);
                    };
                    return responses.publishOn(reactor.core.scheduler.Schedulers.parallel());
                }
            };
            var model = SpringAiModel
                .builder(stub)
                .invocationMode(
                        scenario.equals("invalid-blocking") ? SpringAiInvocationMode.BLOCKING : SpringAiInvocationMode.STREAMING)
                .executor(Runnable::run)
                .build();
            var result = model
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture();
            assertThatThrownBy(() -> result.get(1, TimeUnit.SECONDS)).satisfies(failure -> {
                assertThat(failure).as("scenario %s", scenario).isInstanceOf(
                        ExecutionException.class);
                assertThat(failure.getCause()).isInstanceOf(ModelExecutionException.class);
                ModelExecutionException cause = (ModelExecutionException) failure.getCause();
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                assertThat(cause.errorCode())
                    .isEqualTo(
                            switch (scenario) {
                                case "transport" -> "SPRING_AI_CALL_OUTCOME_UNKNOWN";
                                case "incomplete" -> "SPRING_AI_STREAM_OUTCOME_UNKNOWN";
                                default -> "SPRING_AI_INVALID_RESPONSE";
                            });
                assertThat(cause.providerResponseId()).isEmpty();
                assertThat(cause.usage()).isEqualTo(ModelUsage.tokens(7, 3));
                if (scenario.equals("transport")) {
                    assertThat(cause.getCause()).isSameAs(transportFailure);
                }
            });
        }
    }

    private static Usage malformedUsage() {
        return new Usage() {
            @Override
            public Integer getPromptTokens() {
                return -1;
            }

            @Override
            public Integer getCompletionTokens() {
                return 3;
            }

            @Override
            public Object getNativeUsage() {
                return null;
            }
        };
    }

    private static ChatResponse usageTrailer() {
        return new ChatResponse(List.of(), ChatResponseMetadata
            .builder()
            .id("A")
            .usage(new DefaultUsage(7, 3))
            .build());
    }

    private static void assertUnknown(ChatResponse first, ChatResponse second, String reason) {
        assertThatThrownBy(() -> stream(first, second)).satisfies(failure -> {
            assertThat(failure.getCause()).isInstanceOf(ModelExecutionException.class);
            ModelExecutionException cause = (ModelExecutionException) failure.getCause();
            assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
            assertThat(cause.errorCode()).isEqualTo("SPRING_AI_INVALID_RESPONSE");
            assertThat(cause.getCause()).hasMessageContaining(reason);
            assertThat(cause.getMessage())
                .isEqualTo("Spring AI returned an unusable streaming response: "
                        + cause.getCause().getClass().getSimpleName())
                .doesNotContain(reason);
            assertThat(cause.providerResponseId()).contains("A");
        });
    }

    private static ModelResponse stream(ChatResponse... responses) {
        return stream(Flux.just(responses), SpringAiFailureClassifier.conservative());
    }

    private static ModelResponse stream(Flux<ChatResponse> responses, SpringAiFailureClassifier classifier) {
        ChatModel stub = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("blocking call is not part of the stream contract");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return responses;
            }
        };
        return SpringAiModel
            .builder(stub)
            .invocationMode(SpringAiInvocationMode.STREAMING)
            .failureClassifier(classifier)
            .build()
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture()
            .join();
    }

    private static ChatResponse chunk(String id, String model, String finish, String arguments) {
        AssistantMessage output = AssistantMessage
            .builder()
            .content("")
            .toolCalls(
                    arguments == null ? List.of() : List.of(
                            new AssistantMessage.ToolCall("call1", "function", "refund", arguments)))
            .build();
        return new ChatResponse(List.of(
                        new Generation(output, ChatGenerationMetadata.builder().finishReason(finish).build())),
                ChatResponseMetadata.builder().id(id).model(model).build());
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "test")), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30), () -> false);
    }
}
