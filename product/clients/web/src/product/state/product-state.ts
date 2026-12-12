import type {
  ProductDetailTab,
  ProductUiPreferences,
} from "@ohyusu/longo-app-client";
import { Sha256Accumulator } from "@ohyusu/longo-app-client/client";
import {
  createEmptyPromptDraft,
  promptDraftToSubmission,
  type PromptDraft,
  type ReviewCommentRef,
} from "@ohyusu/longo-app-client/prompt";

export interface WorkbenchProductState {
  readonly revision: number;
  readonly sessionId: string;
  readonly preferences: ProductUiPreferences;
  readonly draft: PromptDraft;
}

export type ProductApprovalPolicy = "request-approval" | "auto-review" | "full-access";
export type ProductCollaborationMode = "default" | "plan";
export type ProductDraftExecutionEnvironment =
  | { readonly kind: "local" }
  | { readonly kind: "worktree"; readonly sessionId?: string };

// Keep task status, project names and task actions readable at the minimum
// navigation width.
export const TASK_RAIL_MIN_WIDTH = 280;
export const TASK_RAIL_MAX_WIDTH = 480;

export const PRODUCT_PREPARED_ADMISSION_KEY = "compileflow.product.preparedAdmission";

const PRODUCT_SUBMISSION_ID_KEY = "compileflow.product.submissionId";
const PRODUCT_SUBMISSION_SESSION_ID_KEY = "compileflow.product.submissionSessionId";
const PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY = "compileflow.product.submissionModelProfileId";
const PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY = "compileflow.product.submissionContentDigest";
const REVIEW_INSTRUCTION_KEY = "compileflow.product.reviewInstruction";
const PRODUCT_DRAFT_MODEL_PROFILE_ID_KEY = "compileflow.product.draftModelProfileId";
const PRODUCT_DRAFT_EXECUTION_ENVIRONMENT_KEY = "compileflow.product.draftExecutionEnvironment";
const PRODUCT_DRAFT_EXECUTION_SESSION_ID_KEY = "compileflow.product.draftExecutionSessionId";
const PRODUCT_PREPARED_VERIFICATION_KEY = "compileflow.product.preparedVerification";
const PRODUCT_APPROVAL_POLICY_KEY = "compileflow.product.approvalPolicy";
const PRODUCT_COLLABORATION_MODE_KEY = "compileflow.product.collaborationMode";

export const DEFAULT_PRODUCT_PREFERENCES: ProductUiPreferences = Object.freeze({
  theme: "SYSTEM",
  locale: "",
  notifyWhenUnfocused: true,
  sessionWidth: 304,
  reviewWidth: 400,
  lastDetailTab: "CHANGES",
  transcriptMode: "NORMAL",
});

export function normalizeProductPreferences(
  preferences: ProductUiPreferences,
): ProductUiPreferences {
  const sessionWidth = Math.min(
    TASK_RAIL_MAX_WIDTH,
    Math.max(TASK_RAIL_MIN_WIDTH, preferences.sessionWidth),
  );
  return sessionWidth === preferences.sessionWidth
    ? preferences
    : { ...preferences, sessionWidth };
}

export function createDefaultProductState(
  sessionId: string,
): WorkbenchProductState {
  return Object.freeze({
    revision: 0,
    sessionId,
    preferences: DEFAULT_PRODUCT_PREFERENCES,
    draft: createEmptyPromptDraft(),
  });
}

export function detailTabValue(tab: ProductDetailTab): string {
  return tab.toLowerCase();
}

export function productDetailTab(value: string): ProductDetailTab {
  switch (value) {
    case "changes": return "CHANGES";
    case "diff": return "DIFF";
    case "files": return "FILES";
    case "verification": return "VERIFICATION";
    case "evidence": return "EVIDENCE";
    case "output": return "OUTPUT";
    default: return "CHANGES";
  }
}

/** Defaults to explicit approval unless the draft retains another policy. */
export function productApprovalPolicy(draft: PromptDraft): ProductApprovalPolicy {
  switch (draft.metadata[PRODUCT_APPROVAL_POLICY_KEY]) {
    case "auto-review": return "auto-review";
    case "full-access": return "full-access";
    default: return "request-approval";
  }
}

