package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Narrow authority-owned content emitted by one Tool handler attempt.
 *
 * <p>Execution outcome, result admission and loop disposition are deliberately
 * not payload variants. Structured JSON remains beside ordered presentation
 * parts because protocols such as MCP expose both at once.</p>
 */
public final class ToolResultPayload {
    private static final int MAX_PARTS = 256;
    private final List<Part> parts;
    private final Optional<String> structuredJson;

    private ToolResultPayload(List<Part> parts, Optional<String> structuredJson) {
        Objects.requireNonNull(parts, "parts");
        if (parts.size() > MAX_PARTS) {
            throw new IllegalArgumentException("Tool result payload must contain at most 256 parts");
        }
        this.parts = List.copyOf(parts);
        if (this.parts.size() > MAX_PARTS) {
            throw new IllegalArgumentException("Tool result payload must contain at most 256 parts");
        }
        this.structuredJson = Objects
            .requireNonNull(structuredJson, "structuredJson")
            .map(value -> {
                ApiValues.requireContent(value, "structuredJson", 4_194_304);
                if (value.trim().isEmpty()) {
                    throw new IllegalArgumentException("structuredJson must not be blank");
                }
                return value;
            });
        if (this.parts.isEmpty() && this.structuredJson.isEmpty()) {
            throw new IllegalArgumentException("Tool result payload must contain a part or structured JSON");
        }
    }

    /**
     * Creates a payload with ordered presentation parts and optional structured JSON.
     *
     * @param parts ordered narrow Tool-result content
     * @param structuredJson optional exact structured result
     * @return immutable payload
     */
    public static ToolResultPayload of(List<Part> parts, Optional<String> structuredJson) {
        return new ToolResultPayload(parts, structuredJson);
    }

    /**
     * Creates a text-only payload.
     *
     * @param text exact human-readable content
     * @return text payload
     */
    public static ToolResultPayload text(String text) {
        return of(List.of(new Text(text)), Optional.empty());
    }

    /**
     * Creates a payload retaining human-readable text and structured JSON.
     *
     * @param text exact human-readable content
     * @param structuredJson exact structured JSON
     * @return combined payload
     */
    public static ToolResultPayload structured(String text, String structuredJson) {
        return of(List.of(new Text(text)), Optional.of(structuredJson));
    }

    /**
     * {@return immutable ordered presentation parts}
     */
    public List<Part> parts() {
        return parts;
    }

    /**
     * {@return optional exact structured JSON beside presentation parts}
     */
    public Optional<String> structuredJson() {
        return structuredJson;
    }

    /**
     * Returns the exact text projection only when every part is text.
     *
     * @return concatenated ordered text parts without inserted separators
     * @throws IllegalStateException when a resource part would be lost
     */
    public String requireTextOnly() {
        StringBuilder text = new StringBuilder();
        for (Part part : parts) {
            if (!(part instanceof Text value)) {
                throw new IllegalStateException("Tool result payload contains non-text content");
            }
            text.append(value.value());
        }
        return text.toString();
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ToolResultPayload that && parts.equals(that.parts)
                && structuredJson.equals(that.structuredJson);
    }

    @Override
    public int hashCode() {
        return Objects.hash(parts, structuredJson);
    }

    @Override
    public String toString() {
        return "ToolResultPayload[parts=" + parts.size() + ", structured=" + structuredJson.isPresent() + ']';
    }

    /**
     * Closed Tool-result presentation algebra.
     */
    public sealed interface Part permits Text, Resource {
    }

    /**
     * Tool-owned text content.
     *
     * @param value exact text, possibly empty
     */
    public record Text(String value) implements Part {
        /**
         * Validates bounded content.
         *
         * @param value exact text, possibly empty
         */
        public Text {
            value = ApiValues.requireContent(value, "value", 4_194_304);
        }

        @Override
        public final String toString() {
            return "Text[characters=" + value.length() + "]";
        }
    }

    /**
     * Tool-owned resource content. Provider-owned identities are rejected
     * because a Tool result cannot grant another Provider's private authority.
     *
     * @param descriptor exact embedded bytes or external locator
     */
    public record Resource(ResourceDescriptor descriptor) implements Part {
        /**
         * Validates narrow Tool-result resource authority.
         *
         * @param descriptor exact embedded bytes or external locator
         */
        public Resource {
            Objects.requireNonNull(descriptor, "descriptor");
            if (descriptor instanceof ResourceDescriptor.ProviderOwned) {
                throw new IllegalArgumentException("Tool results cannot grant Provider-owned resource authority");
            }
        }
    }
}
