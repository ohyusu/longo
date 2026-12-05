import type {
  AppEvent,
  DiffEntry,
  JsonValue,
  WorkspaceDiffResult,
} from "../../protocol/generated/app-protocol.js";
import {
  parseApprovalReceipt,
  type ApprovalReceiptEvidence,
} from "./approval-evidence.js";

import { isIsoInstant } from "./protocol-value-validation.js";

export type TerminalDeliveryStatus = "COMPLETED" | "ANSWERED" | "PARTIAL" | "UNKNOWN" | "CANCELLED" | "FAILED";
export type TerminalVerificationRelation = "NONE" | "CURRENT" | "STALE" | "UNKNOWN";
export type TerminalVerificationAttemptOutcome = "PASSED" | "FAILED" | "NOT_ACCEPTED" | "UNKNOWN";
export type TerminalDiffState = "COMPLETE" | "PARTIAL" | "UNAVAILABLE";

export interface TerminalVerificationAttempt {
  readonly toolCallId: string;
  readonly command: string;
  readonly commandTruncated: boolean;
  readonly outcome: TerminalVerificationAttemptOutcome;
  readonly exitCode?: number;
  readonly durationMillis: number;
  readonly kind: string;
  readonly commandDigest: string;
  readonly reasonCode: string;
  readonly explanation: string;
  readonly artifactUris: readonly string[];
}

export interface TerminalVerificationEvidence {
  readonly required: boolean;
  readonly relation: TerminalVerificationRelation;
  readonly kind: string;
  readonly commandDigest: string;
  readonly workspaceDigest: string;
  readonly currentWorkspaceDigest: string;
  readonly scopeComplete: boolean;
  readonly evidenceComplete: boolean;
  readonly admitted: boolean;
  readonly attempts: readonly TerminalVerificationAttempt[];
}

export interface TerminalCommandOccurrenceEvidence {
  readonly mechanism: string;
  readonly toolCallId?: string;
  readonly exitCode?: number;
  readonly settlementStage?: string;
  readonly boundary?: string;
  readonly networkBoundary?: string;
  readonly filesystemBoundary?: string;
  readonly workspaceBinding?: string;
  readonly backendCleanup?: string;
  readonly launchStatus?: string;
  readonly runtimeFamily?: string;
  readonly platform?: string;
  readonly workspacePath?: string;
}

export interface TerminalExecutionEvidence {
  readonly workspaceAuthority: "READ_ONLY" | "WORKSPACE_WRITE";
  readonly commandOccurrences: readonly TerminalCommandOccurrenceEvidence[];
  readonly complete: boolean;
}

export interface ProviderContextProjectionEvidence {
  readonly revision: string;
  readonly status: string;
  readonly reason: string;
  readonly inputMessages: number;
  readonly outputMessages: number;
  readonly projectedToolResults: number;
  readonly inputTokenEstimate: string;
  readonly outputTokenEstimate: string;
  readonly savedTokenEstimate: string;
  readonly inputSha256: string;
  readonly outputSha256: string;
  readonly sourceRefCount: number;
  readonly sourceRefsTruncated: boolean;
}

/** Content-free evidence for one exact Provider occurrence. */
export interface ProviderCallEvidence {
  readonly call: number;
  readonly modelId: string;
  readonly runId: string;
  readonly turnId: string;
  readonly purpose: string;
  readonly outcome: "SETTLED" | "UNSETTLED";
  readonly terminationKind: NonNullable<TerminalUsageEvidence["latestCallTerminationKind"]>;
  readonly failureCode: string;
  readonly emittedEvent: boolean;
  readonly providerResponseObserved: boolean;
  readonly cancellationRequested: boolean;
  readonly normalized: boolean;
  readonly inputTokens: string;
  readonly cacheReadInputTokens: string;
  readonly cacheWriteInputTokens: string;
  readonly outputTokens: string;
  readonly reasoningOutputTokens: string;
  readonly inputTokensReported: boolean;
  readonly cacheReadInputTokensReported: boolean;
  readonly cacheWriteInputTokensReported: boolean;
  readonly outputTokensReported: boolean;
  readonly reasoningOutputTokensReported: boolean;
  readonly firstEventMillisReported: boolean;
  readonly firstEventMillis?: number;
  readonly completionMillis: number;
  readonly requestShape: "INITIAL" | "APPEND_ONLY" | "CHANGED";
  readonly requestShapeChangeReasons: readonly string[];
  readonly commonPrefixMessages: number;
  readonly requestMessages: number;
  readonly contextManifestDigest: string;
  readonly contextManifestSources: readonly string[];
  readonly contextManifestMessages: number;
  readonly contextManifestContextMessages: number;
  readonly contextManifestProjectionTaggedMessages: number;
  readonly contextManifestToolDefinitions: number;
  readonly contextProjectionCount: number;
  readonly contextProjections: readonly ProviderContextProjectionEvidence[];
  readonly estimatedCost?: string;
  readonly estimatedCostCurrency?: string;
  readonly estimatedCostComplete?: boolean;
  readonly estimatedPricingCatalogRevision?: string;
  readonly estimatedPricingSource?: string;
  readonly estimatedPricingRateBand?: PricingRateBand;
  readonly estimatedPricingRatedAt?: string;
}

export interface AuxiliaryProviderUsageEvidence {
  readonly purpose: "session-title";
  readonly status:
    | "NOT_STARTED"
    | "QUEUED"
    | "IN_FLIGHT"
    | "SETTLED"
    | "UNSETTLED"
    | "SKIPPED"
    | "FAILED_BEFORE_DISPATCH";
  readonly includedInRunTotals: false;
  readonly modelId: string;
  readonly providerCalls: number;
  readonly settledProviderCalls: number;
  readonly unsettledProviderCalls: number;
  readonly inputTokens: string;
  readonly cacheReadInputTokens: string;
  readonly cacheWriteInputTokens: string;
  readonly outputTokens: string;
  readonly reasoningOutputTokens: string;
  readonly inputTokensReported: boolean;
  readonly cacheReadInputTokensReported: boolean;
  readonly cacheWriteInputTokensReported: boolean;
  readonly outputTokensReported: boolean;
  readonly reasoningOutputTokensReported: boolean;
  readonly terminationKind: NonNullable<TerminalUsageEvidence["latestCallTerminationKind"]>;
  readonly failureCode: string;
  readonly estimatedCost?: string;
  readonly estimatedCostCurrency?: string;
  readonly estimatedCostComplete?: boolean;
  readonly estimatedPricingCatalogRevision?: string;
  readonly estimatedPricingSource?: string;
  readonly estimatedPricingRateBand?: PricingRateBand;
  readonly estimatedPricingRatedAt?: string;
}

