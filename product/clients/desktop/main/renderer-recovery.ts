export type RendererFailureKind = "load" | "terminated" | "unresponsive";
export type RendererRecoveryAction = "reload" | "wait" | "quit";

export const RENDERER_AUTO_RECOVERY_DELAY_MS = 500;
export const RENDERER_AUTO_RECOVERY_MAX_ATTEMPTS = 3;
export const RENDERER_AUTO_RECOVERY_WINDOW_MS = 60_000;

const AUTO_RECOVERABLE_REASONS = new Set(["crashed", "oom", "abnormal-exit"]);

export interface RendererRecoveryPlan {
  readonly severity: "warning" | "error";
  readonly actions: readonly RendererRecoveryAction[];
  readonly defaultAction: RendererRecoveryAction;
  readonly cancelAction: RendererRecoveryAction;
}

/**
 * Admits bounded automatic reloads after Chromium failures. Java remains the
 * authority, so reloading the shared Renderer only rehydrates Projection and
 * never restarts or duplicates the active task.
 */
export class RendererAutoRecoveryPolicy {
  private attempts: number[] = [];

  admit(reason: string, nowMillis: number): boolean {
    if (!AUTO_RECOVERABLE_REASONS.has(reason) || !Number.isFinite(nowMillis)) return false;
    this.attempts = this.attempts.filter((attempt) => nowMillis - attempt < RENDERER_AUTO_RECOVERY_WINDOW_MS);
    if (this.attempts.length >= RENDERER_AUTO_RECOVERY_MAX_ATTEMPTS) return false;
    this.attempts.push(nowMillis);
    return true;
  }
}

/** Native recovery choices only; the Renderer and Java Host retain all truth. */
export function rendererRecoveryPlan(kind: RendererFailureKind): RendererRecoveryPlan {
  return kind === "unresponsive"
    ? Object.freeze({
      severity: "warning",
      actions: Object.freeze(["wait", "reload", "quit"] as const),
      defaultAction: "wait" as const,
      cancelAction: "wait" as const,
    })
    : Object.freeze({
      severity: "error",
      actions: Object.freeze(["reload", "quit"] as const),
      defaultAction: "reload" as const,
      cancelAction: "quit" as const,
    });
}

/** Chromium cancellation during a replacement navigation is not a failure. */
export function isActionableRendererLoadFailure(errorCode: number, isMainFrame: boolean): boolean {
  return isMainFrame && errorCode !== -3;
}
