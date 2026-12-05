package io.github.ohyusu.longo.springai;

import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;

/**
 * Classifies provider failures without inventing retry safety.
 */
@FunctionalInterface
public interface SpringAiFailureClassifier {
    /**
     * @param failure provider SDK or transport failure after dispatch
     * @return explicit retry-safety classification and bounded diagnostics
     */
    ModelExecutionException classify(Throwable failure);

    /**
     * @return a classifier preserving unrecognized post-dispatch failures as UNKNOWN
     */
    static SpringAiFailureClassifier conservative() {
        return failure -> {
            Throwable cause = unwrap(failure);
            if (cause instanceof ModelExecutionException known) {
                return known;
            }
            return new ModelExecutionException(ModelFailureKind.UNKNOWN, "SPRING_AI_CALL_OUTCOME_UNKNOWN",
                    "Spring AI call failed after dispatch; provider outcome is unknown: " + safeMessage(cause), cause,
                    Optional.empty());
        };
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException
                || current instanceof ExecutionException) && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static String safeMessage(Throwable failure) {
        // SDK messages may contain response bodies or request credentials. Keep the
        // original cause locally, but publish only its exception type.
        String type = failure.getClass().getSimpleName();
        return type.length() <= 1_536 ? type : type.substring(0, 1_536);
    }
}