export interface TerminalUsageEvidence {
  /** Java long values remain decimal strings so the Renderer never rounds them. */
  readonly inputTokens: string;
  readonly outputTokens: string;
  readonly cost: string;
  readonly inputTokensReported: boolean;
  readonly outputTokensReported: boolean;
  readonly costReported: boolean;
  readonly complete: boolean;
  /** Product-owned Provider details are present in restart-safe evidence. */
  readonly cacheReadInputTokens?: string;
  readonly cacheWriteInputTokens?: string;
  readonly reasoningOutputTokens?: string;
  readonly estimatedCost?: string;
  readonly estimatedCostCurrency?: string;
  readonly estimatedCostComplete?: boolean;
  readonly pricingCatalogRevision?: string;
  readonly pricingSource?: string;
  readonly pricingRateBand?: PricingRateBand;
  readonly pricingRatedAt?: string;
  readonly contextWindowTokens?: string;
  readonly contextWindowMode?: "UNKNOWN" | "SHARED" | "INDEPENDENT";
  readonly promptCacheMode?: "UNKNOWN" | "NONE" | "AUTOMATIC_PREFIX" | "EXPLICIT_BREAKPOINTS" | "KEYED_PREFIX";
  readonly toolInputModes?: readonly ToolInputModeEvidence[];
  readonly cacheReadInputTokensReported?: boolean;
  readonly cacheWriteInputTokensReported?: boolean;
  readonly reasoningOutputTokensReported?: boolean;
  readonly latestCallSettled?: boolean;
  readonly latestCallTerminationKind?:
    | "UNOBSERVED"
    | "COMPLETED"
    | "MODEL_KNOWN_FAILURE"
    | "MODEL_OUTCOME_UNKNOWN"
    | "NULL_RESPONSE"
    | "CALLER_CANCELLED"
    | "STAGE_CANCELLED"
    | "UNCLASSIFIED_FAILURE";
  readonly latestCallFailureCode?: string;
  readonly latestCallEmittedEvent?: boolean;
  readonly latestCallProviderResponseObserved?: boolean;
  readonly latestCallCancellationRequested?: boolean;
  readonly latestInputTokens?: string;
  readonly latestCacheReadInputTokens?: string;
  readonly latestCacheWriteInputTokens?: string;
  readonly latestOutputTokens?: string;
  readonly latestReasoningOutputTokens?: string;
  readonly latestInputTokensReported?: boolean;
  readonly latestCacheReadInputTokensReported?: boolean;
  readonly latestCacheWriteInputTokensReported?: boolean;
  readonly latestOutputTokensReported?: boolean;
  readonly latestReasoningOutputTokensReported?: boolean;
  readonly providerCalls?: number;
  readonly settledProviderCalls?: number;
  readonly unsettledProviderCalls?: number;
  readonly providerNormalizationFailures?: number;
  readonly providerRetryAttempts?: number;
  readonly providerRetryScheduledAttempts?: number;
  /** Planned delay across admitted waits, not elapsed request duration. */
  readonly providerRetryBackoffMillis?: string;
  readonly providerRetryFailureCodes?: readonly string[];
  readonly requestTransitions?: number;
  readonly appendOnlyRequestTransitions?: number;
  readonly requestShapeChanges?: number;
  readonly requestShapeChangeReasons?: readonly string[];
  readonly latestContextManifestDigest?: string;
  readonly latestContextManifestSources?: readonly string[];
  readonly latestContextManifestMessages?: number;
  readonly latestContextManifestContextMessages?: number;
  readonly latestContextManifestProjectionTaggedMessages?: number;
  readonly latestContextManifestToolDefinitions?: number;
  readonly contextProjectionDecisions?: number;
  readonly contextProjectionApplications?: number;
  readonly projectedToolResults?: number;
  readonly contextProjectionInputTokenEstimate?: string;
  readonly contextProjectionOutputTokenEstimate?: string;
  readonly contextProjectionSavedTokenEstimate?: string;
  readonly contextProjectionSourceRefsTruncated?: boolean;
  readonly latestContextProjectionInputSha256?: string;
  readonly latestContextProjectionOutputSha256?: string;
  readonly firstEventP95Millis?: number;
  readonly completionP95Millis?: number;
  readonly providerCallEvidenceLimit?: number;
  readonly providerCallEvidenceOmitted?: number;
  readonly providerCallEvidenceComplete?: boolean;
  readonly providerCallEvidence?: readonly ProviderCallEvidence[];
  readonly auxiliaryProviderUsage?: readonly AuxiliaryProviderUsageEvidence[];
}

export type ToolInputModeEvidence =
  | "JSON_SCHEMA"
  | "FREEFORM_TEXT"
  | "LARK_GRAMMAR"
  | "REGEX_GRAMMAR";

export type PricingRateBand = "" | "peak" | "off_peak" | "mixed";

export interface TerminalArtifactEvidence {
  readonly uri: string;
  readonly stream: "stdout" | "stderr" | "diff";
  /** Exact Java-owned producer identity; empty only for run-level artifacts such as Diff. */
  readonly toolCallId: string;
  readonly digest: string;
  readonly sizeBytes: number;
  readonly truncated: boolean;
}

export interface TerminalDeliveryEvidenceSeed {
  readonly runId: string;
  readonly status: TerminalDeliveryStatus;
  readonly reasonCode: string;
  readonly explanation: string;
  readonly runtimeTermination: string;
  readonly eventProjectionComplete: boolean;
  readonly changeCount: number;
  readonly changeEvidenceTruncated: boolean;
  readonly verification: TerminalVerificationEvidence;
  readonly execution: TerminalExecutionEvidence;
  readonly usage: TerminalUsageEvidence;
  readonly artifacts: readonly TerminalArtifactEvidence[];
  readonly approvalReceipts: readonly ApprovalReceiptEvidence[];
}

export interface TerminalDeliveryEvidence extends TerminalDeliveryEvidenceSeed {
  readonly changeEntries: readonly DiffEntry[];
  readonly diffState: TerminalDiffState;
  readonly diffDiagnostic: string;
}

/**
 * Parses the Java-owned product outcome from a terminal run event. A sparse
 * projection-failure event has no status and therefore no product evidence;
 * malformed product evidence is rejected instead of being rendered as proof.
 */
export function parseTerminalDeliveryEvidence(
  event: AppEvent,
): TerminalDeliveryEvidenceSeed | undefined {
  const rawStatus = event.data.status;
  if (rawStatus === undefined) return undefined;
  if (event.type !== "run/completed" && event.type !== "run/failed") {
    throw new Error("Delivery evidence is only valid on a terminal run event");
  }
  const status = deliveryStatus(rawStatus);
  const verification = verificationEvidence(requiredRecord(event.data, "verification"));
  const execution = executionEvidence(requiredRecord(event.data, "execution"));
  const usage = parseTerminalUsageEvidence(requiredRecord(event.data, "usage"));
  const artifacts = artifactEvidence(event.data.artifacts);
  const approvalReceipts = approvalReceiptEvidence(
    event.data.approvalReceipts,
    event,
  );
  const changeCount = requiredInteger(event.data, "changeCount", 4_096);
  const changeEvidenceTruncated = requiredBoolean(event.data, "changeEvidenceTruncated");
  const runtimeTermination = requiredText(event.data, "runtimeTermination", 128);

  if ((runtimeTermination === "COMPLETED")
    !== (event.type === "run/completed")) {
    throw new Error("Runtime termination disagrees with the terminal event type");
  }
  if (verification.admitted !== (verification.required
    && verification.relation === "CURRENT"
    && verification.scopeComplete
    && verification.evidenceComplete)) {
    throw new Error("Delivery verification admission is internally inconsistent");
  }
  if (status === "COMPLETED"
    && (runtimeTermination !== "COMPLETED"
      || (!changeEvidenceTruncated && changeCount === 0)
      || !verification.admitted)) {
    throw new Error("COMPLETED delivery evidence lacks a change or current verification");
  }
  if (status === "ANSWERED"
    && (runtimeTermination !== "COMPLETED"
      || changeCount !== 0
      || changeEvidenceTruncated
      || verification.required
      || verification.relation !== "NONE"
      || verification.kind !== "NONE"
      || verification.commandDigest.length !== 0
      || verification.workspaceDigest.length !== 0
      || !verification.scopeComplete
      || !verification.evidenceComplete
      || verification.admitted)) {
    throw new Error("ANSWERED evidence lacks a complete non-delivery no-change proof");
  }
  if (execution.workspaceAuthority !== "WORKSPACE_WRITE") {
    throw new Error("Delivery evidence was not produced with workspace-write authority");
  }
  if ((status === "COMPLETED" || status === "ANSWERED")
    && !execution.complete) {
    throw new Error("Successful delivery lacks complete command occurrence evidence");
  }

  return Object.freeze({
    runId: event.runId,
    status,
    reasonCode: requiredText(event.data, "reasonCode", 256),
    explanation: requiredText(event.data, "explanation", 8_192),
    runtimeTermination,
    eventProjectionComplete: requiredBoolean(event.data, "eventProjectionComplete"),
    changeCount,
    changeEvidenceTruncated,
    verification,
    execution,
    usage,
    artifacts,
    approvalReceipts,
  });
}

function approvalReceiptEvidence(
  value: JsonValue | undefined,
  event: Pick<AppEvent, "sessionId" | "runId">,
): readonly ApprovalReceiptEvidence[] {
  if (!Array.isArray(value) || value.length > 1_024) {
    throw new Error("Approval receipts are not a bounded array");
  }
  const identities = new Set<string>();
  return Object.freeze(value.map((candidate) => {
    const receipt = parseApprovalReceipt(candidate);
    if (receipt.sessionId !== event.sessionId || receipt.runId !== event.runId
      || identities.has(receipt.approvalId)) {
      throw new Error("Approval receipts disagree with their terminal Run");
    }
    identities.add(receipt.approvalId);
    return receipt;
  }));
}

