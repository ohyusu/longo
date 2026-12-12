import type { AppEvent, JsonValue } from "../../protocol/generated/app-protocol.js";
import { inspectApprovalArguments } from "./approval-inspection.js";
import { containsUnsafeDisplayCharacters, isApprovalReason, isBoundedContent, isCanonicalText,
  isIsoInstant } from "./protocol-value-validation.js";

export interface ApprovalGrantOffer {
  readonly scopeId: string;
  readonly kind: "TOOL" | "EXACT_CALL";
  readonly label: string;
  readonly lifetime: "RUNTIME_SESSION" | "PROJECT";
}

export interface ApprovalEvidence {
  readonly approvalId: string;
  readonly toolName: string;
  readonly description: string;
  readonly policy: string;
  readonly expiresAt: string;
  readonly argumentsJson: string;
  readonly argumentsCharacters: number;
  readonly argumentsBytes: number;
  readonly argumentsSha256: string;
  readonly digestVerified: true;
  readonly escapedCharacters: number;
  readonly effect: string;
  readonly summary: string;
  readonly targets: readonly string[];
  readonly cautions: readonly string[];
  readonly presentation: ApprovalPresentationFacts;
  readonly sessionGrant?: ApprovalGrantOffer & { readonly lifetime: "RUNTIME_SESSION" };
  readonly projectGrant?: ApprovalGrantOffer & { readonly lifetime: "PROJECT" };
}

export interface ApprovalPresentationFacts {
  readonly kind: "generic" | "apply-patch" | "run-command";
  readonly argumentsBytes: number;
  readonly affectedFiles: number;
  readonly testFiles: number;
  readonly hiddenFiles: number;
}

export interface ApprovalReceiptEvidence {
  readonly sessionId: string;
  readonly runId: string;
  readonly turnId: string;
  readonly toolCallId: string;
  readonly approvalId: string;
  readonly toolName: string;
  readonly argumentsSha256: string;
  readonly effectKind: "READ_ONLY" | "WRITE";
  readonly policy: string;
  readonly requestExpiresAt: string;
  readonly outcome: "APPROVED" | "REJECTED";
  readonly actor: string;
  readonly reason: string;
  readonly decidedAt: string;
  readonly scope: "ONCE" | "SESSION" | "PROJECT";
  readonly automatic: boolean;
  readonly grantScopeId: string;
  readonly grantKind: "" | "TOOL" | "EXACT_CALL";
}

/** Validates the exact call a person is being asked to authorize. */
export function parseApprovalEvidence(event: AppEvent): ApprovalEvidence | undefined {
  if (event.type !== "approval/requested" && event.type !== "approval/auto-approved") {
    throw new Error("Approval evidence is only valid on an approval request event");
  }
  const approvalId = stringField(event.data, "approvalId");
  const representable = event.data.representable;
  const call = recordField(event.data, "call");
  const tool = recordField(event.data, "tool");
  const effect = tool === undefined ? undefined : recordField(tool, "effect");
  const argumentsJson = call === undefined ? "" : stringField(call, "argumentsJson");
  if (approvalId.length === 0 || representable !== true || call === undefined
    || tool === undefined || effect === undefined || argumentsJson.length === 0) {
    return undefined;
  }
  const toolName = stringField(tool, "name");
  const callToolName = stringField(call, "toolName");
  const callId = stringField(call, "callId");
  if (toolName.length === 0 || callToolName !== toolName
    || (event.toolCallId.length > 0 && callId !== event.toolCallId)) {
    throw new Error("Approval arguments disagree with their exact Tool identity");
  }
  const inspection = inspectApprovalArguments(
    argumentsJson,
    stringField(call, "argumentsSha256"),
    toolName === "apply_patch",
  );
  const presentation = approvalPresentation(toolName, argumentsJson, inspection.totalBytes);
  const sessionGrant = grantOfferFrom(event.data, "sessionGrant", "RUNTIME_SESSION");
  const projectGrant = grantOfferFrom(event.data, "projectGrant", "PROJECT");
  if (sessionGrant !== undefined && projectGrant !== undefined
    && sessionGrant.scopeId === projectGrant.scopeId) {
    throw new Error("Session and project approval offers must have distinct identities");
  }
  return Object.freeze({
    approvalId,
    toolName,
    description: stringField(tool, "description"),
    policy: stringField(event.data, "policy"),
    expiresAt: stringField(event.data, "expiresAt"),
    argumentsJson: inspection.displayText,
    argumentsCharacters: inspection.rawCharacters,
    argumentsBytes: inspection.totalBytes,
    argumentsSha256: inspection.sha256,
    digestVerified: true as const,
    escapedCharacters: inspection.escapedCharacters,
    effect: ["kind", "timeout"]
      .map((key) => stringField(effect, key))
      .filter((value) => value.length > 0)
      .join(" · "),
    summary: presentation.summary,
    targets: presentation.targets,
    cautions: presentation.cautions,
    presentation: presentation.facts,
    ...(sessionGrant === undefined ? {} : { sessionGrant }),
    ...(projectGrant === undefined ? {} : { projectGrant }),
  });
}

