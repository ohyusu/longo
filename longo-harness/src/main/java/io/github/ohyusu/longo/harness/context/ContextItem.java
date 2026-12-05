package io.github.ohyusu.longo.harness.context;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable ephemeral context fact with provenance but no implied security policy.
 */
public final class ContextItem {
    private final String id;
    private final String content;
    private final Instant observedAt;
    private final Optional<Instant> expiresAt;
    private final Map<String, String> metadata;

    private ContextItem(Builder builder) {
        this.id = text(builder.id, "id", 256);
        this.content = text(builder.content, "content", 4_194_304);
        this.observedAt = Objects.requireNonNull(builder.observedAt, "observedAt");
        this.expiresAt = Optional.ofNullable(builder.expiresAt);
        if (expiresAt.isPresent() && !expiresAt.orElseThrow().isAfter(observedAt)) {
            throw new IllegalArgumentException("expiresAt must be after observedAt");
        }
        this.metadata = metadata(builder.metadata);
    }

    /**
     * Starts one context fact with its source-local identity, exact content and observation time.
     *
     * @param id source-local stable identity
     * @param content Context-authority content
     * @param observedAt observation time
     * @return builder for one context fact
     */
    public static Builder builder(String id, String content, Instant observedAt) {
        return new Builder(id, content, observedAt);
    }

    /**
     * {@return source-local stable identity}
     */
    public String id() {
        return id;
    }

    /**
     * {@return content projected with CONTEXT authority}
     */
    public String content() {
        return content;
    }

    /**
     * {@return observation time}
     */
    public Instant observedAt() {
        return observedAt;
    }

    /**
     * {@return optional expiry instant}
     */
    public Optional<Instant> expiresAt() {
        return expiresAt;
    }

    /**
     * {@return immutable provenance and non-authoritative hints}
     */
    public Map<String, String> metadata() {
        return metadata;
    }

    /**
     * Builder intentionally excludes trust/risk/persistence policy vocabulary.
     */
    public static final class Builder {
        private final String id;
        private final String content;
        private final Instant observedAt;
        private Instant expiresAt;
        private final Map<String, String> metadata = new LinkedHashMap<>();

        private Builder(String id, String content, Instant observedAt) {
            this.id = id;
            this.content = content;
            this.observedAt = observedAt;
        }

        /**
         * Sets the absolute expiry, which must follow the observation time when the item is built.
         *
         * @param value absolute expiry instant
         * @return this builder
         */
        public Builder expiresAt(Instant value) {
            this.expiresAt = value;
            return this;
        }

        /**
         * Adds or replaces one provenance entry without changing the content's authority.
         *
         * @param key bounded provenance key
         * @param value bounded provenance value
         * @return this builder
         */
        public Builder metadata(String key, String value) {
            metadata.put(key, value);
            return this;
        }

        /**
         * Adds the supplied provenance entries, replacing any values under the same keys.
         *
         * @param values bounded provenance values
         * @return this builder
         */
        public Builder metadata(Map<String, String> values) {
            metadata.putAll(Objects.requireNonNull(values, "values"));
            return this;
        }

        /**
         * Validates bounds and expiry and freezes the context fact and provenance map.
         *
         * @return immutable validated context item
         */
        public ContextItem build() {
            return new ContextItem(this);
        }
    }

    private static Map<String, String> metadata(Map<String, String> values) {
        Objects.requireNonNull(values, "metadata");
        if (values.size() > 128) {
            throw new IllegalArgumentException("metadata must not exceed 128 entries");
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>();
        values.forEach((key, value) -> copy.put(text(key, "metadata key", 256),
                boundedValue(value, "metadata value", 8_192)));
        return Map.copyOf(copy);
    }

    private static String boundedValue(String value, String name, int limit) {
        Objects.requireNonNull(value, name);
        if (value.length() > limit) {
            throw new IllegalArgumentException(name + " must be at most " + limit + " characters");
        }
        return value;
    }

    private static String text(String value, String name, int limit) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || value.length() > limit) {
            throw new IllegalArgumentException(name + " must be non-blank and at most " + limit + " characters");
        }
        return value;
    }
}
