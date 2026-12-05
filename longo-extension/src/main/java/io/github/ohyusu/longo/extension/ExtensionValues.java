package io.github.ohyusu.longo.extension;

import java.util.Objects;

final class ExtensionValues {
    private ExtensionValues() {
    }

    static String requireId(String value, String name) {
        String text = requireText(value, name, 96);
        if (!text.matches("[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?")) {
            throw new IllegalArgumentException(name + " must be a stable alphanumeric namespace");
        }
        return text;
    }

    static String requireText(String value, String name, int maximum) {
        String text = Objects.requireNonNull(value, name);
        if (text.isBlank() || text.length() > maximum) {
            throw new IllegalArgumentException(name + " must be non-blank and at most " + maximum + " characters");
        }
        return text;
    }

    static String requireEntrypointKind(String value) {
        String kind = requireText(value, "entrypoint kind", 96);
        if (!kind.matches("[A-Za-z][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("entrypoint kind must be a stable named face");
        }
        return kind;
    }

    static String requireSha256(String value, String name) {
        String text = Objects.requireNonNull(value, name);
        if (!text.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a lowercase SHA-256 value");
        }
        return text;
    }
}
