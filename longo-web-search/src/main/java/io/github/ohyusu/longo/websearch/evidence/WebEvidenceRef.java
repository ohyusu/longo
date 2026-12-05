package io.github.ohyusu.longo.websearch.evidence;

import java.util.Objects;

/**
 * Opaque run-scoped reference to one retained search-source observation.
 *
 * @param value reference value safe for model-visible Tool results
 */
public record WebEvidenceRef(String value) {
    /**
     * Validates the version-one reference grammar.
     *
     * @param value reference value safe for model-visible Tool results
     */
    public WebEvidenceRef {
        Objects.requireNonNull(value, "value");
        if (!value.matches("web_[0-9a-f]{64}")) {
            throw new IllegalArgumentException("value must match web_<lowercase-sha256>");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