/** Cross-checks the separately queried immutable path page with terminal facts. */
export function attachWorkspaceDiff(
  seed: TerminalDeliveryEvidenceSeed,
  result: WorkspaceDiffResult,
): TerminalDeliveryEvidence {
  if (result.runId !== seed.runId
    || result.cursor !== 0
    || result.totalEntries !== seed.changeCount
    || result.truncated !== seed.changeEvidenceTruncated) {
    throw new Error("Workspace path evidence disagrees with the terminal outcome");
  }
  let previous: string | undefined;
  for (const entry of result.entries) {
    if (previous !== undefined && previous >= entry.path) {
      throw new Error("Workspace path evidence is not unique and sorted");
    }
    previous = entry.path;
  }
  const complete = result.nextCursor === -1 && !result.truncated;
  return Object.freeze({
    ...seed,
    changeEntries: Object.freeze([...result.entries]),
    diffState: complete ? "COMPLETE" : "PARTIAL",
    diffDiagnostic: complete
      ? ""
      : result.nextCursor >= 0
        ? `Showing ${result.entries.length} of ${result.totalEntries} exact changed paths from the bounded terminal page`
        : "Changed-path evidence reached its Runtime capture bound",
  });
}

/** Keeps product status visible while making a failed optional path query explicit. */
export function unavailableWorkspaceDiff(
  seed: TerminalDeliveryEvidenceSeed,
  diagnostic: string,
): TerminalDeliveryEvidence {
  const bounded = diagnostic.replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/gu, " ").trim().slice(0, 512);
  return Object.freeze({
    ...seed,
    changeEntries: Object.freeze([]),
    diffState: "UNAVAILABLE",
    diffDiagnostic: bounded || "Changed-path evidence is unavailable",
  });
}

function verificationEvidence(
  value: Readonly<Record<string, JsonValue>>,
): TerminalVerificationEvidence {
  const relation = requiredText(value, "relation", 64);
  if (relation !== "NONE" && relation !== "CURRENT"
    && relation !== "STALE" && relation !== "UNKNOWN") {
    throw new Error("Delivery verification relation is invalid");
  }
  return Object.freeze({
    required: requiredBoolean(value, "required"),
    relation,
    kind: requiredText(value, "kind", 128),
    commandDigest: optionalSha256(value, "commandDigest"),
    workspaceDigest: optionalSha256(value, "workspaceDigest"),
    currentWorkspaceDigest: optionalSha256(value, "currentWorkspaceDigest"),
    scopeComplete: requiredBoolean(value, "scopeComplete"),
    evidenceComplete: requiredBoolean(value, "evidenceComplete"),
    admitted: requiredBoolean(value, "admitted"),
    attempts: verificationAttempts(value.attempts),
  });
}

function verificationAttempts(value: JsonValue | undefined): readonly TerminalVerificationAttempt[] {
  if (!Array.isArray(value) || value.length > 16) {
    throw new Error("Verification attempts are not a bounded array");
  }
  const toolCalls = new Set<string>();
  return Object.freeze(value.map((candidate) => {
    if (!isRecord(candidate)) throw new Error("Verification attempt is not an object");
    const toolCallId = requiredText(candidate, "toolCallId", 256);
    if (toolCalls.has(toolCallId)) throw new Error("Verification attempts repeat a tool call");
    toolCalls.add(toolCallId);
    const outcome = requiredText(candidate, "outcome", 32);
    if (outcome !== "PASSED" && outcome !== "FAILED"
      && outcome !== "NOT_ACCEPTED" && outcome !== "UNKNOWN") {
      throw new Error("Verification attempt outcome is invalid");
    }
    const exitCodeKnown = requiredBoolean(candidate, "exitCodeKnown");
    const exitCode = candidate.exitCode;
    if (typeof exitCode !== "number" || !Number.isInteger(exitCode)
      || exitCode < -2_147_483_648 || exitCode > 2_147_483_647) {
      throw new Error("Verification exit code must be a signed 32-bit integer");
    }
    if (!exitCodeKnown && exitCode !== 0) {
      throw new Error("Unknown verification exit code must use the zero placeholder");
    }
    if (outcome === "PASSED" && (!exitCodeKnown || exitCode !== 0)) {
      throw new Error("Passed verification must have a successful exit code");
    }
    const artifactUris = verificationArtifactUris(candidate.artifactUris);
    return Object.freeze({
      toolCallId,
      command: requiredText(candidate, "command", 8_192),
      commandTruncated: requiredBoolean(candidate, "commandTruncated"),
      outcome,
      ...(exitCodeKnown ? { exitCode } : {}),
      durationMillis: requiredInteger(candidate, "durationMillis", Number.MAX_SAFE_INTEGER),
      kind: requiredText(candidate, "kind", 128),
      commandDigest: optionalSha256(candidate, "commandDigest"),
      reasonCode: requiredText(candidate, "reasonCode", 128),
      explanation: requiredText(candidate, "explanation", 1_024),
      artifactUris,
    });
  }));
}

function verificationArtifactUris(value: JsonValue | undefined): readonly string[] {
  if (!Array.isArray(value) || value.length > 2) {
    throw new Error("Verification artifact references are not a bounded array");
  }
  const uris = value.map((candidate) => {
    if (typeof candidate !== "string" || !/^artifact:\/\/[a-f0-9]{32}$/u.test(candidate)) {
      throw new Error("Verification artifact identity is invalid");
    }
    return candidate;
  });
  if (new Set(uris).size !== uris.length) {
    throw new Error("Verification artifact references contain duplicates");
  }
  return Object.freeze(uris);
}

function executionEvidence(
  value: Readonly<Record<string, JsonValue>>,
): TerminalExecutionEvidence {
  const workspaceAuthority = requiredText(value, "workspaceAuthority", 32);
  if (workspaceAuthority !== "READ_ONLY" && workspaceAuthority !== "WORKSPACE_WRITE") {
    throw new Error("Execution workspace authority is invalid");
  }
  const rawOccurrences = value.commandOccurrences;
  if (!Array.isArray(rawOccurrences) || rawOccurrences.length > 4_096) {
    throw new Error("Execution command occurrences are not a bounded array");
  }
  const commandOccurrences = rawOccurrences.map((candidate) => {
    if (!isRecord(candidate)) throw new Error("Command occurrence evidence must be an object");
    const settlement = candidate.settlement;
    return Object.freeze({
      mechanism: requiredText(candidate, "mechanism", 128),
      ...(candidate.toolCallId === undefined || candidate.toolCallId === "" ? {} : {
        toolCallId: requiredText(candidate, "toolCallId", 256),
      }),
      ...(candidate.exitCode === undefined ? {} : {
        exitCode: observedProcessExitCode(candidate.exitCode),
      }),
      ...(isRecord(settlement) && settlement.stage !== undefined ? {
        settlementStage: requiredText(settlement, "stage", 128),
      } : {}),
      ...optionalOccurrenceText(candidate, "boundary"),
      ...optionalOccurrenceText(candidate, "networkBoundary"),
      ...optionalOccurrenceText(candidate, "filesystemBoundary"),
      ...optionalOccurrenceText(candidate, "workspaceBinding"),
      ...optionalOccurrenceText(candidate, "backendCleanup"),
      ...optionalOccurrenceText(candidate, "launchStatus"),
      ...optionalOccurrenceText(candidate, "runtimeFamily"),
      ...optionalOccurrenceText(candidate, "platform"),
      ...optionalOccurrenceText(candidate, "workspacePath"),
    });
  });
  return Object.freeze({
    workspaceAuthority,
    commandOccurrences: Object.freeze(commandOccurrences),
    complete: requiredBoolean(value, "complete"),
  });
}

function observedProcessExitCode(value: JsonValue): number {
  // Process.exitValue is a signed Java int. The host reserves -1 for an unobserved exit.
  if (typeof value !== "number" || !Number.isInteger(value) || value === -1
    || value < -2_147_483_648 || value > 2_147_483_647) {
    throw new Error("exitCode must be an observed signed process exit");
  }
  return value;
}

function optionalOccurrenceText(
  value: Readonly<Record<string, JsonValue>>,
  key: keyof Omit<TerminalCommandOccurrenceEvidence, "mechanism">,
): Readonly<Record<string, string>> {
  if (value[key] === undefined) return Object.freeze({});
  return Object.freeze({ [key]: requiredText(value, key, 512) });
}

/**
 * Parses the complete Java-owned terminal usage envelope. The same parser is
 * shared by live terminal waits and restart-safe delivery evidence so Provider
 * details cannot disappear at one client boundary.
 */
