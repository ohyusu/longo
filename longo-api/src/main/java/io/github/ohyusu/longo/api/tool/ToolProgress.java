package io.github.ohyusu.longo.api.tool;

import java.util.Map;
import java.util.Objects;

/**
 * Bounded-by-host observational progress reported while a Tool is executing.
 *
 * <p>Progress is never an execution, effect, or settlement fact. A host may
 * coalesce or discard it; the final {@link ToolResult} remains authoritative.
 *
 * @param kind stable Tool-defined progress kind
 * @param attributes presentation-neutral progress facts
 */
public record ToolProgress(String kind, Map<String, String> attributes) {
    /**
     * Validates the non-blank progress kind and copies its attributes.
     *
     * @param kind stable Tool-defined progress kind
     * @param attributes presentation-neutral progress facts, copied into an immutable map
     */
    public ToolProgress {
        kind = Objects.requireNonNull(kind, "kind");
        if (kind.isBlank()) {
            throw new IllegalArgumentException("kind must not be blank");
        }
        attributes = Map.copyOf(Objects.requireNonNull(attributes, "attributes"));
    }
}
