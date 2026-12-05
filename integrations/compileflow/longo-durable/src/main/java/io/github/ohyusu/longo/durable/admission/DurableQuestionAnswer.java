package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Map;

/**
 * Authenticated bounded user answer; completion authority is the exact Wait token.
 */
public record DurableQuestionAnswer(String value, String actor) {
    /**
     * Validates bounded answer content while preserving its exact option value.
     * The Host supplies the authenticated actor; this value object does not grant Wait completion authority.
     *
     * @param value nonblank answer content, at most 4,096 UTF-16 code units, without null characters
     * @param actor authenticated Host actor identity; its trimmed value must be nonblank, bounded to
     *         256 UTF-16 code units and contain no null characters
     * @throws IllegalArgumentException if either value violates its text constraints
     * @throws NullPointerException if either value is null
     */
    public DurableQuestionAnswer {
        value = ApiValues.requireContent(value, "answer", 4_096);
        if (value.trim().isEmpty()) {
            throw new IllegalArgumentException("answer must not be blank");
        }
        actor = ApiValues.requireText(actor, "actor", 256);
        if (value.indexOf('\0') >= 0 || actor.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Question answer contains a null character");
        }
    }

    /**
     * Encodes every payload field declared by the separately identified Wait's output mappings.
     *
     * @return immutable {@code questionAnswer} and {@code questionActor} Process variables, without a Wait token
     */
    public Map<String, Object> processVariables() {
        return Map.of("questionAnswer", value, "questionActor", actor);
    }

    @Override
    public String toString() {
        return "DurableQuestionAnswer[valueChars=" + value.length() + ", actorChars=" + actor.length() + "]";
    }
}
