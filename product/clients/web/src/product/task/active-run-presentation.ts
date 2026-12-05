import type { ModelActivityView, ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import type { ProductMessageKey } from "@/product/i18n/product-i18n";

export type ActiveRunStatusCopyKey = Extract<ProductMessageKey,
  | "context.running"
  | "session.phase.cancelling"
  | "context.running.waitingModel"
  | "context.running.reasoning"
  | "context.running.finalizing"
  | "context.running.retryBackoff"
  | "context.running.rateLimited"
  | "context.running.retryAttempt">;

/**
 * Keeps every live surface on the same user-facing interpretation of the
 * Java-authoritative run and Provider activity facts.
 */
export function activeRunStatusCopyKey(
  projection: Pick<ProjectionSnapshot, "phase" | "modelActivity">,
): ActiveRunStatusCopyKey {
  if (projection.phase === "cancelling") return "session.phase.cancelling";
  return modelActivityStatusCopyKey(projection.modelActivity);
}

export function modelActivityStatusCopyKey(
  activity: ModelActivityView | undefined,
): Exclude<ActiveRunStatusCopyKey, "session.phase.cancelling"> {
  if (activity === undefined) return "context.running";
  if (activity.phase === "reasoning") return "context.running.reasoning";
  if (activity.phase === "finalizing") return "context.running.finalizing";
  if (activity.phase !== "retrying") return "context.running.waitingModel";
  if (activity.retryPhase !== "backoff") return "context.running.retryAttempt";
  return activity.retryReason === "rate-limit"
    ? "context.running.rateLimited"
    : "context.running.retryBackoff";
}
