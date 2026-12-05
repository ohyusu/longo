package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAiMessageIdentityTest {
    @Test
    void missingProviderIdsPreserveBlockingOccurrence() {
        assertOccurrenceIdentities(SpringAiInvocationMode.BLOCKING, null);
    }

    @Test
    void missingProviderIdsPreserveStreamingOccurrence() {
        assertOccurrenceIdentities(SpringAiInvocationMode.STREAMING, null);
    }

    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void repeatedProviderIdsPreserveSeparateTurns(SpringAiInvocationMode mode) {
        assertOccurrenceIdentities(mode, "chatcmpl-566");
    }

    private static void assertOccurrenceIdentities(SpringAiInvocationMode mode, String providerId) {
        var metadata = ChatResponseMetadata.builder().model("test-model");
        if (providerId != null) {
            metadata.id(providerId);
        }
        ChatResponse response = new ChatResponse(List.of(new Generation(
                AssistantMessage.builder().content("answer").build(),
                ChatGenerationMetadata.builder().finishReason("stop").build())), metadata.build());
        ChatModel provider = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return response;
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.just(response);
            }
        };
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(mode).executor(Runnable::run).build();
        ModelRequest request = new ModelRequest(
                List.of(AgentMessage.user(MessageId.of("input"), "test")), List.of(), Map.of());
        List<ModelCallContext> contexts = List.of(
                context("run-one", "same-turn"), context("run-one", "next-turn"), context("run-two", "same-turn"),
                context("a\0b", "c"), context("a", "b\0c"),
                context("run-\uD800", "unicode-turn"), context("run-\uD801", "unicode-turn"),
                context("run-?", "unicode-turn"));
        Set<MessageId> identities = new HashSet<>();
        for (ModelCallContext context : contexts) {
            ModelResponse first = model.generate(request, context, ignored -> {}).toCompletableFuture().join();
            ModelResponse repeated = model.generate(request, context, ignored -> {}).toCompletableFuture().join();
            assertThat(first.providerResponseId()).isEqualTo(Optional.ofNullable(providerId));
            assertThat(repeated.providerResponseId()).isEqualTo(first.providerResponseId());
            assertThat(first.message().id()).isEqualTo(repeated.message().id());
            assertThat(first.message().content()).isEqualTo(repeated.message().content());
            assertThat(identities.add(first.message().id()))
                    .as("distinct complete invocation identities in %s", mode).isTrue();
        }
    }

    private static ModelCallContext context(String run, String turn) {
        return new ModelCallContext(RunId.of(run), TurnId.of(turn), Instant.now().plusSeconds(30), () -> false);
    }
}
