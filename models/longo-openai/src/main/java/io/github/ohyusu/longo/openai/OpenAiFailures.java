package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.responses.Response;
import java.time.Instant;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

final class OpenAiFailures {
    private OpenAiFailures() {
    }

    static ModelExecutionException invalidRequest(Throwable failure) {
        return new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "OPENAI_INVALID_REQUEST",
                "OpenAI request was rejected before dispatch: " + bounded(failure), failure, Optional.empty());
    }

    static RuntimeException dispatched(Throwable failure, Instant receivedAt) {
        Throwable cause = unwrap(failure);
        if (cause instanceof AgentCancellationException cancelled) {
            return new ModelExecutionException(ModelFailureKind.UNKNOWN, "OPENAI_CANCELLED_OUTCOME_UNKNOWN",
                    "OpenAI Provider call was cancelled after dispatch may " + "have started: " + bounded(cancelled),
                    cancelled, Optional.empty());
        }
        if (cause instanceof ModelExecutionException modelFailure) {
            return modelFailure;
        }
        if (cause instanceof OpenAIServiceException service) {
            int status = service.statusCode();
            ModelFailureKind kind = isDefinitelyRejected(status) ? ModelFailureKind.KNOWN_FAILURE : ModelFailureKind.UNKNOWN;
            Optional<Duration> retryAfter = OpenAiRetryAfter.minimumDelay(service.headers(), receivedAt);
            return new ModelExecutionException(kind, "OPENAI_HTTP_" + status,
                    "OpenAI Provider call failed with HTTP " + status, cause, Optional.empty(), retryAfter);
        }
        return new ModelExecutionException(ModelFailureKind.UNKNOWN, "OPENAI_DISPATCH_UNKNOWN",
                "OpenAI Provider call failed: " + bounded(cause), cause, Optional.empty());
    }

    static RuntimeException invalidResponse(Response response, Throwable failure) {
        if (failure instanceof ModelExecutionException modelFailure) {
            return modelFailure;
        }
        Optional<String> responseId = OpenAiResponseMapper
            .optionalResponseId(response)
            .filter(value -> value.length() <= 512);
        ModelUsage usage = ModelUsage.unreported();
        if (response != null) {
            try {
                usage = OpenAiResponseMapper.usage(response.usage());
            } catch (RuntimeException ignored) {
                // Malformed usage remains absent evidence without replacing the primary failure.
            }
        }
        return new ModelExecutionException(ModelFailureKind.UNKNOWN, "OPENAI_INVALID_RESPONSE",
                "OpenAI returned a response whose terminal semantics could " + "not be proven: " + bounded(failure),
                failure, responseId, Optional.empty(), usage);
    }

    static ModelExecutionException providerResponseFailure(Optional<String> responseId, ModelUsage usage) {
        // Provider error bodies can echo credentials or submitted content.
        return new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "OPENAI_RESPONSE_FAILED",
                "OpenAI rejected the model occurrence", null, responseId, Optional.empty(), usage);
    }

    private static boolean isDefinitelyRejected(int statusCode) {
        // An explicit HTTP response proves that this request occurrence was not
        // accepted for generation. In particular, 429 is replay-safe here: no
        // response identity or model output exists, and Product-owned retry
        // policy remains responsible for the bounded retry decision.
        return statusCode == 400 || statusCode == 401 || statusCode == 403 || statusCode == 404 || statusCode == 422
                || statusCode == 429;
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String bounded(Throwable failure) {
        // The cause is retained for explicit local debugging. Its message may contain
        // provider response bodies, request content or credentials and is not public diagnostic text.
        String type = failure == null ? "unknown failure" : failure.getClass().getSimpleName();
        return type.length() <= 1_536 ? type : type.substring(0, 1_536);
    }
}
