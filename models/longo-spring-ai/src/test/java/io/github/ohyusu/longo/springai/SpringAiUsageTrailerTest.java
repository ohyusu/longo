package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpringAiUsageTrailerTest {
    @Test
    void usageOnlyTrailerPreservesTextAndTerminalReasonWithoutDoubleCounting() {
        var accumulator = accumulator();
        accumulator.accept(text("answer", "stop"));
        accumulator.accept(usage());
        accumulator.accept(usage());
        var result = accumulator.finish();
        assertThat(result.message().requireTextOnly()).isEqualTo("answer");
        assertThat(result.usage().inputTokens()).isEqualTo(100);
        assertThat(result.usage().outputTokens()).isEqualTo(10);
        assertThat(result.metadata()).containsEntry("spring-ai.cache_read_input_tokens", "40");
    }

    @Test
    void usageCannotReplaceMissingTerminalEvidence() {
        var accumulator = accumulator();
        accumulator.accept(text("partial", ""));
        accumulator.accept(usage());
        assertThatThrownBy(accumulator::finish).isInstanceOf(SpringAiStreamAccumulator.Incomplete.class);
    }

    @Test
    void usageAloneDoesNotMakeAnAnswer() {
        var accumulator = accumulator();
        accumulator.accept(usage());
        assertThatThrownBy(accumulator::finish).isInstanceOf(SpringAiStreamAccumulator.Incomplete.class);
    }

    @Test
    void missingGenerationWithoutUsageRemainsInvalid() {
        assertThatThrownBy(() -> accumulator().accept(new ChatResponse(List.of())))
            .isInstanceOf(SpringAiStreamAccumulator.Failure.class);
    }

    private static SpringAiStreamAccumulator accumulator() {
        return new SpringAiStreamAccumulator(new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant
            .now()
            .plusSeconds(10), () -> false), ignored -> {});
    }

    @Test
    void ambiguousZeroTrailerDoesNotInventZeroOrEraseReportedTotals() {
        var empty = new ChatResponse(List.of(), ChatResponseMetadata.builder().usage(new DefaultUsage(0, 0)).build());
        var unreported = accumulator();
        unreported.accept(text("answer", "stop"));
        unreported.accept(empty);
        assertThat(unreported.finish().usage().inputTokensReported()).isFalse();
        var reported = accumulator();
        reported.accept(text("answer", "stop"));
        reported.accept(usage());
        reported.accept(empty);
        assertThat(reported.finish().usage().inputTokens()).isEqualTo(100);
    }

    private static ChatResponse text(String value, String finish) {
        return new ChatResponse(List.of(
                new Generation(AssistantMessage.builder().content(value).build(),
                        ChatGenerationMetadata.builder().finishReason(finish).build())));
    }

    private static ChatResponse usage() {
        return new ChatResponse(List.of(),
                ChatResponseMetadata.builder().usage(new DefaultUsage(100, 10, 110, Map.of(), 40L, null)).build());
    }
}