/** Retains a task-level approval choice and invalidates any prior admission identity. */
export function withProductApprovalPolicy(
  draft: PromptDraft,
  policy: ProductApprovalPolicy,
): PromptDraft {
  if (productApprovalPolicy(draft) === policy) return draft;
  const metadata: Record<string, string> = {
    ...draft.metadata,
    [PRODUCT_APPROVAL_POLICY_KEY]: policy,
  };
  delete metadata[PRODUCT_SUBMISSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_SESSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY];
  delete metadata[PRODUCT_PREPARED_ADMISSION_KEY];
  return { ...draft, metadata };
}

/** Returns the Product collaboration posture retained for the next run. */
export function productCollaborationMode(draft: PromptDraft): ProductCollaborationMode {
  return draft.metadata[PRODUCT_COLLABORATION_MODE_KEY] === "plan" ? "plan" : "default";
}

/** Changes collaboration posture and invalidates any prior admission identity. */
export function withProductCollaborationMode(
  draft: PromptDraft,
  mode: ProductCollaborationMode,
): PromptDraft {
  if (productCollaborationMode(draft) === mode) return draft;
  const metadata: Record<string, string> = { ...draft.metadata };
  if (mode === "plan") metadata[PRODUCT_COLLABORATION_MODE_KEY] = mode;
  else delete metadata[PRODUCT_COLLABORATION_MODE_KEY];
  delete metadata[PRODUCT_SUBMISSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_SESSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY];
  delete metadata[PRODUCT_PREPARED_ADMISSION_KEY];
  return { ...draft, metadata };
}

/** Stable across a failed transport attempt, regenerated whenever content changes. */
export function productSubmissionId(draft: PromptDraft): string {
  return draft.metadata[PRODUCT_SUBMISSION_ID_KEY] ?? "";
}

/** Session selected before the first request, retained until admission is reconciled. */
export function productSubmissionSessionId(draft: PromptDraft): string {
  return draft.metadata[PRODUCT_SUBMISSION_SESSION_ID_KEY] ?? "";
}

export function productSubmissionModelProfileId(draft: PromptDraft): string {
  return draft.metadata[PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY] ?? "";
}

/** Product-owned next-Run choice. It is persisted with the draft but never sent as prompt metadata. */
export function productDraftModelProfileId(draft: PromptDraft): string {
  return draft.metadata[PRODUCT_DRAFT_MODEL_PROFILE_ID_KEY] ?? "";
}

/**
 * Retains the user's next-Run model choice across refresh and task resume.
 * A changed admission target cannot reuse an identity already bound to a
 * different model, even when the visible prompt content is unchanged.
 */
export function withProductDraftModelProfileId(
  draft: PromptDraft,
  modelProfileId: string,
): PromptDraft {
  if (productDraftModelProfileId(draft) === modelProfileId) return draft;
  const metadata: Record<string, string> = { ...draft.metadata };
  if (modelProfileId.length === 0) delete metadata[PRODUCT_DRAFT_MODEL_PROFILE_ID_KEY];
  else metadata[PRODUCT_DRAFT_MODEL_PROFILE_ID_KEY] = modelProfileId;
  delete metadata[PRODUCT_SUBMISSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_SESSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY];
  delete metadata[PRODUCT_PREPARED_ADMISSION_KEY];
  return { ...draft, metadata };
}

/** Product-owned execution choice for one unsent task; Java owns every resolved workspace. */
export function productDraftExecutionEnvironment(
  draft: PromptDraft,
): ProductDraftExecutionEnvironment {
  if (draft.metadata[PRODUCT_DRAFT_EXECUTION_ENVIRONMENT_KEY] !== "worktree") {
    return { kind: "local" };
  }
  const sessionId = draft.metadata[PRODUCT_DRAFT_EXECUTION_SESSION_ID_KEY] ?? "";
  return sessionId.length > 0 && sessionId.length <= 160 && sessionId === sessionId.trim()
    ? { kind: "worktree", sessionId }
    : { kind: "worktree" };
}

