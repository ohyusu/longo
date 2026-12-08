import { recoverySessionId } from "./recovery-session-identity";

export type ConsumableContinuation = "NORMAL" | "RECOVERY";

export interface InterruptAndSendSession {
  readonly continuation: "NORMAL" | "RECOVERY" | "RECOVERY_REQUIRED";
  readonly forkedFromSessionId: string;
}

export interface InterruptAndSendDependencies {
  readonly cancel: (runId: string) => Promise<{ readonly accepted: boolean; readonly reason: string }>;
  readonly waitForTerminal: (runId: string) => Promise<unknown>;
  readonly refreshSessions: () => Promise<void>;
  readonly session: (sessionId: string) => Promise<InterruptAndSendSession | undefined>;
  readonly recover: (sourceSessionId: string, targetSessionId: string) => Promise<unknown>;
  readonly select: (sessionId: string) => Promise<void>;
}

/**
 * Linearizes the user-facing "stop and send" transition.
 *
 * The replacement input remains outside the active Run until cancellation is
 * terminal. If the stopped Run leaves an incomplete boundary, this prepares a
 * one-shot recovery Session before invoking the replacement starter.
 */
export async function interruptAndSend({
  runId,
  sessionId,
  createSessionId = recoverySessionId,
  dependencies,
  startReplacement,
}: {
  readonly runId: string;
  readonly sessionId: string;
  readonly createSessionId?: (sourceSessionId: string) => string;
  readonly dependencies: InterruptAndSendDependencies;
  readonly startReplacement: (
    targetSessionId: string,
    continuation: ConsumableContinuation,
  ) => Promise<void>;
}): Promise<string> {
  const cancellation = await dependencies.cancel(runId);
  if (!cancellation.accepted) throw new Error(cancellation.reason);
  await dependencies.waitForTerminal(runId);
  await dependencies.refreshSessions();

  const source = await dependencies.session(sessionId);
  if (source === undefined) throw new Error("The stopped task is no longer available");

  let targetSessionId = sessionId;
  let continuation = source.continuation;
  if (continuation === "RECOVERY_REQUIRED") {
    targetSessionId = createSessionId(sessionId);
    let recovered = await dependencies.session(targetSessionId);
    if (recovered === undefined) {
      await dependencies.recover(sessionId, targetSessionId);
      await dependencies.refreshSessions();
      recovered = await dependencies.session(targetSessionId);
    }
    if (recovered?.forkedFromSessionId !== sessionId) {
      throw new Error("The stopped task could not prepare a safe continuation");
    }
    // A consumed recovery boundary proves nothing about this particular input.
    // The starter replays its retained identity so the Host resolves the receipt.
    continuation = "RECOVERY";
  }
  if (continuation !== "NORMAL" && continuation !== "RECOVERY") {
    throw new Error("The stopped task has no consumable continuation boundary");
  }

  await dependencies.select(targetSessionId);
  await startReplacement(targetSessionId, continuation);
  return targetSessionId;
}
