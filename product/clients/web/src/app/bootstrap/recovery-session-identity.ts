import { exactTextSha256 } from "@ohyusu/longo-app-client/client";

/**
 * One incomplete source boundary owns one retry-stable recovery target.
 * ProductSessionStore already treats the same target as an idempotent replay;
 * a random target on every click would defeat that guarantee after response
 * loss and could publish duplicate recovery tasks.
 */
export function recoverySessionId(sourceSessionId: string): string {
  // Java Session identities preserve every UTF-16 code unit, including isolated surrogates.
  const digest = exactTextSha256("compileflow.recovery-session/v1\0" + sourceSessionId);
  return `session_recovery_${digest}`;
}
