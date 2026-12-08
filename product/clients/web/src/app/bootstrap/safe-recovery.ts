import { recoverySessionId } from "./recovery-session-identity";

export interface SafeRecoverySession {
  readonly continuation: "NORMAL" | "RECOVERY" | "RECOVERY_REQUIRED";
  readonly forkedFromSessionId: string;
}

export interface SafeRecoveryDependencies {
  readonly recover: (sourceSessionId: string, targetSessionId: string) => Promise<unknown>;
  readonly refreshSessions: () => Promise<void>;
  readonly session: (sessionId: string) => Promise<SafeRecoverySession | undefined>;
  readonly select: (sessionId: string) => Promise<void>;
  readonly start: (sessionId: string) => Promise<void>;
}

/**
 * Turns the product-level "safe resume" action into one linear transition.
 *
 * Preparing a Recovery Session is an implementation boundary, not another
 * question for the user. Register the target projection before starting the
 * one-shot Run so a fast Host cannot publish its first boundary before the
 * Renderer has a controller ready to replay it.
 */
export async function safelyResumeInterruptedTask({
  sourceSessionId,
  createSessionId = recoverySessionId,
  dependencies,
}: {
  readonly sourceSessionId: string;
  readonly createSessionId?: (sourceSessionId: string) => string;
  readonly dependencies: SafeRecoveryDependencies;
}): Promise<string> {
  const targetSessionId = createSessionId(sourceSessionId);
  const existing = await dependencies.session(targetSessionId);
  if (existing !== undefined) {
    if (existing.forkedFromSessionId !== sourceSessionId) {
      throw new Error("The recovery target already exists with different lineage");
    }
    await dependencies.select(targetSessionId);
    // Lineage does not prove this input was accepted. The exact retained
    // RECOVERY request resolves its receipt even after the boundary was consumed.
    await dependencies.start(targetSessionId);
    return targetSessionId;
  }
  const source = await dependencies.session(sourceSessionId);
  if (source?.continuation !== "RECOVERY_REQUIRED") {
    throw new Error("The selected task no longer requires recovery");
  }
  await dependencies.recover(sourceSessionId, targetSessionId);
  await dependencies.refreshSessions();
  const target = await dependencies.session(targetSessionId);
  if (target?.continuation !== "RECOVERY"
    || target.forkedFromSessionId !== sourceSessionId) {
    throw new Error("The recovery task was not published with a consumable one-shot boundary");
  }

  await dependencies.select(targetSessionId);
  // Register the target Session's projection before admission. The Host may
  // publish run/started immediately after responding to startRun; selecting
  // first prevents a fast packaged Host from delivering that durable boundary
  // before the Renderer has a controller to replay it.
  await dependencies.start(targetSessionId);
  return targetSessionId;
}