export function parseTerminalUsageEvidence(
  value: Readonly<Record<string, JsonValue>>,
): TerminalUsageEvidence {
  const inputTokens = unsignedLongText(value, "inputTokens");
  const outputTokens = unsignedLongText(value, "outputTokens");
  const cost = nonNegativeDecimalText(value, "cost");
  const inputTokensReported = requiredBoolean(value, "inputTokensReported");
  const outputTokensReported = requiredBoolean(value, "outputTokensReported");
  const costReported = requiredBoolean(value, "costReported");
  const complete = requiredBoolean(value, "complete");
  if (complete !== (inputTokensReported && outputTokensReported && costReported)) {
    throw new Error("Delivery usage completeness is internally inconsistent");
  }
  const providerDetails = value.providerCalls === undefined ? {} : providerUsageEvidence(value);
  return Object.freeze({
    inputTokens,
    outputTokens,
    cost,
    inputTokensReported,
    outputTokensReported,
    costReported,
    complete,
    ...providerDetails,
  });
}

function providerUsageEvidence(value: Readonly<Record<string, JsonValue>>) {
  validateLatestEstimatedPricing(value);
  const details = {
    cacheReadInputTokens: unsignedLongText(value, "cacheReadInputTokens"),
    cacheWriteInputTokens: unsignedLongText(value, "cacheWriteInputTokens"),
    reasoningOutputTokens: unsignedLongText(value, "reasoningOutputTokens"),
    ...(value.estimatedCost === undefined ? {} : {
      estimatedCost: nonNegativeDecimalText(value, "estimatedCost"),
      estimatedCostCurrency: requiredText(value, "estimatedCostCurrency", 8),
      estimatedCostComplete: requiredBoolean(value, "estimatedCostComplete"),
      pricingCatalogRevision: requiredText(value, "estimatedPricingCatalogRevision", 96),
      pricingSource: requiredHttpsUrl(value, "estimatedPricingSource"),
      ...providerPricingOccurrence(value),
    }),
    contextWindowTokens: unsignedLongText(value, "contextWindowTokens"),
    contextWindowMode: contextWindowMode(value, "contextWindowMode"),
    promptCacheMode: promptCacheMode(value, "promptCacheMode"),
    ...(value.toolInputModes === undefined ? {} : {
      toolInputModes: toolInputModes(value.toolInputModes),
    }),
    cacheReadInputTokensReported: requiredBoolean(value, "cacheReadInputTokensReported"),
    cacheWriteInputTokensReported: requiredBoolean(value, "cacheWriteInputTokensReported"),
    reasoningOutputTokensReported: requiredBoolean(value, "reasoningOutputTokensReported"),
    latestCallSettled: requiredBoolean(value, "latestCallSettled"),
    ...(value.latestCallTerminationKind === undefined ? {} : providerTerminationEvidence(value)),
    latestInputTokens: unsignedLongText(value, "latestInputTokens"),
    latestCacheReadInputTokens: unsignedLongText(value, "latestCacheReadInputTokens"),
    latestCacheWriteInputTokens: unsignedLongText(value, "latestCacheWriteInputTokens"),
    latestOutputTokens: unsignedLongText(value, "latestOutputTokens"),
    latestReasoningOutputTokens: unsignedLongText(value, "latestReasoningOutputTokens"),
    latestInputTokensReported: requiredBoolean(value, "latestInputTokensReported"),
    latestCacheReadInputTokensReported: requiredBoolean(value, "latestCacheReadInputTokensReported"),
    latestCacheWriteInputTokensReported: requiredBoolean(value, "latestCacheWriteInputTokensReported"),
    latestOutputTokensReported: requiredBoolean(value, "latestOutputTokensReported"),
    latestReasoningOutputTokensReported: requiredBoolean(value, "latestReasoningOutputTokensReported"),
    providerCalls: requiredInteger(value, "providerCalls", Number.MAX_SAFE_INTEGER),
    settledProviderCalls: requiredInteger(value, "settledProviderCalls", Number.MAX_SAFE_INTEGER),
    unsettledProviderCalls: requiredInteger(value, "unsettledProviderCalls", Number.MAX_SAFE_INTEGER),
    providerNormalizationFailures: requiredInteger(
      value,
      "providerNormalizationFailures",
      Number.MAX_SAFE_INTEGER,
    ),
    ...providerRetryUsageEvidence(value),
    requestTransitions: requiredInteger(value, "requestTransitions", Number.MAX_SAFE_INTEGER),
    appendOnlyRequestTransitions: requiredInteger(
      value,
      "appendOnlyRequestTransitions",
      Number.MAX_SAFE_INTEGER,
    ),
    requestShapeChanges: requiredInteger(value, "requestShapeChanges", Number.MAX_SAFE_INTEGER),
    requestShapeChangeReasons: requestShapeReasons(value.requestShapeChangeReasons),
    ...(value.latestContextManifestDigest === undefined ? {} : contextManifestUsageEvidence(value)),
    ...(value.contextProjectionDecisions === undefined ? {} : contextProjectionUsageEvidence(value)),
    ...providerCallEvidence(value),
    ...(value.firstEventP95Millis === undefined ? {} : {
      firstEventP95Millis: requiredInteger(value, "firstEventP95Millis", Number.MAX_SAFE_INTEGER),
    }),
    ...(value.completionP95Millis === undefined ? {} : {
      completionP95Millis: requiredInteger(value, "completionP95Millis", Number.MAX_SAFE_INTEGER),
    }),
    ...(value.auxiliaryProviderUsage === undefined ? {} : {
      auxiliaryProviderUsage: auxiliaryProviderUsage(value.auxiliaryProviderUsage),
    }),
  };
  if (details.settledProviderCalls + details.unsettledProviderCalls !== details.providerCalls
      || details.providerNormalizationFailures > details.unsettledProviderCalls
      || (details.providerCalls === 0 && details.latestCallSettled)
      || details.appendOnlyRequestTransitions + details.requestShapeChanges !== details.requestTransitions
      || details.requestTransitions > Math.max(0, details.providerCalls - 1)
      || (details.requestShapeChanges === 0) !== (details.requestShapeChangeReasons.length === 0)) {
    throw new Error("Provider request-shape evidence is internally inconsistent");
  }
  if ((details.contextWindowTokens === "0") !== (details.contextWindowMode === "UNKNOWN")) {
    throw new Error("Provider context-window evidence is internally inconsistent");
  }
  const aggregateInput = BigInt(unsignedLongText(value, "inputTokens"));
  const aggregateOutput = BigInt(unsignedLongText(value, "outputTokens"));
  const aggregateCacheRead = BigInt(details.cacheReadInputTokens);
  const aggregateCacheWrite = BigInt(details.cacheWriteInputTokens);
  const aggregateReasoning = BigInt(details.reasoningOutputTokens);
  const latestInput = BigInt(details.latestInputTokens);
  const latestCacheRead = BigInt(details.latestCacheReadInputTokens);
  const latestCacheWrite = BigInt(details.latestCacheWriteInputTokens);
  const latestOutput = BigInt(details.latestOutputTokens);
  const latestReasoning = BigInt(details.latestReasoningOutputTokens);
  if ((requiredBoolean(value, "inputTokensReported")
        && details.cacheReadInputTokensReported
        && aggregateCacheRead > aggregateInput)
      || (requiredBoolean(value, "inputTokensReported")
        && details.cacheWriteInputTokensReported
        && aggregateCacheWrite > aggregateInput)
      || (requiredBoolean(value, "inputTokensReported")
        && details.cacheReadInputTokensReported
        && details.cacheWriteInputTokensReported
        && aggregateCacheRead + aggregateCacheWrite > aggregateInput)
      || (requiredBoolean(value, "outputTokensReported")
        && details.reasoningOutputTokensReported
        && aggregateReasoning > aggregateOutput)
      || (details.latestInputTokensReported
        && details.latestCacheReadInputTokensReported
        && latestCacheRead > latestInput)
      || (details.latestInputTokensReported
        && details.latestCacheWriteInputTokensReported
        && latestCacheWrite > latestInput)
      || (details.latestInputTokensReported
        && details.latestCacheReadInputTokensReported
        && details.latestCacheWriteInputTokensReported
        && latestCacheRead + latestCacheWrite > latestInput)
      || (details.latestOutputTokensReported
        && details.latestReasoningOutputTokensReported
        && latestReasoning > latestOutput)
      || (requiredBoolean(value, "inputTokensReported") && latestInput > aggregateInput)
      || (details.cacheReadInputTokensReported && latestCacheRead > aggregateCacheRead)
      || (details.cacheWriteInputTokensReported && latestCacheWrite > aggregateCacheWrite)
      || (requiredBoolean(value, "outputTokensReported") && latestOutput > aggregateOutput)
      || (details.reasoningOutputTokensReported && latestReasoning > aggregateReasoning)) {
    throw new Error("Provider token usage evidence is internally inconsistent");
  }
  const latestModelFailure = details.latestCallTerminationKind === "MODEL_KNOWN_FAILURE"
    || details.latestCallTerminationKind === "MODEL_OUTCOME_UNKNOWN";
  if (!details.latestCallSettled && (
      (!latestModelFailure && (details.latestInputTokens !== "0" || details.latestOutputTokens !== "0"
        || details.latestInputTokensReported || details.latestOutputTokensReported))
      || details.latestCacheReadInputTokens !== "0" || details.latestCacheWriteInputTokens !== "0"
      || details.latestReasoningOutputTokens !== "0"
      || details.latestCacheReadInputTokensReported || details.latestCacheWriteInputTokensReported
      || details.latestReasoningOutputTokensReported)) {
    throw new Error("Unsettled latest Provider usage requires explicit model-failure totals");
  }
  if (!details.latestCallSettled && value.latestEstimatedCost !== undefined
      && (details.providerCalls === 0
        || (value.latestEstimatedCostComplete === true
          && (!details.latestInputTokensReported || !details.latestOutputTokensReported))
        || (value.latestEstimatedCostComplete !== true
          && !/^0(?:\.0+)?$/u.test(String(value.latestEstimatedCost))))) {
    throw new Error("Unsettled latest Provider estimated cost is inconsistent with reported usage");
  }
  if (details.latestCallTerminationKind !== undefined) {
    const latestFailureCode = details.latestCallFailureCode ?? "";
    if ((details.providerCalls === 0) !== (details.latestCallTerminationKind === "UNOBSERVED")
      || (details.latestCallSettled) !== (details.latestCallTerminationKind === "COMPLETED")
      || (details.latestCallSettled && latestFailureCode.length > 0)
      || (!details.latestCallSettled && details.providerCalls > 0 && latestFailureCode.length === 0)) {
      throw new Error("Provider termination evidence is internally inconsistent");
    }
  }
  return Object.freeze(details);
}

