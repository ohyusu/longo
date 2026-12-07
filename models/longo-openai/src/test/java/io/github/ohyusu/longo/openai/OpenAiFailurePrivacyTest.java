package io.github.ohyusu.longo.openai;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

class OpenAiFailurePrivacyTest {
    private static final String PRIVATE_DETAIL =
            "Authorization: Bearer sk-provider-diagnostic-canary; private request body";

    @Test
    void sdkMessagesStayOutOfPublicDiagnosticsWhileTheOriginalCauseRemainsAvailable() {
        IllegalArgumentException original = new IllegalArgumentException(PRIVATE_DETAIL);

        List<RuntimeException> failures = List.of(
                OpenAiFailures.invalidRequest(original),
                OpenAiFailures.dispatched(new CompletionException(original), Instant.EPOCH),
                OpenAiFailures.invalidResponse(null, original));

        for (RuntimeException failure : failures) {
            assertThat(failure).isInstanceOf(ModelExecutionException.class);
            assertThat(failure.getCause()).isSameAs(original);
            assertThat(failure.getMessage()).contains("IllegalArgumentException")
                    .doesNotContain(PRIVATE_DETAIL, "Authorization", "sk-provider-diagnostic-canary", "private request");
        }
        assertThat(((ModelExecutionException) failures.get(0)).kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
        assertThat(((ModelExecutionException) failures.get(1)).kind()).isEqualTo(ModelFailureKind.UNKNOWN);
        assertThat(((ModelExecutionException) failures.get(2)).kind()).isEqualTo(ModelFailureKind.UNKNOWN);
    }

    @Test
    void cancellationDoesNotExposeTheCallerOrSdkMessage() {
        AgentCancellationException original = new AgentCancellationException(PRIVATE_DETAIL);

        ModelExecutionException failure = (ModelExecutionException) OpenAiFailures.dispatched(original, Instant.EPOCH);

        assertThat(failure.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
        assertThat(failure.errorCode()).isEqualTo("OPENAI_CANCELLED_OUTCOME_UNKNOWN");
        assertThat(failure.getCause()).isSameAs(original);
        assertThat(failure.getMessage()).doesNotContain(PRIVATE_DETAIL, "sk-provider-diagnostic-canary");
    }
}
