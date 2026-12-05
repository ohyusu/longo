import type { SessionProjectionCoordinator } from "@/projection/session-projection-coordinator";

/** Keeps asynchronous submission feedback on its original task while navigation remains free. */
export async function withRunAdmissionProjection<T extends { readonly outcome: string }>({
  projections,
  sessionId,
  prompt,
  fromDisplayedDraft = false,
  start,
  onAlreadyCommitted,
}: {
  readonly projections: SessionProjectionCoordinator;
  readonly sessionId: string;
  readonly prompt: string;
  readonly fromDisplayedDraft?: boolean;
  readonly start: () => Promise<T>;
  readonly onAlreadyCommitted: () => void;
}): Promise<T> {
  const admission = projections.retainAdmission(sessionId, fromDisplayedDraft);
  if (prompt.length > 0) admission.controller.queueUserPrompt(prompt);
  try {
    const result = await start();
    if (result.outcome === "ALREADY_COMMITTED") {
      admission.controller.clearQueuedUserPrompt();
      if (admission.isSelected()) onAlreadyCommitted();
    }
    return result;
  } catch (cause) {
    admission.controller.clearQueuedUserPrompt();
    throw cause;
  } finally {
    admission.release();
  }
}