function auxiliaryProviderUsage(value: JsonValue): readonly AuxiliaryProviderUsageEvidence[] {
  if (!Array.isArray(value) || value.length > 8) {
    throw new Error("Auxiliary Provider usage must be a bounded array");
  }
  const entries = value.map((candidate) => auxiliaryProviderUsageEntry(candidate));
  if (new Set(entries.map((entry) => entry.purpose)).size !== entries.length) {
    throw new Error("Auxiliary Provider usage purposes must be unique");
  }
  return Object.freeze(entries);
}

function auxiliaryProviderUsageEntry(candidate: JsonValue): AuxiliaryProviderUsageEvidence {
  if (!isRecord(candidate)) throw new Error("Auxiliary Provider usage must be an object");
  const purpose = requiredText(candidate, "purpose", 64);
  if (purpose !== "session-title") throw new Error("Auxiliary Provider usage purpose is unsupported");
  const status = requiredText(candidate, "status", 32) as AuxiliaryProviderUsageEvidence["status"];
  const statuses = new Set<AuxiliaryProviderUsageEvidence["status"]>([
    "NOT_STARTED", "QUEUED", "IN_FLIGHT", "SETTLED", "UNSETTLED", "SKIPPED",
    "FAILED_BEFORE_DISPATCH",
  ]);
  const includedInRunTotals = requiredBoolean(candidate, "includedInRunTotals");
  const providerCalls = requiredInteger(candidate, "providerCalls", 1);
  const settledProviderCalls = requiredInteger(candidate, "settledProviderCalls", 1);
  const unsettledProviderCalls = requiredInteger(candidate, "unsettledProviderCalls", 1);
  const inputTokens = unsignedLongText(candidate, "inputTokens");
  const cacheReadInputTokens = unsignedLongText(candidate, "cacheReadInputTokens");
  const cacheWriteInputTokens = unsignedLongText(candidate, "cacheWriteInputTokens");
  const outputTokens = unsignedLongText(candidate, "outputTokens");
  const reasoningOutputTokens = unsignedLongText(candidate, "reasoningOutputTokens");
  const inputTokensReported = requiredBoolean(candidate, "inputTokensReported");
  const cacheReadInputTokensReported = requiredBoolean(candidate, "cacheReadInputTokensReported");
  const cacheWriteInputTokensReported = requiredBoolean(candidate, "cacheWriteInputTokensReported");
  const outputTokensReported = requiredBoolean(candidate, "outputTokensReported");
  const reasoningOutputTokensReported = requiredBoolean(candidate, "reasoningOutputTokensReported");
  const terminationKind = providerTerminationKind(candidate, "terminationKind");
  const failureCode = boundedString(candidate, "failureCode", 128);
  const estimated = candidate.estimatedCost === undefined ? {} : {
    estimatedCost: nonNegativeDecimalText(candidate, "estimatedCost"),
    estimatedCostCurrency: requiredText(candidate, "estimatedCostCurrency", 8),
    estimatedCostComplete: requiredBoolean(candidate, "estimatedCostComplete"),
    estimatedPricingCatalogRevision: requiredText(candidate, "estimatedPricingCatalogRevision", 96),
    estimatedPricingSource: requiredHttpsUrl(candidate, "estimatedPricingSource"),
    ...estimatedPricingOccurrence(candidate),
  };
  const noCall = providerCalls === 0;
  if (!statuses.has(status) || includedInRunTotals || settledProviderCalls + unsettledProviderCalls !== providerCalls
    || (status === "SETTLED") !== (settledProviderCalls === 1)
    || (status === "UNSETTLED" && settledProviderCalls > 0)
    || (status !== "SETTLED" && status !== "UNSETTLED" && providerCalls > 0)
    || (noCall && (inputTokens !== "0" || cacheReadInputTokens !== "0"
      || cacheWriteInputTokens !== "0" || outputTokens !== "0" || reasoningOutputTokens !== "0"
      || inputTokensReported || cacheReadInputTokensReported || cacheWriteInputTokensReported
      || outputTokensReported || reasoningOutputTokensReported))
    || (noCall !== (terminationKind === "UNOBSERVED"))
    || (status === "SETTLED") !== (terminationKind === "COMPLETED")
    || (status === "SETTLED" ? failureCode.length > 0 : !noCall && failureCode.length === 0)) {
    throw new Error("Auxiliary Provider usage is internally inconsistent");
  }
  return Object.freeze({
    purpose,
    status,
    includedInRunTotals: false,
    modelId: boundedString(candidate, "modelId", 256),
    providerCalls,
    settledProviderCalls,
    unsettledProviderCalls,
    inputTokens,
    cacheReadInputTokens,
    cacheWriteInputTokens,
    outputTokens,
    reasoningOutputTokens,
    inputTokensReported,
    cacheReadInputTokensReported,
    cacheWriteInputTokensReported,
    outputTokensReported,
    reasoningOutputTokensReported,
    terminationKind,
    failureCode,
    ...estimated,
  });
}

function toolInputModes(value: JsonValue): readonly ToolInputModeEvidence[] {
  if (!Array.isArray(value) || value.length < 1 || value.length > 4) {
    throw new Error("Provider tool input modes are not a bounded non-empty array");
  }
  const allowed = new Set<ToolInputModeEvidence>([
    "JSON_SCHEMA",
    "FREEFORM_TEXT",
    "LARK_GRAMMAR",
    "REGEX_GRAMMAR",
  ]);
  const modes = value.map((candidate) => {
    if (typeof candidate !== "string" || !allowed.has(candidate as ToolInputModeEvidence)) {
      throw new Error("Provider tool input mode is invalid");
    }
    return candidate as ToolInputModeEvidence;
  });
  const modeSet = new Set(modes);
  if (modeSet.size !== modes.length
    || !modeSet.has("JSON_SCHEMA")
    || ((modeSet.has("LARK_GRAMMAR") || modeSet.has("REGEX_GRAMMAR"))
      && !modeSet.has("FREEFORM_TEXT"))) {
    throw new Error("Provider tool input modes are internally inconsistent");
  }
  return Object.freeze(modes);
}