/** Validates one Java-issued decision receipt from a live or cold envelope. */
export function parseApprovalReceipt(
  value: JsonValue | Readonly<Record<string, JsonValue>>,
  expected?: Pick<AppEvent, "sessionId" | "runId" | "turnId" | "toolCallId">,
): ApprovalReceiptEvidence {
  if (!isRecord(value) || !hasExactKeys(value, [
    "sessionId", "runId", "turnId", "toolCallId", "approvalId", "toolName",
    "argumentsSha256", "effectKind", "policy", "requestExpiresAt", "outcome",
    "actor", "reason", "decidedAt", "scope", "automatic", "grantScopeId",
    "grantKind",
  ])) {
    throw new Error("Approval receipt has an invalid closed shape");
  }
  const effectKind = stringField(value, "effectKind");
  const outcome = stringField(value, "outcome");
  const scope = stringField(value, "scope");
  const grantKind = stringField(value, "grantKind");
  const sessionId = value.sessionId;
  if (!isBoundedContent(sessionId, 160)) {
    throw new Error("Approval receipt sessionId is not a bounded identity");
  }
  const runId = boundedDisplayField(value, "runId", 160, false);
  const turnId = boundedDisplayField(value, "turnId", 160, false);
  const toolCallId = value.toolCallId;
  if (!isCanonicalText(toolCallId, 160)) {
    throw new Error("Approval receipt toolCallId is not a canonical bounded identity");
  }
  const approvalId = boundedDisplayField(value, "approvalId", 160, false);
  const toolName = boundedDisplayField(value, "toolName", 128, false);
  const argumentsSha256 = stringField(value, "argumentsSha256");
  const policy = boundedDisplayField(value, "policy", 256, false);
  const requestExpiresAt = stringField(value, "requestExpiresAt");
  const actor = boundedDisplayField(value, "actor", 160, false);
  const reason = value.reason;
  if (!isApprovalReason(reason)) {
    throw new Error("Approval receipt reason is not canonical bounded audit text");
  }
  const decidedAt = stringField(value, "decidedAt");
  const grantScopeId = stringField(value, "grantScopeId");
  const reusable = outcome === "APPROVED" && scope !== "ONCE";
  if (!/^[a-f0-9]{64}$/u.test(argumentsSha256)
    || (effectKind !== "READ_ONLY" && effectKind !== "WRITE")
    || (outcome !== "APPROVED" && outcome !== "REJECTED")
    || (scope !== "ONCE" && scope !== "SESSION" && scope !== "PROJECT")
    || (outcome === "REJECTED" && scope !== "ONCE")
    || typeof value.automatic !== "boolean"
    || !isIsoInstant(requestExpiresAt) || !isIsoInstant(decidedAt)
    || (grantKind !== "" && grantKind !== "TOOL" && grantKind !== "EXACT_CALL")
    || reusable !== (/^grant_[a-f0-9]{32}$/u.test(grantScopeId)
      && grantKind.length > 0)
    || (!reusable && (grantScopeId.length > 0 || grantKind.length > 0))) {
    throw new Error("Approval receipt contains inconsistent decision facts");
  }
  if (expected !== undefined
    && (sessionId !== expected.sessionId
      || runId !== expected.runId
      || turnId !== expected.turnId
      || toolCallId !== expected.toolCallId)) {
    throw new Error("Approval receipt disagrees with its causal event envelope");
  }
  return Object.freeze({
    sessionId,
    runId,
    turnId,
    toolCallId,
    approvalId,
    toolName,
    argumentsSha256,
    effectKind,
    policy,
    requestExpiresAt,
    outcome,
    actor,
    reason,
    decidedAt,
    scope,
    automatic: value.automatic,
    grantScopeId,
    grantKind,
  });
}

