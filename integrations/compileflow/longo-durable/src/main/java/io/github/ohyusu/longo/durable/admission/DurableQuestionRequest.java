package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Sanitized question body tied to one exact Run, Tool occurrence and frozen deadline.
 */
public record DurableQuestionRequest(RunId runId, TurnId turnId, ToolCallId toolCallId, String interactionId,
        String question, List<String> options, boolean allowFreeText, Instant deadline) {
    /**
     * Freezes the request body, exact options and deadline for one Tool occurrence.
     *
     * @param runId Agent Run owning the question
     * @param turnId model Turn containing the question Tool call
     * @param toolCallId exact Tool occurrence that requested the question
     * @param interactionId bounded identity of this interaction
     * @param question nonblank question text for Host presentation
     * @param options up to eight distinct, bounded, nonblank option values preserved exactly
     * @param allowFreeText whether answers outside the listed options are permitted
     * @param deadline frozen absolute Wait deadline
     * @throws IllegalArgumentException if text or options are invalid, or a closed-choice question has no options
     * @throws NullPointerException if a required value or option is null
     */
    public DurableQuestionRequest {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        interactionId = ApiValues.requireText(interactionId, "interactionId", 160);
        question = ApiValues.requireText(question, "question", 4_096);
        options = List.copyOf(Objects.requireNonNull(options, "options"));
        if (options.size() > 8 || new HashSet<>(options).size() != options.size() || !allowFreeText && options.isEmpty()
                || question.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Question options are invalid");
        }
        options.forEach(option -> {
            ApiValues.requireContent(option, "option", 256);
            if (option.trim().isEmpty()) {
                throw new IllegalArgumentException("option must not be blank");
            }
            if (option.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Question option contains a null character");
            }
        });
        deadline = Objects.requireNonNull(deadline, "deadline");
    }

    /**
     * Checks the exact option constraint; authentication and Wait identity or expiry checks belong
     * to the completion authority.
     *
     * @param answer bounded answer supplied for this question
     * @throws IllegalArgumentException if free text is disabled and the value is not an exact listed option
     * @throws NullPointerException if the answer is null
     */
    public void requireAnswer(DurableQuestionAnswer answer) {
        Objects.requireNonNull(answer, "answer");
        if (!allowFreeText && !options.contains(answer.value())) {
            throw new IllegalArgumentException("Answer must be one of the question's exact options");
        }
    }

    @Override
    public String toString() {
        return "DurableQuestionRequest[runId=" + runId + ", interactionId=" + interactionId + ", options="
                + options.size() + ", deadline=" + deadline + "]";
    }
}
