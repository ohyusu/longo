package io.github.ohyusu.longo.harness.session;

import java.util.Objects;

/**
 * Immutable observation of application knowledge at one Session revision.
 *
 * @param status observed application knowledge
 * @param code non-blank diagnostic code describing the observation
 * @param updatedRevision positive Session revision at which the observation was recorded
 */
public record ControlDisposition(ControlApplicationStatus status, String code, long updatedRevision) {
    /**
     * Validates an immutable observation of control application knowledge.
     *
     * @param status observed application knowledge
     * @param code non-blank diagnostic code describing the observation
     * @param updatedRevision positive Session revision at which the observation was recorded
     */
    public ControlDisposition {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(code, "code");
        if (code.isBlank() || updatedRevision < 1) {
            throw new IllegalArgumentException("Invalid control disposition");
        }
    }
}
