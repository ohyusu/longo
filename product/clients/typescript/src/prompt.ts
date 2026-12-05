import type {
  ProductPromptDraft,
  ProductPromptSubmission,
} from "../../protocol/generated/app-protocol.js";

export type PromptReference =
  | FileRef
  | DirectoryRef
  | SymbolRef
  | SkillRef
  | DiagnosticRef
  | DiffRef
  | ArtifactRef
  | ReviewCommentRef;

interface ReferenceBase {
  readonly id: string;
  readonly label: string;
}

export interface FileRef extends ReferenceBase {
  readonly type: "file";
  readonly path: string;
}

export interface DirectoryRef extends ReferenceBase {
  readonly type: "directory";
  readonly path: string;
}

export interface SymbolRef extends ReferenceBase {
  readonly type: "symbol";
  readonly path: string;
  readonly symbol: string;
}

export interface SkillRef extends ReferenceBase {
  readonly type: "skill";
  readonly skillId: string;
  /** Display-only catalog metadata; never enters the Product wire contract. */
  readonly description?: string;
  readonly version?: string;
  readonly scope?: "PROJECT" | "USER";
  readonly packageDigest?: string;
}

export interface DiagnosticRef extends ReferenceBase {
  readonly type: "diagnostic";
  readonly path: string;
  readonly diagnosticId: string;
}

export interface DiffRef extends ReferenceBase {
  readonly type: "diff";
  readonly changeSetId: string;
}

export interface ArtifactRef extends ReferenceBase {
  readonly type: "artifact";
  readonly uri: string;
}

export interface ReviewCommentRef extends ReferenceBase {
  readonly type: "review-comment";
  readonly runId: string;
  readonly patchDigest: string;
  readonly file: string;
  readonly side: "old" | "new";
  readonly line: number;
  readonly endSide?: "old" | "new";
  readonly endLine?: number;
  readonly text: string;
}

export interface PromptAttachment {
  readonly id: string;
  readonly kind: "pasted-text" | "image" | "binary" | "report";
  readonly label: string;
  readonly mediaType: string;
  readonly bytes: number;
  readonly artifactUri: string;
  readonly preview: string;
}

export type PromptPart =
  | { readonly type: "text"; readonly text: string }
  | { readonly type: "reference"; readonly reference: PromptReference };

export interface PromptDraft {
  readonly version: 1;
  readonly parts: readonly PromptPart[];
  readonly attachments: readonly PromptAttachment[];
  readonly metadata: Readonly<Record<string, string>>;
}

export type ComposerIntent =
  | { readonly type: "send"; readonly draft: PromptDraft }
  | { readonly type: "recover"; readonly draft: PromptDraft }
  | { readonly type: "queue"; readonly draft: PromptDraft }
  | { readonly type: "steer"; readonly draft: PromptDraft }
  | { readonly type: "interrupt-and-send"; readonly draft: PromptDraft }
  | {
      readonly type: "answer-interaction";
      readonly interactionId: string;
      readonly draft: PromptDraft;
    };

/** Concise default request for text-only clients; Java owns recovery semantics. */
export const INTERRUPTED_RECOVERY_PROMPT =
  "Continue this interrupted coding task safely from the verified recovery point. "
  + "Keep confirmed file changes and successful checks; do not repeat them or add substitute checks. "
  + "Reconcile only uncertain external effects before deciding whether to repeat them. "
  + "Keep every user-visible progress update and the final response in English.";

const INTERRUPTED_RECOVERY_PROMPT_ZH =
  "从已确认的恢复点安全继续当前编码任务；保留已确认的文件变更和成功检查，不要重复执行或增加替代检查。"
  + "仅核对尚未确认的外部影响，再决定是否需要重试。"
  + "后续所有面向用户的进展和最终回复必须使用简体中文。";

/** Keeps a Host-generated recovery turn in the language of the retained task. */
export function interruptedRecoveryPrompt(referenceText: string): string {
  return /[\u3400-\u9fff]/u.test(referenceText)
    ? INTERRUPTED_RECOVERY_PROMPT_ZH
    : INTERRUPTED_RECOVERY_PROMPT;
}

/**
 * Adds Host recovery control without discarding the user's exact guidance,
 * references, attachments, or retry identity. Prefix an existing text part so
 * the Product protocol part bound is unchanged for a full structured draft.
 */