/** Changing execution scope creates a new admission identity but never persists a browser-owned path. */
export function withProductDraftExecutionEnvironment(
  draft: PromptDraft,
  environment: ProductDraftExecutionEnvironment,
): PromptDraft {
  const current = productDraftExecutionEnvironment(draft);
  if ((current.kind === "local" && environment.kind === "local")
    || (current.kind === "worktree" && environment.kind === "worktree"
      && current.sessionId === environment.sessionId)) return draft;
  const metadata: Record<string, string> = { ...draft.metadata };
  if (environment.kind === "worktree") {
    metadata[PRODUCT_DRAFT_EXECUTION_ENVIRONMENT_KEY] = "worktree";
    if (environment.sessionId === undefined) delete metadata[PRODUCT_DRAFT_EXECUTION_SESSION_ID_KEY];
    else metadata[PRODUCT_DRAFT_EXECUTION_SESSION_ID_KEY] = environment.sessionId;
  } else {
    delete metadata[PRODUCT_DRAFT_EXECUTION_ENVIRONMENT_KEY];
    delete metadata[PRODUCT_DRAFT_EXECUTION_SESSION_ID_KEY];
  }
  delete metadata[PRODUCT_SUBMISSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_SESSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY];
  delete metadata[PRODUCT_PREPARED_ADMISSION_KEY];
  return { ...draft, metadata };
}

/**
 * A retry identity is reusable only for the exact canonical Product prompt it
 * was admitted with. This keeps transport retries idempotent without allowing
 * a programmatic draft merge (for example Prepare verification) to reuse an
 * input id that the Host has already bound to different content.
 */
export function productSubmissionContentDigest(draft: PromptDraft): string {
  return submissionContentDigest(draft, true);
}

function submissionContentDigest(draft: PromptDraft, canonical: boolean): string {
  const digest = new Sha256Accumulator();
  const submission = promptDraftToSubmission(withoutProductDraftControls(draft));
  digest.update(canonical
    ? JSON.stringify(submission, (_key, value: unknown) =>
      value !== null && typeof value === "object" && !Array.isArray(value)
        ? Object.fromEntries(Object.entries(value).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0))
        : value)
    : JSON.stringify(submission));
  return digest.digestHex();
}

export function reusableProductSubmissionId(draft: PromptDraft): string {
  const inputId = productSubmissionId(draft);
  const retained = draft.metadata[PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY];
  if (inputId.length === 0 || retained === undefined) return "";
  // Product State may reorder object keys. Keep new bindings canonical while
  // still recognizing unchanged drafts retained with the previous encoding.
  return retained === productSubmissionContentDigest(draft)
    || retained === submissionContentDigest(draft, false) ? inputId : "";
}

export function withProductSubmissionId(
  draft: PromptDraft,
  inputId: string,
): PromptDraft {
  const metadata: Record<string, string> = { ...draft.metadata };
  if (inputId) metadata[PRODUCT_SUBMISSION_ID_KEY] = inputId;
  else delete metadata[PRODUCT_SUBMISSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_SESSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY];
  delete metadata[PRODUCT_PREPARED_ADMISSION_KEY];
  return {
    ...draft,
    metadata,
  };
}

export function withProductSubmissionIdentity(
  draft: PromptDraft,
  inputId: string,
  sessionId: string,
  modelProfileId: string,
): PromptDraft {
  return {
    ...draft,
    metadata: {
      ...Object.fromEntries(Object.entries(draft.metadata).filter(([key]) => key !== PRODUCT_PREPARED_ADMISSION_KEY)),
      [PRODUCT_SUBMISSION_ID_KEY]: inputId,
      [PRODUCT_SUBMISSION_SESSION_ID_KEY]: sessionId,
      [PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY]: modelProfileId,
      [PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY]: productSubmissionContentDigest(draft),
    },
  };
}

/** Identifies the exact task result whose verification request is already in the draft. */
export function preparedVerificationIdentity(draft: PromptDraft): string {
  return draft.metadata[PRODUCT_PREPARED_VERIFICATION_KEY] ?? "";
}

export function isPreparedVerificationRun(
  draft: PromptDraft,
  sessionId: string,
  runId: string,
): boolean {
  return sessionId.length > 0
    && runId.length > 0
    && preparedVerificationIdentity(draft) === `${sessionId}:${runId}`;
}

/**
 * Submission admission needs the explicit Session-scoped recovery decision,
 * not a second inference from the currently hydrated Diff rows. The Host's
 * owner-private recovery record remains authoritative for whether an exact
 * partial delivery is actually available.
 */
export function hasPreparedVerificationRequest(
  draft: PromptDraft,
  sessionId: string,
): boolean {
  return sessionId.length > 0
    && preparedVerificationIdentity(draft).startsWith(`${sessionId}:`)
    && preparedVerificationIdentity(draft).length > sessionId.length + 1;
}

