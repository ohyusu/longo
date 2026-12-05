import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { providerUsageAttentionTone } from "@/product/review/provider-usage-presentation";

export function freshTaskContinuationSession(
  projection: ProjectionSnapshot,
): ProjectionSnapshot["sessions"][number] | undefined {
  const selected = projection.sessions.find((session) => session.id === projection.selectedSessionId);
  return selected !== undefined
    && selected.continuation === "NORMAL"
    && selected.taskOutcome !== "unknown"
    && projection.phase !== "running"
    && projection.phase !== "cancelling"
    && projection.phase !== "waiting-for-approval"
    && projection.phase !== "waiting-for-question"
    && projection.pendingApprovals.length === 0
    && projection.pendingQuestions.length === 0
    && projection.pendingInputs.length === 0
    ? selected
    : undefined;
}

export function canContinueInFreshTask(projection: ProjectionSnapshot): boolean {
  return freshTaskContinuationSession(projection) !== undefined;
}

export function shouldShowContextCompactionNotice(projection: ProjectionSnapshot): boolean {
  return canContinueInFreshTask(projection)
    && providerUsageAttentionTone(projection.usage) === "critical";
}