export function recoveryPromptDraft(
  referenceText: string,
  guidance: PromptDraft,
): PromptDraft {
  const recovery = interruptedRecoveryPrompt(referenceText);
  const firstTextIndex = guidance.parts.findIndex((part) => part.type === "text");
  const parts = firstTextIndex < 0
    ? [{ type: "text" as const, text: recovery }, ...guidance.parts]
    : guidance.parts.map((part, index): PromptPart =>
        index === firstTextIndex && part.type === "text"
          ? { type: "text", text: `${recovery}\n\n${part.text}` }
          : part);
  return normalizePromptDraft({
    ...guidance,
    parts,
  });
}

export function createEmptyPromptDraft(): PromptDraft {
  return Object.freeze({
    version: 1,
    parts: Object.freeze([]),
    attachments: Object.freeze([]),
    metadata: Object.freeze({}),
  });
}

export function normalizePromptDraft(draft: PromptDraft): PromptDraft {
  const parts: PromptPart[] = [];
  for (const part of draft.parts) {
    if (part.type === "text") {
      if (part.text.length === 0) continue;
      const previous = parts.at(-1);
      if (previous?.type === "text") {
        parts[parts.length - 1] = Object.freeze({
          type: "text",
          text: previous.text + part.text,
        });
      } else {
        parts.push(Object.freeze({ ...part }));
      }
      continue;
    }
    parts.push(Object.freeze({
      type: "reference",
      reference: Object.freeze({ ...part.reference }),
    }));
  }
  return Object.freeze({
    version: 1,
    parts: Object.freeze(parts),
    attachments: Object.freeze(draft.attachments.map(
      (attachment) => Object.freeze({ ...attachment }),
    )),
    metadata: Object.freeze({ ...draft.metadata }),
  });
}

/**
 * Projects structured prompt parts to their textual representation.
 * The structured submission remains the authority for references and attachments.
 */
export function promptDraftToPlainText(draft: PromptDraft): string {
  const normalized = normalizePromptDraft(draft);
  const body = normalized.parts.map((part) => {
    if (part.type === "text") return part.text;
    const reference = part.reference;
    switch (reference.type) {
      case "file":
        return `@file:${reference.path}`;
      case "directory":
        return `@directory:${reference.path}`;
      case "symbol":
        return `@symbol:${reference.path}#${reference.symbol}`;
      case "skill":
        return `@skill:${reference.skillId}`;
      case "diagnostic":
        return `@diagnostic:${reference.diagnosticId}`;
      case "diff":
        return `@diff:${reference.changeSetId}`;
      case "artifact":
        return `@artifact:${reference.uri}`;
      case "review-comment":
        return formatReviewReference(reference);
    }
  }).join("");
  const attachments = normalized.attachments.map(
    (attachment) => `\n@artifact:${attachment.artifactUri}`,
  ).join("");
  return body + attachments;
}

/** Projects UI prompt semantics into the Host-persisted wire model. */
export function promptDraftToProductState(
  draft: PromptDraft,
): ProductPromptDraft {
  const normalized = normalizePromptDraft(draft);
  return {
    version: 1,
    parts: normalized.parts.map((part) => {
      if (part.type === "text") {
        return {
          kind: "TEXT" as const,
          text: part.text,
          referenceType: "",
          referenceId: "",
          referenceLabel: "",
          attributes: {},
        };
      }
      return {
        kind: "REFERENCE" as const,
        text: "",
        referenceType: part.reference.type,
        referenceId: part.reference.id,
        referenceLabel: part.reference.label,
        attributes: referenceAttributes(part.reference),
      };
    }),
    attachments: normalized.attachments.map((attachment) => ({
      ...attachment,
    })),
    metadata: { ...normalized.metadata },
  };
}

/**
 * Creates an immutable Product-owned submission envelope. It intentionally
 * reuses the editor-independent parts while remaining a distinct protocol
 * type from Host-persisted draft state.
 */
export function promptDraftToSubmission(
  draft: PromptDraft,
): ProductPromptSubmission {
  const persisted = promptDraftToProductState(draft);
  return {
    version: persisted.version,
    parts: persisted.parts,
    attachments: persisted.attachments,
    metadata: persisted.metadata,
  };
}

/** Creates the structured wire envelope used by text-only first-party clients. */
export function plainPromptSubmission(
  text: string,
  metadata: Readonly<Record<string, string>> = {},
): ProductPromptSubmission {
  return {
    version: 1,
    parts: [{
      kind: "TEXT",
      text,
      referenceType: "",
      referenceId: "",
      referenceLabel: "",
      attributes: {},
    }],
    attachments: [],
    metadata,
  };
}

