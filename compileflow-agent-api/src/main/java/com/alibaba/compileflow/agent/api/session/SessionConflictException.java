package com.alibaba.compileflow.agent.api.session;

/** Raised when an append races with another writer of the same session. */
public final class SessionConflictException extends RuntimeException {

    public SessionConflictException(String message) {
        super(message);
    }
}
