package io.github.ohyusu.longo.governance.manifest;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Stable manifest verification problem.
 */
public record ManifestProblem(String code, String message) {
    /**
     * @param code stable machine-readable verification code
     * @param message bounded human-readable diagnosis
     */
    public ManifestProblem {
        code = ApiValues.requireText(code, "code", 128);
        message = ApiValues.requireText(message, "message", 2_048);
    }
}
