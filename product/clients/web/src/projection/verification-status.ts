import type { VerificationView } from "@ohyusu/longo-app-client/projection";

export type TerminalVerificationAttemptOutcome =
  | "PASSED"
  | "FAILED"
  | "UNKNOWN"
  | "NOT_ACCEPTED";

/**
 * Projects Java-owned terminal verification facts without inventing admission.
 * A no-change task can still retain the result of checks the user asked to run.
 */
export function terminalVerificationStatus({
  deliveryAvailable,
  required,
  admitted,
  evidenceComplete,
  latestAttemptOutcome,
}: {
  readonly deliveryAvailable: boolean;
  readonly required: boolean;
  readonly admitted: boolean;
  readonly evidenceComplete: boolean;
  readonly latestAttemptOutcome?: TerminalVerificationAttemptOutcome;
}): VerificationView["status"] {
  if (!deliveryAvailable || !evidenceComplete) return "partial";
  if (required) {
    if (admitted) return "passed";
    return latestAttemptOutcome === "FAILED" ? "failed" : "unverified";
  }
  if (latestAttemptOutcome === undefined) return "idle";
  switch (latestAttemptOutcome) {
    case "PASSED": return "passed";
    case "FAILED": return "failed";
    case "NOT_ACCEPTED": return "unverified";
    case "UNKNOWN": return "partial";
  }
}
