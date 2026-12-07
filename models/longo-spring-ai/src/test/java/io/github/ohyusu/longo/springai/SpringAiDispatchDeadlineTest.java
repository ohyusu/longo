package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Flux;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class SpringAiDispatchDeadlineTest {
    private static final Instant START = Instant.parse("2026-11-17T00:00:00Z");

    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void queuedCallMustStillBeBeforeItsDeadline(SpringAiInvocationMode mode) {
        MutableClock clock = new MutableClock(START);
        AtomicReference<Runnable> queued = new AtomicReference<>();
        CountingProvider provider = new CountingProvider();
        SpringAiModel model = queuedModel(provider, queued, clock, mode);
        var result = model.generate(request(), context(START.plusSeconds(10)), ignored -> {}).toCompletableFuture();

        clock.set(START.plusSeconds(10));
        queued.get().run();

        assertThatThrownBy(result::join).hasCauseInstanceOf(AgentCancellationException.class);
        assertThat(provider.calls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(SpringAiInvocationMode.class)
    void resourceReferenceMustStillBeActiveWhenQueuedCallStarts(SpringAiInvocationMode mode) {
        MutableClock clock = new MutableClock(START);
        AtomicReference<Runnable> queued = new AtomicReference<>();
        CountingProvider provider = new CountingProvider();
        SpringAiModel model = queuedModel(provider, queued, clock, mode);
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(
                URI.create("https://assets.example.test/input.png"), "image/png",
                Optional.of(START.plusSeconds(10)), Optional.empty());
        ModelRequest request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"),
                List.of(MessageContent.text("Inspect"), MessageContent.resource(reference)))), List.of(), Map.of());
        var result = model.generate(request, context(START.plusSeconds(60)), ignored -> {}).toCompletableFuture();

        clock.set(START.plusSeconds(10));
        queued.get().run();

        assertThatThrownBy(result::join).hasCauseInstanceOf(ModelExecutionException.class)
                .hasRootCauseMessage("Spring AI resource reference expired before request dispatch")
                .satisfies(failure -> assertThat(((ModelExecutionException) failure.getCause()).kind())
                        .isEqualTo(ModelFailureKind.KNOWN_FAILURE));
        assertThat(provider.calls).hasValue(0);
    }

    @Test
    void stillAdmittedCallUsesPreparedOptionsOnce() {
        MutableClock clock = new MutableClock(START);
        AtomicReference<Runnable> queued = new AtomicReference<>();
        AtomicInteger preparations = new AtomicInteger();
        CountingProvider provider = new CountingProvider();
        SpringAiModel model = new SpringAiModel(SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.BLOCKING).executor(queued::set)
                .optionsFactory((request, tools) -> {
                    preparations.incrementAndGet();
                    return new DefaultSpringAiChatOptionsFactory().create(request, tools);
                }), clock);
        var result = model.generate(request(), context(START.plusSeconds(10)), ignored -> {}).toCompletableFuture();

        clock.set(START.plusSeconds(9));
        queued.get().run();

        assertThat(result.join().status()).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(preparations).hasValue(1);
        assertThat(provider.calls).hasValue(1);
    }

    @Test
    void returnedProviderFactIsNotOverwrittenByLaterDeadlineOrCancellation() {
        MutableClock clock = new MutableClock(START);
        AtomicBoolean cancelled = new AtomicBoolean();
        CountingProvider provider = new CountingProvider();
        provider.onCall = () -> {
            clock.set(START.plusSeconds(20));
            cancelled.set(true);
        };
        SpringAiModel model = new SpringAiModel(SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.BLOCKING).executor(Runnable::run), clock);
        ModelCallContext context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"),
                START.plusSeconds(10), cancelled::get);

        assertThat(model.generate(request(), context, ignored -> {}).toCompletableFuture().join().status())
                .isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(provider.calls).hasValue(1);
    }

    private static SpringAiModel queuedModel(CountingProvider provider, AtomicReference<Runnable> queued,
            MutableClock clock, SpringAiInvocationMode mode) {
        return new SpringAiModel(SpringAiModel.builder(provider)
                .invocationMode(mode).executor(queued::set), clock);
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "test")), List.of(), Map.of());
    }

    private static ModelCallContext context(Instant deadline) {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), deadline, () -> false);
    }

    private static final class CountingProvider implements ChatModel {
        private final AtomicInteger calls = new AtomicInteger();
        private Runnable onCall = () -> {};

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just(call(prompt));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            calls.incrementAndGet();
            onCall.run();
            return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("answer").build(),
                    ChatGenerationMetadata.builder().finishReason("stop").build())),
                    ChatResponseMetadata.builder().id("response").model("test-model")
                            .usage(new DefaultUsage(1, 1)).build());
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void set(Instant value) {
            now = value;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) {
                throw new IllegalArgumentException("Only UTC is used by this test clock");
            }
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
