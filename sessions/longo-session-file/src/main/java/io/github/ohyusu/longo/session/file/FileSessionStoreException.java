package io.github.ohyusu.longo.session.file;

/**
 * Classified local session persistence failure.
 */
public final class FileSessionStoreException extends RuntimeException {
    /**
     * Stable machine-readable local persistence failure code.
     */
    private final String code;

    /**
     * @param code stable machine-readable persistence failure code
     * @param message human-readable diagnosis
     * @param cause underlying filesystem or codec failure
     */
    public FileSessionStoreException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /**
     * @param code stable machine-readable persistence failure code
     * @param message human-readable diagnosis
     */
    public FileSessionStoreException(String code, String message) {
        this(code, message, null);
    }

    /**
     * @return stable machine-readable persistence failure code
     */
    public String code() {
        return code;
    }
}
