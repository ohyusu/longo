package com.alibaba.compileflow.agent.session.file;

/** Classified local session persistence failure. */
public final class FileSessionStoreException extends RuntimeException {

    private final String code;

    public FileSessionStoreException(
            String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public FileSessionStoreException(String code, String message) {
        this(code, message, null);
    }

    public String code() {
        return code;
    }
}
