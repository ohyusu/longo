package io.github.ohyusu.longo.core.interpreter;

import java.util.Objects;

final class ToolFatalFailure extends RuntimeException {
    private final Error error;

    ToolFatalFailure(Error error) {
        super("Tool handler terminated with a fatal error", error);
        this.error = Objects.requireNonNull(error);
    }

    Error error() {
        return error;
    }
}