/** Restores a validated Host draft without exposing editor implementation state. */
export function promptDraftFromProductState(
  draft: ProductPromptDraft,
): PromptDraft {
  return normalizePromptDraft({
    version: 1,
    parts: draft.parts.map((part): PromptPart => part.kind === "TEXT"
      ? { type: "text", text: part.text }
      : {
          type: "reference",
          reference: referenceFromProductState(
            part.referenceType,
            part.referenceId,
            part.referenceLabel,
            part.attributes,
          ),
        }),
    attachments: draft.attachments.map((attachment) => ({
      ...attachment,
      kind: attachmentKind(attachment.kind),
    })),
    metadata: { ...draft.metadata },
  });
}

/** Restores the same editor-independent shape from a retained submission. */
export function promptDraftFromSubmission(
  submission: ProductPromptSubmission,
): PromptDraft {
  return promptDraftFromProductState(submission);
}

function attachmentKind(value: string): PromptAttachment["kind"] {
  if (value === "pasted-text" || value === "image"
    || value === "binary" || value === "report") return value;
  throw new TypeError(`Persisted attachment kind is unsupported: ${value}`);
}

function referenceAttributes(
  reference: PromptReference,
): Readonly<Record<string, string>> {
  switch (reference.type) {
    case "file":
    case "directory":
      return { path: reference.path };
    case "symbol":
      return { path: reference.path, symbol: reference.symbol };
    case "skill":
      return { skillId: reference.skillId };
    case "diagnostic":
      return { path: reference.path, diagnosticId: reference.diagnosticId };
    case "diff":
      return { changeSetId: reference.changeSetId };
    case "artifact":
      return { uri: reference.uri };
    case "review-comment":
      return {
        runId: reference.runId,
        patchDigest: reference.patchDigest,
        file: reference.file,
        side: reference.side,
        line: String(reference.line),
        endSide: reference.endSide ?? reference.side,
        endLine: String(reference.endLine ?? reference.line),
        text: reference.text,
      };
  }
}

function referenceFromProductState(
  type: string,
  id: string,
  label: string,
  attributes: Readonly<Record<string, string>>,
): PromptReference {
  const required = (name: string): string => {
    const value = attributes[name];
    if (value === undefined) {
      throw new TypeError(`Persisted ${type} reference is missing ${name}`);
    }
    return value;
  };
  switch (type) {
    case "file":
      return { type, id, label, path: required("path") };
    case "directory":
      return { type, id, label, path: required("path") };
    case "symbol":
      return {
        type,
        id,
        label,
        path: required("path"),
        symbol: required("symbol"),
      };
    case "skill":
      return { type, id, label, skillId: required("skillId") };
    case "diagnostic":
      return {
        type,
        id,
        label,
        path: required("path"),
        diagnosticId: required("diagnosticId"),
      };
    case "diff":
      return { type, id, label, changeSetId: required("changeSetId") };
    case "artifact":
      return { type, id, label, uri: required("uri") };
    case "review-comment": {
      const runId = required("runId");
      const patchDigest = required("patchDigest");
      const side = required("side");
      const line = Number(required("line"));
      const endSide = attributes.endSide ?? side;
      const endLine = Number(attributes.endLine ?? attributes.line);
      if ((side !== "old" && side !== "new")
        || (endSide !== "old" && endSide !== "new")
        || runId.trim().length === 0 || runId.length > 160
        || !/^[a-f0-9]{64}$/u.test(patchDigest)
        || !Number.isSafeInteger(line) || line < 1
        || !Number.isSafeInteger(endLine) || endLine < 1) {
        throw new TypeError("Persisted review-comment position is invalid");
      }
      return {
        type,
        id,
        label,
        runId,
        patchDigest,
        file: required("file"),
        side,
        line,
        endSide,
        endLine,
        text: required("text"),
      };
    }
    default:
      throw new TypeError(`Persisted reference type is unsupported: ${type}`);
  }
}

function formatReviewReference(reference: ReviewCommentRef): string {
  const endSide = reference.endSide ?? reference.side;
  const endLine = reference.endLine ?? reference.line;
  const end = endSide === reference.side && endLine === reference.line
    ? ""
    : `-${endSide}:${endLine}`;
  const comment = reference.text.trim().length === 0
    ? ""
    : `[${reference.text.replaceAll("]", "）")}]`;
  return `@review:${reference.runId}:${reference.patchDigest}:${reference.file}:${reference.side}:${reference.line}${end}${comment}`;
}
