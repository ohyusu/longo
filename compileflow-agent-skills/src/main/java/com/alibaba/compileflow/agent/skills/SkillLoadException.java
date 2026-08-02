package com.alibaba.compileflow.agent.skills;

/** Stable validation failure while loading an Agent Skills package. */
public final class SkillLoadException extends RuntimeException {

    private final String code;

    public SkillLoadException(String code, String message) {
        this(code, message, null);
    }

    public SkillLoadException(
            String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
