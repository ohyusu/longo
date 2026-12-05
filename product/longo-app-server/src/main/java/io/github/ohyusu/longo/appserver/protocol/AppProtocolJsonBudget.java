package io.github.ohyusu.longo.appserver.protocol;

/**
 * Bounded accounting shared by App Protocol structured JSON values.
 */
final class AppProtocolJsonBudget {
    private int nodes;
    private int characters;

    void node() {
        if (++nodes > 8_192) {
            throw new IllegalArgumentException("JSON payload contains too many nodes");
        }
    }

    void add(int value) {
        characters = Math.addExact(characters, value);
        if (characters > 524_288) {
            throw new IllegalArgumentException("JSON payload contains too many characters");
        }
    }
}
