package io.github.ohyusu.longo.websearch;

/**
 * Exact source-content guarantee made by one search backend.
 */
public enum WebSourceContentMode {
    /**
     * Search responses never contain source content.
     */
    NONE,
    /**
     * Individual sources may contain content, but absence is valid.
     */
    PARTIAL,
    /**
     * Every returned source contains bounded content.
     */
    COMPLETE;
    /**
     * @return whether at least some responses may contain source content
     */
    public boolean mayIncludeContent() {
        return this != NONE;
    }

    /**
     * @return whether every returned source must contain source content
     */
    public boolean requiresContent() {
        return this == COMPLETE;
    }
}
