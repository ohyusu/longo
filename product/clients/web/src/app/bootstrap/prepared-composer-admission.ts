import type { RunStartRequest } from "@ohyusu/longo-app-client/client";
import { promptDraftToSubmission, type PromptDraft } from "@ohyusu/longo-app-client/prompt";
import {
  PRODUCT_PREPARED_ADMISSION_KEY,
  productSubmissionId,
  productSubmissionModelProfileId,
  productSubmissionSessionId,
  reusableProductSubmissionId,
  withoutProductDraftControls,
  withProductSubmissionIdentity,
} from "@/product/state/product-state";

/** Small closed controls only; the effective prompt stays in Product State's normal draft body. */
export type PreparedComposerAdmission =
  | { readonly method: "run/start"; readonly intent: RunStartRequest["intent"];
      readonly approvalPolicy: RunStartRequest["approvalPolicy"];
      readonly collaborationMode: "DEFAULT" | "PLAN";
      readonly transition: "" | "safe-recovery" | "delivery-recovery" | "interrupt-and-send";
      readonly recoverySourceSessionId: string }
  | { readonly method: "run/steer"; readonly runId: string }
  | { readonly method: "run/followUp"; readonly runId: string }
  | { readonly method: "run/cancel"; readonly runId: string;
      readonly approvalPolicy: RunStartRequest["approvalPolicy"];
      readonly collaborationMode: "DEFAULT" | "PLAN" };

export function bindComposerAdmission(
  draft: PromptDraft,
  inputId: string,
  sessionId: string,
  modelProfileId: string,
  prepared: PreparedComposerAdmission,
): PromptDraft {
  const bound = withProductSubmissionIdentity(draft, inputId, sessionId, modelProfileId);
  return { ...bound, metadata: { ...bound.metadata,
    [PRODUCT_PREPARED_ADMISSION_KEY]: JSON.stringify(prepared) } };
}

export function retainedComposerAdmission(draft: PromptDraft): PreparedComposerAdmission | undefined {
  const serialized = draft.metadata[PRODUCT_PREPARED_ADMISSION_KEY];
  if (serialized === undefined) return undefined;
  // A deliberate content edit starts a new request. Ordinary retry must never
  // reinterpret an existing binding using a newer title, active Run or button.
  if (reusableProductSubmissionId(draft).length === 0) return undefined;
  let value: unknown;
  try { value = JSON.parse(serialized); } catch { throw new Error("Retained admission controls are invalid"); }
  if (value === null || typeof value !== "object" || Array.isArray(value)) {
    throw new Error("Retained admission controls are invalid");
  }
  const item = value as Record<string, unknown>;
  const keys = (...expected: string[]) => Object.keys(item).length === expected.length
    && expected.every((key) => Object.hasOwn(item, key));
  const identity = (value: unknown, empty = false) => typeof value === "string"
    && value === value.trim() && value.length <= 160 && (empty || value.length > 0);
  const policy = () => typeof item.approvalPolicy === "string" && typeof item.collaborationMode === "string" && ["REQUEST_APPROVAL", "AUTO_REVIEW", "FULL_ACCESS"].includes(String(item.approvalPolicy))
    && ["DEFAULT", "PLAN"].includes(String(item.collaborationMode));
  const valid = item.method === "run/start"
    ? keys("method", "intent", "approvalPolicy", "collaborationMode", "transition", "recoverySourceSessionId")
      && typeof item.intent === "string" && ["NORMAL", "RECOVERY", "DELIVERY_RECOVERY"].includes(item.intent) && policy()
      && typeof item.transition === "string" && ["", "safe-recovery", "delivery-recovery", "interrupt-and-send"].includes(item.transition)
      && identity(item.recoverySourceSessionId, true)
    : item.method === "run/cancel"
      ? keys("method", "runId", "approvalPolicy", "collaborationMode") && identity(item.runId) && policy()
      : (item.method === "run/steer" || item.method === "run/followUp")
        && keys("method", "runId") && identity(item.runId);
  if (!valid || !identity(productSubmissionId(draft)) || !identity(productSubmissionSessionId(draft))) {
    throw new Error("Retained admission controls are invalid");
  }
  return item as unknown as PreparedComposerAdmission;
}

export function retainedRunStartRequest(
  draft: PromptDraft,
  prepared: Extract<PreparedComposerAdmission, { readonly method: "run/start" }>,
): RunStartRequest {
  return {
    prompt: promptDraftToSubmission(withoutProductDraftControls(draft)),
    inputId: productSubmissionId(draft), sessionId: productSubmissionSessionId(draft),
    intent: prepared.intent, approvalPolicy: prepared.approvalPolicy,
    collaborationMode: prepared.collaborationMode, modelProfileId: productSubmissionModelProfileId(draft),
    metadata: { client: "longo-code-web",
      ...(prepared.transition.length > 0 ? { transition: prepared.transition } : {}) },
  };
}
