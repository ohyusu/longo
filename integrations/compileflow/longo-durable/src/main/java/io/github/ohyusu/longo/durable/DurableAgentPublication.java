package io.github.ohyusu.longo.durable;

/** The fixed accepted-fact publication contract selected by one Agent Host. */
public enum DurableAgentPublication {
    /** This Host's consumer does not publish accepted-prefix facts. */
    NONE,
    /** Extract accepted Agent prefixes from this Host's immutable evidence for native Turn commit. */
    ACCEPTED_PREFIX
}
