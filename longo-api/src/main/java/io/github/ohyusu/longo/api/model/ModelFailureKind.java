package io.github.ohyusu.longo.api.model;

/**
 * Known outcome classification communicated by a model adapter.
 */
public enum ModelFailureKind {
    /**
     * The provider proved a non-success outcome.
     */
    KNOWN_FAILURE,
    /**
     * Provider acceptance, response, or billing cannot be proven.
     */
    UNKNOWN
}