export function withPreparedVerificationIdentity(
  draft: PromptDraft,
  identity?: string,
): PromptDraft {
  const metadata = { ...draft.metadata };
  if (identity === undefined) delete metadata[PRODUCT_PREPARED_VERIFICATION_KEY];
  else metadata[PRODUCT_PREPARED_VERIFICATION_KEY] = identity;
  return {
    ...draft,
    metadata,
  };
}

export function withoutProductDraftControls(draft: PromptDraft): PromptDraft {
  const metadata = { ...draft.metadata };
  delete metadata[PRODUCT_SUBMISSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_SESSION_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_MODEL_PROFILE_ID_KEY];
  delete metadata[PRODUCT_SUBMISSION_CONTENT_DIGEST_KEY];
  delete metadata[PRODUCT_PREPARED_ADMISSION_KEY];
  delete metadata[PRODUCT_DRAFT_MODEL_PROFILE_ID_KEY];
  delete metadata[PRODUCT_DRAFT_EXECUTION_ENVIRONMENT_KEY];
  delete metadata[PRODUCT_DRAFT_EXECUTION_SESSION_ID_KEY];
  delete metadata[REVIEW_INSTRUCTION_KEY];
  delete metadata[PRODUCT_PREPARED_VERIFICATION_KEY];
  delete metadata[PRODUCT_APPROVAL_POLICY_KEY];
  delete metadata[PRODUCT_COLLABORATION_MODE_KEY];
  return { ...draft, metadata };
}

/** Review feedback is task-scoped Composer work, never a second ephemeral queue. */
export function reviewCommentsInDraft(draft: PromptDraft): readonly ReviewCommentRef[] {
  return draft.parts.flatMap((part) => part.type === "reference"
    && part.reference.type === "review-comment" ? [part.reference] : []);
}

export function appendReviewCommentToDraft(
  draft: PromptDraft,
  comment: ReviewCommentRef,
  prompt: string,
): PromptDraft {
  const existing = reviewCommentsInDraft(draft);
  if (existing.some((candidate) => candidate.id === comment.id)) {
    return {
      ...draft,
      parts: draft.parts.map((part) => part.type === "reference"
        && part.reference.type === "review-comment"
        && part.reference.id === comment.id
        ? { type: "reference" as const, reference: comment }
        : part),
    };
  }
  return {
    ...draft,
    metadata: existing.length === 0 ? { ...draft.metadata, [REVIEW_INSTRUCTION_KEY]: prompt } : draft.metadata,
    parts: [
      ...draft.parts,
      ...(draft.parts.length > 0 && existing.length === 0
        ? [{ type: "text" as const, text: "\n\n" }]
        : []),
      ...(existing.length === 0
        ? [{ type: "text" as const, text: prompt }]
        : []),
      { type: "reference" as const, reference: comment },
    ],
  };
}

/** Remove one exact Review comment and only the untouched instruction we inserted for it. */
export function removeReviewCommentFromDraft(
  draft: PromptDraft,
  commentId: string,
  prompt: string,
): PromptDraft {
  const removedIndex = draft.parts.findIndex((part) => part.type === "reference"
    && part.reference.type === "review-comment"
    && part.reference.id === commentId);
  if (removedIndex < 0) return draft;
  const parts = draft.parts.filter((part) => !(part.type === "reference"
    && part.reference.type === "review-comment"
    && part.reference.id === commentId));
  if (reviewCommentsInDraft({ ...draft, parts }).length > 0) return { ...draft, parts };
  const metadata = { ...draft.metadata };
  prompt = metadata[REVIEW_INSTRUCTION_KEY] ?? prompt;
  delete metadata[REVIEW_INSTRUCTION_KEY];
  draft = { ...draft, metadata };
  const next = { ...draft, parts };
  if (prompt.length === 0) return next;

  const previousIndex = Math.min(removedIndex - 1, parts.length - 1);
  const previous = parts[previousIndex];
  if (previous?.type !== "text") return next;
  if (previous.text === prompt) {
    parts.splice(previousIndex, 1);
    const separator = parts[previousIndex - 1];
    if (separator?.type === "text" && separator.text === "\n\n") {
      parts.splice(previousIndex - 1, 1);
    }
    return { ...draft, parts };
  }
  const insertedSuffix = `\n\n${prompt}`;
  if (!previous.text.endsWith(insertedSuffix)) return next;
  const remainingText = previous.text.slice(0, -insertedSuffix.length);
  if (remainingText.length === 0) parts.splice(previousIndex, 1);
  else parts[previousIndex] = { type: "text", text: remainingText };
  return { ...draft, parts };
}
