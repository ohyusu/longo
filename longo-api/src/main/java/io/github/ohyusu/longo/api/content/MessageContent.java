package io.github.ohyusu.longo.api.content;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;

/**
 * Ordered Provider-visible message content.
 *
 * <p>Tool correlation, Tool-result facts and Provider continuation state are
 * deliberately not content variants. Their authority remains structural on
 * the enclosing message.</p>
 */
public sealed interface MessageContent permits MessageContent.Text, MessageContent.Resource {
    /**
     * Creates one text part; empty text remains distinct from absent content.
     *
     * @param value exact text
     * @return text part
     */
    static Text text(String value) {
        return new Text(value);
    }

    /**
     * Creates one resource part.
     *
     * @param descriptor exact resource descriptor
     * @return resource part
     */
    static Resource resource(ResourceDescriptor descriptor) {
        return new Resource(descriptor);
    }

    /**
     * Exact text part.
     *
     * @param value text value, possibly empty
     */
    record Text(String value) implements MessageContent {
        /**
         * Applies the same bounded carrier limit as historical message text.
         *
         * @param value text value, possibly empty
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
     * Explicit resource part.
     *
     * @param descriptor identity/data without resolution authority
     */
    record Resource(ResourceDescriptor descriptor) implements MessageContent {
        /**
         * Rejects missing descriptors.
         *
         * @param descriptor identity/data without resolution authority
         */
        public Resource {
            Objects.requireNonNull(descriptor, "descriptor");
        }
    }
}