function approvalPresentation(
  toolName: string,
  argumentsJson: string,
  argumentsBytes: number,
): {
  readonly summary: string;
  readonly targets: readonly string[];
  readonly cautions: readonly string[];
  readonly facts: ApprovalPresentationFacts;
} {
  const generic = {
    summary: `${toolName} · ${argumentsBytes.toLocaleString()} bytes`,
    targets: [] as readonly string[],
    cautions: [] as readonly string[],
    facts: {
      kind: "generic" as const,
      argumentsBytes,
      affectedFiles: 0,
      testFiles: 0,
      hiddenFiles: 0,
    },
  };
  let value: unknown;
  try {
    value = JSON.parse(argumentsJson);
  } catch {
    if (toolName === "apply_patch") {
      return freeformPatchPresentation(argumentsJson, argumentsBytes, generic);
    }
    return generic;
  }
  if (!isRecord(value)) {
    if (toolName === "apply_patch") {
      return freeformPatchPresentation(argumentsJson, argumentsBytes, generic);
    }
    return generic;
  }
  if (toolName === "edit_file" || toolName === "apply_patch" || toolName === "write_file") {
    const files = toolName === "edit_file" || toolName === "write_file"
      ? [value]
      : Array.isArray(value.files) ? value.files : [];
    const targets = new Set<string>();
    const valid = files.every((file) => {
      if (!isRecord(file) || typeof file.path !== "string" || !safePatchPath(file.path)) return false;
      targets.add(file.path);
      if (toolName === "apply_patch" && file.operation === "move") {
        if (typeof file.destination !== "string" || !safePatchPath(file.destination)) return false;
        targets.add(file.destination);
      }
      return true;
    });
    if (!valid || targets.size === 0) {
      if (toolName !== "apply_patch") return generic;
      return freeformPatchPresentation(argumentsJson, argumentsBytes, generic);
    }
    const paths = [...targets];
    const testFiles = paths.filter(isTestPath).length;
    return {
      summary: `${toolName} · ${paths.length} ${paths.length === 1 ? "file" : "files"}`,
      targets: Object.freeze(paths.slice(0, 20)),
      // Product copy is derived from the locale-neutral counts below.
      cautions: Object.freeze([]),
      facts: {
        kind: "apply-patch",
        argumentsBytes,
        affectedFiles: paths.length,
        testFiles,
        hiddenFiles: Math.max(0, paths.length - 20),
      },
    };
  }
  if (toolName === "run_command") {
    const argv = Array.isArray(value.argv) ? value.argv : [];
    const cwd = value.cwd === undefined ? "." : value.cwd;
    // Summaries must preserve the exact command rather than omit malformed
    // arguments or substitute a safer working directory for the actual one.
    if (argv.length === 0 || argv.length > 128
      || !argv.every((item): item is string => typeof item === "string" && safeArgument(item))
      || typeof cwd !== "string" || !safeTarget(cwd)) {
      return generic;
    }
    return {
      summary: `$ ${argv.map(shellDisplay).join(" ")}`,
      targets: Object.freeze([`cwd: ${cwd}`]),
      cautions: Object.freeze([]),
      facts: {
        kind: "run-command",
        argumentsBytes,
        affectedFiles: 0,
        testFiles: 0,
        hiddenFiles: 0,
      },
    };
  }
  return generic;
}

function freeformPatchPresentation(
  argumentsText: string,
  argumentsBytes: number,
  generic: {
    readonly summary: string;
    readonly targets: readonly string[];
    readonly cautions: readonly string[];
    readonly facts: ApprovalPresentationFacts;
  },
): {
  readonly summary: string;
  readonly targets: readonly string[];
  readonly cautions: readonly string[];
  readonly facts: ApprovalPresentationFacts;
} {
  const paths = canonicalPatchPaths(argumentsText);
  if (paths.length === 0) return generic;
  const testFiles = paths.filter(isTestPath).length;
  return {
    summary: `apply_patch · ${paths.length} ${paths.length === 1 ? "file" : "files"}`,
    targets: Object.freeze(paths.slice(0, 20)),
    cautions: Object.freeze([]),
    facts: {
      kind: "apply-patch",
      argumentsBytes,
      affectedFiles: paths.length,
      testFiles,
      hiddenFiles: Math.max(0, paths.length - 20),
    },
  };
}

/**
 * Extracts only canonical patch file headers for bounded review presentation.
 * The raw, digest-verified freeform text remains the authoritative diff.
 */
