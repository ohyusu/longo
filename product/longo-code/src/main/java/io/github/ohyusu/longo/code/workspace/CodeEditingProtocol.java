package io.github.ohyusu.longo.code.workspace;

/**
 * Provider-evidenced editing protocol exposed by one task workspace.
 *
 * <p>The Host must choose exactly one protocol before the Agent definition is
 * frozen. Unknown Provider capabilities fail down to bounded JSON tools; a
 * grammar tool is exposed only after the Provider binding positively declares
 * Lark custom-tool support.</p>
 */
public enum CodeEditingProtocol {
    /**
     * Flat exact-replacement editing plus the existing JSON lifecycle/atomic
     * patch fallback.
     */
    COMPATIBLE_JSON,
    /**
     * Canonical grammar-constrained free-form apply_patch.
     */
    LARK_APPLY_PATCH
}
