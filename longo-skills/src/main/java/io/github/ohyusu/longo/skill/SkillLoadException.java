package io.github.ohyusu.longo.skill;

/**
 * Stable validation failure while loading an Agent Skills package.
 */
public final class SkillLoadException extends RuntimeException {
    /**
     * Stable machine-readable loader failure code.
     */
    private final String code;

    /**
     * @param code stable machine-readable loader failure code
     * @param message human-readable diagnosis
     */
    public SkillLoadException(String code, String message) {
        this(code, message, null);
    }

    /**
     * @param code stable machine-readable loader failure code
     * @param message human-readable diagnosis
     * @param cause underlying I/O or parser failure
     */
    public SkillLoadException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /**
     * @return stable machine-readable loader failure code
     */
    public String code() {
        return code;
    }
}