function canonicalPatchPaths(argumentsText: string): readonly string[] {
  if (!/^\*\*\* Begin Patch(?:\r?\n|$)/u.test(argumentsText)
    || !/\r?\n\*\*\* End Patch\s*$/u.test(argumentsText)) {
    return [];
  }
  const paths = new Set<string>();
  const header = /^\*\*\* (?:Update|Add|Delete) File: ([^\r\n]+)$/gmu;
  for (const match of argumentsText.matchAll(header)) {
    const path = match[1]?.trim() ?? "";
    if (!safePatchPath(path)) return [];
    paths.add(path);
  }
  const moves = /^\*\*\* Move to: ([^\r\n]+)$/gmu;
  for (const match of argumentsText.matchAll(moves)) {
    const path = match[1]?.trim() ?? "";
    if (!safePatchPath(path)) return [];
    paths.add(path);
  }
  return [...paths];
}

function isRecord(value: unknown): value is Readonly<Record<string, unknown>> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function hasExactKeys(
  value: Readonly<Record<string, unknown>>,
  expected: readonly string[],
): boolean {
  const actual = Object.keys(value).sort();
  const exact = [...expected].sort();
  return actual.length === exact.length
    && actual.every((key, index) => key === exact[index]);
}

function boundedDisplayField(
  value: Readonly<Record<string, unknown>>,
  field: string,
  maximum: number,
  emptyAllowed: boolean,
): string {
  const text = value[field];
  if (typeof text !== "string" || (!emptyAllowed && text.length === 0)
    || text.length > maximum
    || /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(text)) {
    throw new Error(`Approval receipt ${field} is not bounded display text`);
  }
  return text;
}

function safeTarget(value: string): boolean {
  return value.length > 0 && value.length <= 4_096
    && !/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(value);
}

function safePatchPath(value: string): boolean {
  return safeTarget(value)
    && !value.startsWith("/")
    && !value.split("/").some((part) => part.length === 0 || part === "." || part === "..")
    && value !== ".git"
    && !value.startsWith(".git/");
}

function safeArgument(value: string): boolean {
  return value.length <= 16_384 && !/[\u0000\r\n]/u.test(value)
    && !containsUnsafeDisplayCharacters(value);
}

function isTestPath(path: string): boolean {
  return /(^|\/)(test|tests|__tests__)(\/|$)/iu.test(path)
    || /(?:Test|Tests|Spec)\.[A-Za-z0-9]+$/u.test(path);
}

function shellDisplay(value: string): string {
  return /^[A-Za-z0-9_./:=@+-]+$/u.test(value) ? value : JSON.stringify(value);
}

function grantOfferFrom(
  data: Readonly<Record<string, JsonValue>>,
  field: string,
  expectedLifetime: "RUNTIME_SESSION",
): (ApprovalGrantOffer & { readonly lifetime: "RUNTIME_SESSION" }) | undefined;
function grantOfferFrom(
  data: Readonly<Record<string, JsonValue>>,
  field: string,
  expectedLifetime: "PROJECT",
): (ApprovalGrantOffer & { readonly lifetime: "PROJECT" }) | undefined;
function grantOfferFrom(
  data: Readonly<Record<string, JsonValue>>,
  field: string,
  expectedLifetime: "RUNTIME_SESSION" | "PROJECT",
): ApprovalGrantOffer | undefined {
  const grant = recordField(data, field);
  if (grant === undefined) return undefined;
  const scopeId = stringField(grant, "scopeId");
  const kind = stringField(grant, "kind");
  const label = stringField(grant, "label");
  const lifetime = stringField(grant, "lifetime");
  if (!/^grant_[a-f0-9]{32}$/u.test(scopeId)
    || (kind !== "TOOL" && kind !== "EXACT_CALL")
    || label.length === 0 || label.length > 512
    || /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(label)
    || lifetime !== expectedLifetime) {
    throw new Error(`Approval contains an invalid ${expectedLifetime} grant offer`);
  }
  return Object.freeze({ scopeId, kind, label, lifetime });
}

function stringField(record: Readonly<Record<string, JsonValue>>, key: string): string {
  const value = record[key];
  return typeof value === "string" ? value : "";
}

function recordField(
  record: Readonly<Record<string, JsonValue>>,
  key: string,
): Readonly<Record<string, JsonValue>> | undefined {
  const value = record[key];
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? value as Readonly<Record<string, JsonValue>>
    : undefined;
}
