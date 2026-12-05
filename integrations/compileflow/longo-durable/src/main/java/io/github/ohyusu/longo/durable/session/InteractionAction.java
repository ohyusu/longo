package io.github.ohyusu.longo.durable.session;

/**
 * Target-scoped trusted approval authority; it never grants Session ownership.
 * @hidden
 */
public enum InteractionAction {
    READ,
    RESPOND,
    READ_RESPONSE,
    DELIVER_RESPONSE
}