function providerRetryUsageEvidence(value: Readonly<Record<string, JsonValue>>) {
  const attempts = requiredInteger(value, "providerRetryAttempts", Number.MAX_SAFE_INTEGER);
  const scheduled = requiredInteger(value, "providerRetryScheduledAttempts", Number.MAX_SAFE_INTEGER);
  const backoffMillis = unsignedLongText(value, "providerRetryBackoffMillis");
  const rawCodes = value.providerRetryFailureCodes;
  if (!Array.isArray(rawCodes) || rawCodes.length > 32) {
    throw new Error("Provider retry failure codes are not a bounded array");
  }
  const codes = rawCodes.map((candidate) => {
    if (typeof candidate !== "string"
      || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(candidate)) {
      throw new Error("Provider retry failure code is invalid");
    }
    return candidate;
  });
  if (new Set(codes).size !== codes.length
    || codes.some((code, index) => index > 0 && String(codes[index - 1]) >= code)
    || attempts > scheduled
    || codes.length > scheduled
    || (scheduled === 0) !== (backoffMillis === "0" && codes.length === 0)) {
    throw new Error("Provider retry evidence is internally inconsistent");
  }
  return {
    providerRetryAttempts: attempts,
    providerRetryScheduledAttempts: scheduled,
    providerRetryBackoffMillis: backoffMillis,
    providerRetryFailureCodes: Object.freeze(codes),
  };
}

function providerCallEvidence(value: Readonly<Record<string, JsonValue>>) {
  const limit = requiredInteger(value, "providerCallEvidenceLimit", 128);
  const omitted = requiredInteger(value, "providerCallEvidenceOmitted", Number.MAX_SAFE_INTEGER);
  const complete = requiredBoolean(value, "providerCallEvidenceComplete");
  const raw = value.providerCallEvidence;
  if (limit < 1 || !Array.isArray(raw) || raw.length > limit
    || complete !== (omitted === 0)) {
    throw new Error("Provider call evidence envelope is internally inconsistent");
  }
  const calls = raw.map((candidate) => providerCall(candidate));
  const providerCalls = requiredInteger(value, "providerCalls", Number.MAX_SAFE_INTEGER);
  if (calls.length + omitted !== providerCalls) {
    throw new Error("Provider call evidence does not cover the declared occurrence window");
  }
  for (let index = 0; index < calls.length; index += 1) {
    if (calls[index]?.call !== omitted + index + 1) {
      throw new Error("Provider call evidence occurrence identities are not contiguous");
    }
  }
  return {
    providerCallEvidenceLimit: limit,
    providerCallEvidenceOmitted: omitted,
    providerCallEvidenceComplete: complete,
    providerCallEvidence: Object.freeze(calls),
  };
}

function providerCall(candidate: JsonValue): ProviderCallEvidence {
  if (!isRecord(candidate)) throw new Error("Provider call evidence must be an object");
  const purpose = requiredText(candidate, "purpose", 64);
  if (!/^[a-z][a-z0-9-]{0,63}$/u.test(purpose)) {
    throw new Error("Provider call purpose is invalid");
  }
  const outcome = requiredText(candidate, "outcome", 16);
  if (outcome !== "SETTLED" && outcome !== "UNSETTLED") {
    throw new Error("Provider call outcome is invalid");
  }
  const termination = boundedString(candidate, "terminationKind", 64);
  const terminationOwner = {
    latestCallTerminationKind: termination,
    latestCallFailureCode: boundedString(candidate, "failureCode", 128),
    latestCallEmittedEvent: requiredBoolean(candidate, "emittedEvent"),
    latestCallProviderResponseObserved: requiredBoolean(candidate, "providerResponseObserved"),
    latestCallCancellationRequested: requiredBoolean(candidate, "cancellationRequested"),
  } as Readonly<Record<string, JsonValue>>;
  const normalizedTermination = providerTerminationEvidence(terminationOwner);
  const normalized = requiredBoolean(candidate, "normalized");
  if ((outcome === "SETTLED") !== (termination === "COMPLETED") || termination === "UNOBSERVED"
    || (outcome === "SETTLED"
      ? normalizedTermination.latestCallFailureCode.length > 0
      : normalizedTermination.latestCallFailureCode.length === 0 || normalized)) {
    throw new Error("Provider call outcome and termination evidence are internally inconsistent");
  }
  const firstEventReported = requiredBoolean(candidate, "firstEventMillisReported");
  const firstEvent = candidate.firstEventMillis === undefined
    ? undefined
    : requiredInteger(candidate, "firstEventMillis", Number.MAX_SAFE_INTEGER);
  if (firstEventReported !== (firstEvent !== undefined)) {
    throw new Error("Provider call TTFT evidence is internally inconsistent");
  }
  const requestShape = requiredText(candidate, "requestShape", 16);
  if (requestShape !== "INITIAL" && requestShape !== "APPEND_ONLY" && requestShape !== "CHANGED") {
    throw new Error("Provider call request shape is invalid");
  }
  const reasons = requestShapeReasons(candidate.requestShapeChangeReasons);
  if ((requestShape === "CHANGED") !== (reasons.length > 0)) {
    throw new Error("Provider call request-shape reasons are internally inconsistent");
  }
  const digest = requiredText(candidate, "contextManifestDigest", 64);
  if (!/^[a-f0-9]{64}$/u.test(digest)) throw new Error("Provider call Context Manifest digest is invalid");
  const sources = contextManifestSources(candidate.contextManifestSources);
  const messages = requiredInteger(candidate, "contextManifestMessages", Number.MAX_SAFE_INTEGER);
  const contextMessages = requiredInteger(
    candidate, "contextManifestContextMessages", Number.MAX_SAFE_INTEGER,
  );
  const projectionTaggedMessages = requiredInteger(
    candidate, "contextManifestProjectionTaggedMessages", Number.MAX_SAFE_INTEGER,
  );
  const projections = providerContextProjections(candidate.contextProjections);
  const projectionCount = requiredInteger(candidate, "contextProjectionCount", 16);
  if (messages < 1 || sources.length < 1 || contextMessages > messages
    || projectionTaggedMessages > messages || projectionCount !== projections.length) {
    throw new Error("Provider call Context evidence is internally inconsistent");
  }
  const inputTokens = unsignedLongText(candidate, "inputTokens");
  const cacheReadInputTokens = unsignedLongText(candidate, "cacheReadInputTokens");
  const cacheWriteInputTokens = unsignedLongText(candidate, "cacheWriteInputTokens");
  const outputTokens = unsignedLongText(candidate, "outputTokens");
  const reasoningOutputTokens = unsignedLongText(candidate, "reasoningOutputTokens");
  const inputReported = requiredBoolean(candidate, "inputTokensReported");
  const cacheReadReported = requiredBoolean(candidate, "cacheReadInputTokensReported");
  const cacheWriteReported = requiredBoolean(candidate, "cacheWriteInputTokensReported");
  const outputReported = requiredBoolean(candidate, "outputTokensReported");
  const reasoningReported = requiredBoolean(candidate, "reasoningOutputTokensReported");
  // ModelExecutionException carries independent totals, but no cache or reasoning breakdown.
  const modelFailure = termination === "MODEL_KNOWN_FAILURE" || termination === "MODEL_OUTCOME_UNKNOWN";
  if (outcome === "UNSETTLED" && (
    (!modelFailure && (inputTokens !== "0" || outputTokens !== "0" || inputReported || outputReported))
    || cacheReadInputTokens !== "0" || cacheWriteInputTokens !== "0" || reasoningOutputTokens !== "0"
    || cacheReadReported || cacheWriteReported || reasoningReported)) {
    throw new Error("Unsettled Provider usage requires explicit model-failure totals");
  }
  const estimated = candidate.estimatedCost === undefined ? {} : {
    estimatedCost: nonNegativeDecimalText(candidate, "estimatedCost"),
    estimatedCostCurrency: requiredText(candidate, "estimatedCostCurrency", 8),
    estimatedCostComplete: requiredBoolean(candidate, "estimatedCostComplete"),
    estimatedPricingCatalogRevision: requiredText(candidate, "estimatedPricingCatalogRevision", 96),
    estimatedPricingSource: requiredHttpsUrl(candidate, "estimatedPricingSource"),
    ...estimatedPricingOccurrence(candidate),
  };
  if (outcome === "UNSETTLED" && candidate.estimatedCost !== undefined
    && ((candidate.estimatedCostComplete === true && (!inputReported || !outputReported))
      || (candidate.estimatedCostComplete !== true && !/^0(?:\.0+)?$/u.test(String(candidate.estimatedCost))))) {
    throw new Error("Unsettled Provider estimated cost is inconsistent with reported usage");
  }
  return Object.freeze({
    call: requiredInteger(candidate, "call", Number.MAX_SAFE_INTEGER),
    modelId: requiredText(candidate, "modelId", 256),
    runId: requiredText(candidate, "runId", 160),
    turnId: requiredText(candidate, "turnId", 160),
    purpose,
    outcome,
    terminationKind: normalizedTermination.latestCallTerminationKind,
    failureCode: normalizedTermination.latestCallFailureCode,
    emittedEvent: normalizedTermination.latestCallEmittedEvent,
    providerResponseObserved: normalizedTermination.latestCallProviderResponseObserved,
    cancellationRequested: normalizedTermination.latestCallCancellationRequested,
    normalized,
    inputTokens,
    cacheReadInputTokens,
    cacheWriteInputTokens,
    outputTokens,
    reasoningOutputTokens,
    inputTokensReported: inputReported,
    cacheReadInputTokensReported: cacheReadReported,
    cacheWriteInputTokensReported: cacheWriteReported,
    outputTokensReported: outputReported,
    reasoningOutputTokensReported: reasoningReported,
    firstEventMillisReported: firstEventReported,
    ...(firstEvent === undefined ? {} : { firstEventMillis: firstEvent }),
    completionMillis: requiredInteger(candidate, "completionMillis", Number.MAX_SAFE_INTEGER),
    requestShape,
    requestShapeChangeReasons: reasons,
    commonPrefixMessages: requiredInteger(candidate, "commonPrefixMessages", Number.MAX_SAFE_INTEGER),
    requestMessages: requiredInteger(candidate, "requestMessages", Number.MAX_SAFE_INTEGER),
    contextManifestDigest: digest,
    contextManifestSources: sources,
    contextManifestMessages: messages,
    contextManifestContextMessages: contextMessages,
    contextManifestProjectionTaggedMessages: projectionTaggedMessages,
    contextManifestToolDefinitions: requiredInteger(
      candidate, "contextManifestToolDefinitions", Number.MAX_SAFE_INTEGER,
    ),
    contextProjectionCount: projectionCount,
    contextProjections: projections,
    ...estimated,
  });
}

