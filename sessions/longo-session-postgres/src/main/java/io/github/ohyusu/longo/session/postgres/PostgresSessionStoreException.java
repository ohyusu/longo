package io.github.ohyusu.longo.session.postgres;

import java.util.Objects;

/**
 * Classified PostgreSQL session persistence failure.
 */
public final class PostgresSessionStoreException extends RuntimeException {
    /**
     * Stable machine-readable PostgreSQL failure code.
     */
    private final String code;

    /**
     * @param code stable machine-readable persistence failure code
     * @param message human-readable diagnosis
     * @param cause underlying JDBC or codec failure
     */
    public PostgresSessionStoreException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    /**
     * @param code stable machine-readable persistence failure code
     * @param message human-readable diagnosis
     */
    public PostgresSessionStoreException(String code, String message) {
        this(code, message, null);
    }

    /**
     * @return stable machine-readable persistence failure code
     */
    public String code() {
        return code;
    }
}
