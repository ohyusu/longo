import type { WorkbenchPhase } from "@ohyusu/longo-app-client/projection";

const ACTIVE_RUN_PHASES: ReadonlySet<WorkbenchPhase> = new Set([
  "running",
  "waiting-for-approval",
  "waiting-for-question",
  "cancelling",
]);

/**
 * Switching the single local Java Host during an active run would interrupt
 * that run. Terminal delivery states describe evidence, not application
 * activity, and must never trap the user in the current workspace.
 */
export function canSwitchWorkspace(
  sessions: readonly { readonly phase: WorkbenchPhase }[],
): boolean {
  return sessions.every((session) => !ACTIVE_RUN_PHASES.has(session.phase));
}

/** Session metadata can be changed independently unless that session itself is active. */
export function canArchiveSession(phase: WorkbenchPhase): boolean {
  return !ACTIVE_RUN_PHASES.has(phase);
}

/**
 * Keeps a Desktop-issued fresh worktree owner identity through the empty-task
 * screen until the first retained Composer submission reaches Java.
 */
export function nextTaskSessionId(
  retainedSessionId: string,
  selectedSessionId: string,
  reservedSessionId: string | undefined,
  createSessionId: () => string,
): string {
  return retainedSessionId || selectedSessionId || reservedSessionId || createSessionId();
}
