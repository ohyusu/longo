package io.github.ohyusu.longo.springai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

class SpringAiFailurePrivacyTest {
    private static final String PRIVATE_DETAIL =
            "Authorization: Bearer sk-provider-diagnostic-canary; private request body";

    @Test
    void defaultClassifierDoesNotCopyProviderTextIntoPublicDiagnostics() {
        IllegalStateException original = new IllegalStateException(PRIVATE_DETAIL);

        ModelExecutionException failure =
                SpringAiFailureClassifier.conservative().classify(new CompletionException(original));

        assertPrivateFailure(failure, "SPRING_AI_CALL_OUTCOME_UNKNOWN", ModelFailureKind.UNKNOWN, original);
    }

    @Test
    void mappingFailureDoesNotExposePrivateInputAndNeverDispatches() {
        TestModel provider = new TestModel();
        IllegalArgumentException original = new IllegalArgumentException(PRIVATE_DETAIL);
        SpringAiModel model = SpringAiModel.builder(provider).optionsFactory((request, tools) -> {
            throw original;
        }).build();

        ModelExecutionException failure = generateFailure(model);

        assertPrivateFailure(failure, "SPRING_AI_INVALID_REQUEST", ModelFailureKind.KNOWN_FAILURE, original);
        assertThat(provider.calls).hasValue(0);
    }

    @Test
    void executorRejectionDoesNotExposePrivateContextAndNeverDispatches() {
        TestModel provider = new TestModel();
        RejectedExecutionException original = new RejectedExecutionException(PRIVATE_DETAIL);
        SpringAiModel model = SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.BLOCKING)
                .executor(command -> { throw original; })
                .build();

        ModelExecutionException failure = generateFailure(model);

        assertPrivateFailure(failure, "SPRING_AI_DISPATCH_REJECTED", ModelFailureKind.KNOWN_FAILURE, original);
        assertThat(provider.calls).hasValue(0);
    }

    @Test
    void classifierFailureDoesNotExposeEitherFailureMessage() {
        TestModel provider = new TestModel();
        IllegalArgumentException original = new IllegalArgumentException(PRIVATE_DETAIL);
        SpringAiModel model = SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.BLOCKING)
                .executor(Runnable::run)
                .failureClassifier(failure -> { throw original; })
                .build();

        ModelExecutionException failure = generateFailure(model);

        assertPrivateFailure(failure, "SPRING_AI_FAILURE_CLASSIFIER_FAILED", ModelFailureKind.UNKNOWN, original);
        assertThat(provider.calls).hasValue(1);
        assertThat(original.getSuppressed()).singleElement().isSameAs(provider.failure);
    }

    private static ModelExecutionException generateFailure(SpringAiModel model) {
        ModelRequest request = new ModelRequest(
                List.of(AgentMessage.user(MessageId.of("privacy-user"), "reply")), List.of(), Map.of());
        ModelCallContext context = new ModelCallContext(RunId.of("privacy-run"), TurnId.of("privacy-turn"),
                Instant.now().plusSeconds(10), () -> false);
        CompletionException failure = assertThrows(CompletionException.class,
                () -> model.generate(request, context, ignored -> {}).toCompletableFuture().join());
        assertThat(failure.getCause()).isInstanceOf(ModelExecutionException.class);
        return (ModelExecutionException) failure.getCause();
    }

    private static void assertPrivateFailure(ModelExecutionException failure, String code, ModelFailureKind kind,
            Throwable original) {
        assertThat(failure.errorCode()).isEqualTo(code);
        assertThat(failure.kind()).isEqualTo(kind);
        assertThat(failure.getCause()).isSameAs(original);
        assertThat(failure.getMessage()).doesNotContain(PRIVATE_DETAIL, "Authorization",
                "sk-provider-diagnostic-canary", "private request");
    }

    private static final class TestModel implements ChatModel {
        private final AtomicInteger calls = new AtomicInteger();
        private final IllegalStateException failure = new IllegalStateException(PRIVATE_DETAIL);

        @Override
        public ChatResponse call(Prompt prompt) {
            calls.incrementAndGet();
            throw failure;
        }

        @Override
        public ChatOptions getOptions() {
            return ChatOptions.builder().model("privacy-test").build();
        }
    }
}
