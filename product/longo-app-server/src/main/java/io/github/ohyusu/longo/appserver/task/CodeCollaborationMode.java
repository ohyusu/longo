package io.github.ohyusu.longo.appserver.task;

/**
 * Product collaboration posture frozen for one admitted run.
 */
public enum CodeCollaborationMode {
    /**
     * Execute the requested coding work within the selected approval policy.
     */
    DEFAULT,
    /**
     * Explore the workspace and return a decision-complete plan without
     * admitting workspace mutations or commands.
     */
    PLAN
}
