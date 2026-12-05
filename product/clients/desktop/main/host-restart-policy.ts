const RESTART_WINDOW_MS = 60_000;
const RESTART_DELAYS_MS = Object.freeze([250, 500, 1_000, 2_000, 4_000] as const);

export interface HostRestartRetry {
  readonly kind: "retry";
  readonly attempt: number;
  readonly delayMs: number;
  readonly failureTimes: readonly number[];
}

export interface HostRestartHalt {
  readonly kind: "halt";
  readonly attempts: number;
  readonly failureTimes: readonly number[];
}

export type HostRestartDecision = HostRestartRetry | HostRestartHalt;

/**
 * Gives the Desktop shell a bounded recovery budget without teaching it any
 * Agent or Session semantics. A Host that remains alive for the whole window
 * naturally earns a fresh budget; a crash loop stops and asks the user.
 */
export function planHostRestart(
  previousFailureTimes: readonly number[],
  now: number,
): HostRestartDecision {
  const recent = previousFailureTimes.filter((failureTime) => (
    Number.isFinite(failureTime)
      && failureTime <= now
      && now - failureTime < RESTART_WINDOW_MS
  ));
  if (recent.length >= RESTART_DELAYS_MS.length) {
    return Object.freeze({
      kind: "halt",
      attempts: recent.length,
      failureTimes: Object.freeze(recent),
    });
  }
  const attempt = recent.length + 1;
  return Object.freeze({
    kind: "retry",
    attempt,
    delayMs: RESTART_DELAYS_MS[attempt - 1]!,
    failureTimes: Object.freeze([...recent, now]),
  });
}

export const hostRestartPolicy = Object.freeze({
  maximumAutomaticRestarts: RESTART_DELAYS_MS.length,
  windowMs: RESTART_WINDOW_MS,
});
