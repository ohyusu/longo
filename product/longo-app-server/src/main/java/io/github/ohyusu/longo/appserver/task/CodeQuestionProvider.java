package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Product-private bridge for one exact model-requested user question.
 *
 * <p>This is not an approval provider and grants no Tool or workspace authority.
 * Implementations bind a human answer to the exact pending interaction identity;
 * ordinary Composer input must not settle it.</p>
 */
public interface CodeQuestionProvider {
    /**
     * Whether this exact Product surface can publish and settle questions.
     *
     * <p>The Product Host uses this to keep {@code ask_user} out of the model
     * tool surface when the client did not negotiate question interactions.</p>
     */
    default boolean available() {
        return true;
    }

    /**
     * Waits for one exact answer or fails with a known interaction failure.
     *
     * @param request bounded question facts owned by the Product Tool
     * @return exact human answer
     */
    CompletionStage<Answer> ask(Request request);

    /**
     * @return a fail-closed provider for hosts without question negotiation
     */
    static CodeQuestionProvider unavailable() {
        return new CodeQuestionProvider() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public CompletionStage<Answer> ask(Request request) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Question interactions are unavailable"));
            }
        };
    }

    /**
     * Exact pending interaction offered to the Product surface.
     */
    record Request(String interactionId, RunId runId, TurnId turnId, ToolCallId toolCallId, String question,
            List<String> options, boolean allowFreeText, Instant expiresAt) {
        public Request {
            interactionId = requireText(interactionId, "interactionId", 160);
            runId = Objects.requireNonNull(runId, "runId");
            turnId = Objects.requireNonNull(turnId, "turnId");
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            question = requireText(question, "question", 4_096);
            options = List.copyOf(Objects.requireNonNull(options, "options"));
            if (options.size() > 8) {
                throw new IllegalArgumentException("A question can offer at most 8 options");
            }
            for (String option : options) {
                requireText(option, "option", 256);
            }
            if (!allowFreeText && options.isEmpty()) {
                throw new IllegalArgumentException("A question without free text requires an option");
            }
            expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    /**
     * Exact answer accepted by the Product Host.
     */
    record Answer(String value, Instant answeredAt) {
        public Answer {
            value = requireText(value, "answer", 4_096);
            answeredAt = Objects.requireNonNull(answeredAt, "answeredAt");
        }
    }

    private static String requireText(String value, String name, int maximum) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || value.length() > maximum || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(name + " must be non-blank and at most " + maximum + " characters");
        }
        return value;
    }
}
