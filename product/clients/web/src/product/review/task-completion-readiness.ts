import type {
  SessionView,
  VerificationView,
} from "@ohyusu/longo-app-client/projection";

export type TaskCompletionReadiness = "ready" | "needs-checks" | "blocked";
export type TaskCompletionCheckState =
  | "ready"
  | "running"
  | "stale"
  | "unverified"
  | "incomplete"
  | "failed";

export function isWorkspaceChangeOutcome(outcome: SessionView["taskOutcome"] | undefined): boolean {
  return outcome === "changes-ready"
    || outcome === "changes-need-verification"
    || outcome === "changes-verification-failed"
    || outcome === "delivered"
    || outcome === "reverted";
}

export function isInterruptedTaskOutcome(outcome: SessionView["taskOutcome"] | undefined): boolean {
  return outcome === "incomplete" || outcome === "unknown" || outcome === "failed";
}

/**
 * Whether settled workspace changes are actually ready to hand off.
 *
 * Keep this Java-fact-only predicate independent from the Review UI so the
 * first conversation paint does not pull the lazy Review surface into the
 * eager Renderer graph.
 */
export function taskCompletionReadiness(
  outcome: SessionView["taskOutcome"] | undefined,
  verification: VerificationView,
): TaskCompletionReadiness {
  if (!isWorkspaceChangeOutcome(outcome) || outcome === "delivered" || outcome === "reverted") return "ready";
  // The Java Session summary retains the latest terminal verification
  // disposition for task-directory and cross-project navigation. Do not let a
  // selected view's less-specific detail status downgrade that settled fact.
  if (outcome === "changes-verification-failed") return "blocked";
  if (outcome === "changes-need-verification") return "needs-checks";
  if (verification.status === "failed") return "blocked";
  if (verification.status === "passed"
    && verification.relation === "CURRENT"
    && verification.scopeComplete
    && verification.evidenceComplete) {
    return "ready";
  }
  return "needs-checks";
}

/**
 * Product-level check state for a settled change set. The retained Java task
 * outcome wins over a less-specific selected-view status; the remaining
 * verification facts only refine how a non-ready state is explained.
 */
export function taskCompletionCheckState(
  outcome: SessionView["taskOutcome"] | undefined,
  verification: VerificationView,
): TaskCompletionCheckState {
  const readiness = taskCompletionReadiness(outcome, verification);
  if (readiness === "ready") return "ready";
  if (readiness === "blocked") return "failed";
  if (verification.status === "running") return "running";
  if (verification.relation === "STALE") return "stale";
  if (verification.status === "idle" || verification.status === "unverified") return "unverified";
  return "incomplete";
}
