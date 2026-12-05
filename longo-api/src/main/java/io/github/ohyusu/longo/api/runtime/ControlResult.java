package io.github.ohyusu.longo.api.runtime;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Acknowledgement of a steering, follow-up, or cancellation command. Acceptance means
 * the command was applied to the targeted work at its linearization point; it does not
 * promise that queued input will be consumed before a later accepted cancellation.
 *
 * @param accepted whether the command was applied to the targeted work at its linearization point
 * @param reason bounded explanation of acceptance or rejection
 */
public record ControlResult(boolean accepted, String reason) {
    /**
     * Validates a command acknowledgement.
     *
     * @param accepted whether the command was applied to the targeted work at its
     *                 linearization point
     * @param reason bounded explanation of acceptance or rejection
     */
    public ControlResult {
        reason = ApiValues.requireText(reason, "reason", 512);
    }

    /**
     * Creates an accepted acknowledgement.
     *
     * @param reason explanation of the state change
     * @return accepted result
     */
    public static ControlResult accepted(String reason) {
        return new ControlResult(true, reason);
    }

    /**
     * Creates a rejected acknowledgement.
     *
     * @param reason explanation of why no state changed
     * @return rejected result
     */
    public static ControlResult rejected(String reason) {
        return new ControlResult(false, reason);
    }

    @Override
    public String toString() {
        return "ControlResult[accepted=" + accepted + ", reasonChars=" + reason.length() + ']';
    }
}
