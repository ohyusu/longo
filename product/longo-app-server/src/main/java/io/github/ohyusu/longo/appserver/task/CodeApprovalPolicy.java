package io.github.ohyusu.longo.appserver.task;

/**
 * Host-authoritative approval posture selected for one run.
 */
public enum CodeApprovalPolicy {
    /**
     * Every workspace mutation and command requires exact user approval.
     */
    REQUEST_APPROVAL,
    /**
     * Structurally confined workspace edits are approved by the Host; commands
     * and any unknown mutating Tool still require exact user approval.
     */
    AUTO_REVIEW,
    /**
     * Effects use the Host's complete configured authority without prompting.
     */
    FULL_ACCESS
}