function providerContextProjections(value: JsonValue | undefined): readonly ProviderContextProjectionEvidence[] {
  if (!Array.isArray(value) || value.length > 16) {
    throw new Error("Provider Context projection evidence is not a bounded list");
  }
  return Object.freeze(value.map((candidate) => {
    if (!isRecord(candidate)) throw new Error("Provider Context projection evidence must be an object");
    const inputSha256 = requiredText(candidate, "inputSha256", 64);
    const outputSha256 = requiredText(candidate, "outputSha256", 64);
    if (!/^[a-f0-9]{64}$/u.test(inputSha256) || !/^[a-f0-9]{64}$/u.test(outputSha256)) {
      throw new Error("Provider Context projection digest is invalid");
    }
    return Object.freeze({
      revision: requiredText(candidate, "revision", 96),
      status: requiredText(candidate, "status", 32),
      reason: requiredText(candidate, "reason", 64),
      inputMessages: requiredInteger(candidate, "inputMessages", Number.MAX_SAFE_INTEGER),
      outputMessages: requiredInteger(candidate, "outputMessages", Number.MAX_SAFE_INTEGER),
      projectedToolResults: requiredInteger(candidate, "projectedToolResults", Number.MAX_SAFE_INTEGER),
      inputTokenEstimate: unsignedLongText(candidate, "inputTokenEstimate"),
      outputTokenEstimate: unsignedLongText(candidate, "outputTokenEstimate"),
      savedTokenEstimate: unsignedLongText(candidate, "savedTokenEstimate"),
      inputSha256,
      outputSha256,
      sourceRefCount: requiredInteger(candidate, "sourceRefCount", 256),
      sourceRefsTruncated: requiredBoolean(candidate, "sourceRefsTruncated"),
    });
  }));
}

function contextManifestUsageEvidence(value: Readonly<Record<string, JsonValue>>) {
  const digest = requiredText(value, "latestContextManifestDigest", 64);
  if (!/^[a-f0-9]{64}$/u.test(digest)) {
    throw new Error("Provider context-manifest digest is invalid");
  }
  const sources = contextManifestSources(value.latestContextManifestSources);
  const messages = requiredInteger(value, "latestContextManifestMessages", Number.MAX_SAFE_INTEGER);
  const contextMessages = requiredInteger(
    value, "latestContextManifestContextMessages", Number.MAX_SAFE_INTEGER,
  );
  const projectionTaggedMessages = requiredInteger(
    value, "latestContextManifestProjectionTaggedMessages", Number.MAX_SAFE_INTEGER,
  );
  const toolDefinitions = requiredInteger(
    value, "latestContextManifestToolDefinitions", Number.MAX_SAFE_INTEGER,
  );
  if (messages < 1 || sources.length < 1
    || contextMessages > messages || projectionTaggedMessages > messages) {
    throw new Error("Provider context-manifest counts are internally inconsistent");
  }
  return {
    latestContextManifestDigest: digest,
    latestContextManifestSources: sources,
    latestContextManifestMessages: messages,
    latestContextManifestContextMessages: contextMessages,
    latestContextManifestProjectionTaggedMessages: projectionTaggedMessages,
    latestContextManifestToolDefinitions: toolDefinitions,
  };
}

function contextManifestSources(value: JsonValue | undefined): readonly string[] {
  if (!Array.isArray(value) || value.length > 16) {
    throw new Error("Provider context-manifest sources are not a bounded array");
  }
  const sources = value.map((candidate) => {
    if (typeof candidate !== "string"
      || !/^[a-z][a-z0-9:-]{0,63}$/u.test(candidate)) {
      throw new Error("Provider context-manifest source is invalid");
    }
    return candidate;
  });
  if (new Set(sources).size !== sources.length) {
    throw new Error("Provider context-manifest sources contain duplicates");
  }
  return Object.freeze(sources);
}

function providerTerminationKind(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): NonNullable<TerminalUsageEvidence["latestCallTerminationKind"]> {
  const kind = boundedString(value, key, 64);
  const allowed = new Set([
    "UNOBSERVED",
    "COMPLETED",
    "MODEL_KNOWN_FAILURE",
    "MODEL_OUTCOME_UNKNOWN",
    "NULL_RESPONSE",
    "CALLER_CANCELLED",
    "STAGE_CANCELLED",
    "UNCLASSIFIED_FAILURE",
  ]);
  if (!allowed.has(kind)) throw new Error(`${key} is invalid`);
  return kind as NonNullable<TerminalUsageEvidence["latestCallTerminationKind"]>;
}

function providerTerminationEvidence(value: Readonly<Record<string, JsonValue>>) {
  return {
    latestCallTerminationKind: providerTerminationKind(value, "latestCallTerminationKind"),
    latestCallFailureCode: boundedString(value, "latestCallFailureCode", 128),
    latestCallEmittedEvent: requiredBoolean(value, "latestCallEmittedEvent"),
    latestCallProviderResponseObserved: requiredBoolean(value, "latestCallProviderResponseObserved"),
    latestCallCancellationRequested: requiredBoolean(value, "latestCallCancellationRequested"),
  };
}

function contextProjectionUsageEvidence(value: Readonly<Record<string, JsonValue>>) {
  const details = {
    contextProjectionDecisions: requiredInteger(value, "contextProjectionDecisions", Number.MAX_SAFE_INTEGER),
    contextProjectionApplications: requiredInteger(value, "contextProjectionApplications", Number.MAX_SAFE_INTEGER),
    projectedToolResults: requiredInteger(value, "projectedToolResults", Number.MAX_SAFE_INTEGER),
    contextProjectionInputTokenEstimate: unsignedLongText(value, "contextProjectionInputTokenEstimate"),
    contextProjectionOutputTokenEstimate: unsignedLongText(value, "contextProjectionOutputTokenEstimate"),
    contextProjectionSavedTokenEstimate: unsignedLongText(value, "contextProjectionSavedTokenEstimate"),
    contextProjectionSourceRefsTruncated: requiredBoolean(value, "contextProjectionSourceRefsTruncated"),
    latestContextProjectionInputSha256: optionalSha256(value, "latestContextProjectionInputSha256"),
    latestContextProjectionOutputSha256: optionalSha256(value, "latestContextProjectionOutputSha256"),
  };
  if (details.contextProjectionApplications > details.contextProjectionDecisions
      || (details.contextProjectionDecisions === 0) !== (
        details.latestContextProjectionInputSha256.length === 0
        && details.latestContextProjectionOutputSha256.length === 0
      )) {
    throw new Error("Provider context-projection evidence is internally inconsistent");
  }
  return details;
}

function requiredHttpsUrl(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): string {
  const exact = requiredText(value, key, 2_048);
  let parsed: URL;
  try {
    parsed = new URL(exact);
  } catch {
    throw new Error(`Delivery field ${key} must be an absolute HTTPS URL`);
  }
  if (parsed.protocol !== "https:" || parsed.username.length > 0 || parsed.password.length > 0) {
    throw new Error(`Delivery field ${key} must be an absolute HTTPS URL without credentials`);
  }
  return parsed.href;
}

