package com.alibaba.compileflow.agent.springai;

import com.alibaba.compileflow.agent.api.model.ModelExecutionException;
import com.alibaba.compileflow.agent.api.model.ModelFailureKind;

/** Classifies provider failures without inventing retry safety. */
@FunctionalInterface
public interface SpringAiFailureClassifier {

    ModelExecutionException classify(Throwable failure);

    static SpringAiFailureClassifier conservative() {
        return failure -> {
            Throwable cause = unwrap(failure);
            if (cause instanceof ModelExecutionException known) {
                return known;
            }
            return new ModelExecutionException(
                    ModelFailureKind.UNKNOWN,
                    "SPRING_AI_CALL_OUTCOME_UNKNOWN",
                    "Spring AI call failed after dispatch; provider outcome is unknown: "
                            + safeMessage(cause),
                    cause,
                    java.util.Optional.empty());
        };
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.length() <= 1_536
                ? message
                : message.substring(0, 1_536);
    }
}