function contextWindowMode(
  value: Readonly<Record<string, JsonValue>>,
  field: string,
): "UNKNOWN" | "SHARED" | "INDEPENDENT" {
  const exact = requiredText(value, field, 32);
  if (exact !== "UNKNOWN" && exact !== "SHARED" && exact !== "INDEPENDENT") {
    throw new Error(`${field} is not a supported context-window mode`);
  }
  return exact;
}

function promptCacheMode(
  value: Readonly<Record<string, JsonValue>>,
  field: string,
): "UNKNOWN" | "NONE" | "AUTOMATIC_PREFIX" | "EXPLICIT_BREAKPOINTS" | "KEYED_PREFIX" {
  const exact = requiredText(value, field, 32);
  if (exact !== "UNKNOWN" && exact !== "NONE" && exact !== "AUTOMATIC_PREFIX"
    && exact !== "EXPLICIT_BREAKPOINTS" && exact !== "KEYED_PREFIX") {
    throw new Error(`${field} is not a supported prompt-cache mode`);
  }
  return exact;
}

function requestShapeReasons(value: JsonValue | undefined): readonly string[] {
  if (!Array.isArray(value) || value.length > 8) {
    throw new Error("Request-shape reasons are not a bounded array");
  }
  const allowed = new Set(["system", "tools", "options", "output_schema", "history_rewrite"]);
  const reasons = value.map((candidate) => {
    if (typeof candidate !== "string" || !allowed.has(candidate)) {
      throw new Error("Request-shape reason is invalid");
    }
    return candidate;
  });
  if (new Set(reasons).size !== reasons.length) {
    throw new Error("Request-shape reasons contain duplicates");
  }
  return Object.freeze(reasons);
}

function artifactEvidence(value: JsonValue | undefined): readonly TerminalArtifactEvidence[] {
  if (!Array.isArray(value) || value.length > 512) {
    throw new Error("Delivery artifacts are not a bounded array");
  }
  return Object.freeze(value.map((candidate) => {
    if (!isRecord(candidate)) throw new Error("Delivery artifact is not an object");
    const uri = requiredText(candidate, "uri", 64);
    const stream = requiredText(candidate, "stream", 16);
    const toolCallId = boundedString(candidate, "toolCallId", 160);
    const digest = requiredText(candidate, "digest", 64);
    if (!/^artifact:\/\/[a-f0-9]{32}$/u.test(uri)
      || (stream !== "stdout" && stream !== "stderr" && stream !== "diff")
      || ((stream === "stdout" || stream === "stderr") && toolCallId.length === 0)
      || !/^[a-f0-9]{64}$/u.test(digest)) {
      throw new Error("Delivery artifact identity is invalid");
    }
    return Object.freeze({
      uri,
      stream,
      toolCallId,
      digest,
      sizeBytes: requiredInteger(candidate, "sizeBytes", Number.MAX_SAFE_INTEGER),
      truncated: requiredBoolean(candidate, "truncated"),
    });
  }));
}

function deliveryStatus(value: JsonValue): TerminalDeliveryStatus {
  if (value === "COMPLETED" || value === "ANSWERED" || value === "PARTIAL"
    || value === "UNKNOWN" || value === "CANCELLED" || value === "FAILED") return value;
  throw new Error("Delivery status is invalid");
}

function requiredRecord(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): Readonly<Record<string, JsonValue>> {
  const candidate = value[key];
  if (!isRecord(candidate)) throw new Error(`${key} must be an object`);
  return candidate;
}

function requiredText(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
  maximum: number,
): string {
  const candidate = value[key];
  if (typeof candidate !== "string"
    || candidate.length === 0
    || candidate.length > maximum) {
    throw new Error(`${key} must be bounded non-empty text`);
  }
  return candidate;
}

function boundedString(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
  maximum: number,
): string {
  const candidate = value[key];
  if (typeof candidate !== "string" || candidate.length > maximum) {
    throw new Error(`${key} must be bounded text`);
  }
  return candidate;
}

function estimatedPricingOccurrence(value: Readonly<Record<string, JsonValue>>) {
  const rateBand = optionalPricingRateBand(value, "estimatedPricingRateBand");
  const ratedAt = optionalPricingRatedAt(value, "estimatedPricingRatedAt");
  validatePricingOccurrence(rateBand, ratedAt);
  return rateBand === undefined ? {} : {
    estimatedPricingRateBand: rateBand,
    estimatedPricingRatedAt: ratedAt ?? "",
  };
}

function providerPricingOccurrence(value: Readonly<Record<string, JsonValue>>) {
  const occurrence = estimatedPricingOccurrence(value);
  return occurrence.estimatedPricingRateBand === undefined ? {} : {
    pricingRateBand: occurrence.estimatedPricingRateBand,
    pricingRatedAt: occurrence.estimatedPricingRatedAt,
  };
}

function optionalPricingRateBand(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): PricingRateBand | undefined {
  const candidate = value[key];
  if (candidate === undefined) return undefined;
  if (typeof candidate !== "string" || !["", "peak", "off_peak", "mixed"].includes(candidate)) {
    throw new Error(`${key} must be a known pricing rate band`);
  }
  return candidate as PricingRateBand;
}

function optionalPricingRatedAt(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): string | undefined {
  const candidate = value[key];
  if (candidate === undefined) return undefined;
  if (typeof candidate !== "string" || candidate.length > 64
    || (candidate.length > 0 && !isIsoInstant(candidate))) {
    throw new Error(`${key} must be empty or an RFC 3339 UTC instant`);
  }
  return candidate;
}

function validatePricingOccurrence(rateBand: PricingRateBand | undefined, ratedAt: string | undefined): void {
  if ((rateBand === undefined) !== (ratedAt === undefined)
    || ((rateBand === "peak" || rateBand === "off_peak") !== ((ratedAt?.length ?? 0) > 0))
    || (rateBand === "mixed" && ratedAt !== "")) {
    throw new Error("Pricing rate band and occurrence time are internally inconsistent");
  }
}

function validateLatestEstimatedPricing(value: Readonly<Record<string, JsonValue>>): void {
  if (value.latestEstimatedCost === undefined) return;
  nonNegativeDecimalText(value, "latestEstimatedCost");
  requiredText(value, "latestEstimatedCostCurrency", 8);
  requiredBoolean(value, "latestEstimatedCostComplete");
  requiredText(value, "latestEstimatedPricingCatalogRevision", 96);
  requiredHttpsUrl(value, "latestEstimatedPricingSource");
  const rateBand = optionalPricingRateBand(value, "latestEstimatedPricingRateBand");
  const ratedAt = optionalPricingRatedAt(value, "latestEstimatedPricingRatedAt");
  validatePricingOccurrence(rateBand, ratedAt);
}

function optionalSha256(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): string {
  const candidate = value[key];
  if (typeof candidate !== "string"
    || (candidate.length > 0 && !/^[a-f0-9]{64}$/u.test(candidate))) {
    throw new Error(`${key} must be empty or a lowercase SHA-256`);
  }
  return candidate;
}

function requiredBoolean(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): boolean {
  const candidate = value[key];
  if (typeof candidate !== "boolean") throw new Error(`${key} must be boolean`);
  return candidate;
}

function unsignedLongText(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): string {
  const candidate = value[key];
  if (typeof candidate !== "string"
    || !/^(?:0|[1-9][0-9]{0,18})$/u.test(candidate)
    || BigInt(candidate) > 9_223_372_036_854_775_807n) {
    throw new Error(`${key} must be a non-negative Java long string`);
  }
  return candidate;
}

function nonNegativeDecimalText(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
): string {
  const candidate = value[key];
  if (typeof candidate !== "string"
    || candidate.length === 0
    || candidate.length > 128
    || !/^(?:0|[1-9][0-9]*)(?:\.[0-9]+)?$/u.test(candidate)) {
    throw new Error(`${key} must be a bounded non-negative decimal string`);
  }
  return candidate;
}

function requiredInteger(
  value: Readonly<Record<string, JsonValue>>,
  key: string,
  maximum: number,
): number {
  const candidate = value[key];
  if (!Number.isSafeInteger(candidate)
    || (candidate as number) < 0
    || (candidate as number) > maximum) {
    throw new Error(`${key} must be a bounded non-negative integer`);
  }
  return candidate as number;
}

function isRecord(value: JsonValue | undefined): value is Readonly<Record<string, JsonValue>> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
