import type {
  GitCommitReceipt,
  GitDeliveryCommitParams,
  GitDeliveryCommitResult,
  GitDeliveryFile,
  GitDeliveryPreviewParams,
  GitDeliveryPreviewResult,
  GitPushParams,
  GitPushPreviewParams,
  GitPushPreviewResult,
  GitPushReceipt,
  GitPushResult,
  GitPullRequestParams,
  GitPullRequestPreviewParams,
  GitPullRequestPreviewResult,
  GitPullRequestReceipt,
  GitPullRequestResult,
  WorkspaceRevertParams,
  WorkspaceRevertPreviewParams,
  WorkspaceRevertPreviewResult,
  WorkspaceRevertResult,
  InitializeResult,
} from "../../protocol/generated/app-protocol.js";
import {
  hasExactKeys,
  isRecord,
  violation,
  isIntegerInRange,
  isBoundedText,
  isBoundedDisplayText,
  isIsoInstant,
  isSecureExternalUrl,
  isWorkspaceRelativePath,
  isBoundedTaskBriefText,
  isSha256,
  isOptionalSha256,
  isCanonicalText,
  isCanonicalUuid,
} from "./protocol-value-validation.js";

/** Exact Git delivery and workspace restoration request/receipt validation. */

export function assertGitDeliveryPreviewParams(params: GitDeliveryPreviewParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "runId"])
    || !isCanonicalText(params.sessionId, 160)
    || !isBoundedText(params.runId, 160)) {
    throw violation(
      "client.params-invalid",
      "delivery/git/preview requires one exact bounded Session run",
    );
  }
}

export function assertWorkspaceRevertPreviewParams(params: WorkspaceRevertPreviewParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "runId"])
    || !isCanonicalText(params.sessionId, 160)
    || !isBoundedText(params.runId, 160)) {
    throw violation("client.params-invalid",
      "workspace/revert/preview requires one exact bounded Session run");
  }
}

function isWorkspaceRevertParams(value: unknown): value is WorkspaceRevertParams {
  return isRecord(value)
    && hasExactKeys(value, ["operationId", "sessionId", "runId", "previewDigest"])
    && isCanonicalUuid(value.operationId)
    && isBoundedText(value.sessionId, 160)
    && isBoundedText(value.runId, 160)
    && isSha256(value.previewDigest);
}

export function assertWorkspaceRevertParams(params: WorkspaceRevertParams): void {
  if (!isWorkspaceRevertParams(params)) {
    throw violation("client.params-invalid",
      "Workspace restoration requires one exact preview and operation identity");
  }
}

export function isWorkspaceRevertReceipt(value: unknown, sessionId: string, runId: string): boolean {
  return isRecord(value)
    && hasExactKeys(value, ["operationId", "sessionId", "runId", "fileCount", "revertedAt"])
    && isCanonicalUuid(value.operationId)
    && value.sessionId === sessionId
    && value.runId === runId
    && isIntegerInRange(value.fileCount, 1, 16)
    && isIsoInstant(value.revertedAt);
}

export function assertWorkspaceRevertPreviewResult(
  value: unknown,
  params: WorkspaceRevertPreviewParams,
  initialized: InitializeResult | undefined,
): WorkspaceRevertPreviewResult {
  assertWorkspaceRevertPreviewParams(params);
  if (initialized?.capabilities.workspaceChangeRevert !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["outcome", "sessionId", "runId", "previewDigest", "files", "operation", "receipt",
      "reasonCode", "explanation"])
    || (value.outcome !== "READY" && value.outcome !== "RECOVERY_REQUIRED"
      && value.outcome !== "ALREADY_REVERTED" && value.outcome !== "UNAVAILABLE")
    || value.sessionId !== params.sessionId || value.runId !== params.runId
    || !isOptionalSha256(value.previewDigest)
    || !Array.isArray(value.operation) || value.operation.length > 1
    || !value.operation.every((operation) => isWorkspaceRevertParams(operation)
      && operation.sessionId === params.sessionId && operation.runId === params.runId
      && operation.previewDigest === value.previewDigest)
    || !Array.isArray(value.files) || value.files.length > 16
    || !value.files.every((file) => isRecord(file)
      && hasExactKeys(file, ["path", "status"])
      && isWorkspaceRelativePath(file.path)
      && (file.status === "ADDED" || file.status === "MODIFIED" || file.status === "DELETED"))
    || !Array.isArray(value.receipt) || value.receipt.length > 1
    || !value.receipt.every((receipt) => isWorkspaceRevertReceipt(receipt, params.sessionId, params.runId))
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation("client.result-invalid", "workspace/revert/preview returned invalid restoration facts");
  }
  const ready = value.outcome === "READY";
  const reverted = value.outcome === "ALREADY_REVERTED";
  if (new Set(value.files.map((file) => file.path)).size !== value.files.length
    || ready !== (value.previewDigest !== "" && value.files.length > 0)
    || ready && (value.receipt.length > 0 || value.reasonCode !== "" || value.explanation !== "")
    || reverted !== (value.receipt.length === 1)
    || reverted && (value.previewDigest !== "" || value.files.length > 0
      || value.reasonCode !== "" || value.explanation !== "")
    || (reverted || value.outcome === "UNAVAILABLE") && value.operation.length > 0
    || value.outcome === "RECOVERY_REQUIRED"
      && (value.previewDigest === "" || value.files.length > 0 || value.receipt.length > 0
        || value.operation.length !== 1 || value.reasonCode === "" || value.explanation === "")
    || value.outcome === "UNAVAILABLE"
      && (value.previewDigest !== "" || value.files.length > 0 || value.receipt.length > 0
        || value.reasonCode === "" || value.explanation === "")) {
    throw violation("client.result-invalid", "workspace/revert/preview returned inconsistent outcome fields");
  }
  return value as unknown as WorkspaceRevertPreviewResult;
}

export function assertWorkspaceRevertResult(
  value: unknown,
  params: WorkspaceRevertParams,
  initialized: InitializeResult | undefined,
): WorkspaceRevertResult {
  assertWorkspaceRevertParams(params);
  if (initialized?.capabilities.workspaceChangeRevert !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["outcome", "operationId", "sessionId", "runId", "receipt", "reasonCode",
      "explanation"])
    || typeof value.outcome !== "string"
    || !["REVERTED", "ALREADY_REVERTED", "STALE", "NOT_REVERTED", "UNKNOWN"].includes(value.outcome)
    || value.operationId !== params.operationId || value.sessionId !== params.sessionId || value.runId !== params.runId
    || !Array.isArray(value.receipt) || value.receipt.length > 1
    || !value.receipt.every((receipt) => isWorkspaceRevertReceipt(receipt, params.sessionId, params.runId)
      && receipt.operationId === params.operationId)
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation("client.result-invalid", "Workspace restoration returned invalid settlement facts");
  }
  const settled = value.outcome === "REVERTED" || value.outcome === "ALREADY_REVERTED";
  if (settled !== (value.receipt.length === 1)
    || settled && (value.reasonCode !== "" || value.explanation !== "")
    || !settled && (value.reasonCode === "" || value.explanation === "")) {
    throw violation("client.result-invalid", "Workspace restoration returned inconsistent settlement fields");
  }
  return value as unknown as WorkspaceRevertResult;
}

/**
 * An empty digest refers only to a retained receipt. The Host verifies its exact
 * operation, Session and Run identity before it can resume an explicit handoff.
 */
export function assertGitDeliveryCommitParams(params: GitDeliveryCommitParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, [
      "operationId",
      "sessionId",
      "runId",
      "expectedHeadOid",
      "expectedTreeOid",
      "previewDigest",
      "message",
    ])
    || !isCanonicalUuid(params.operationId)
    || !isCanonicalText(params.sessionId, 160)
    || !isBoundedText(params.runId, 160)
    || !isGitOid(params.expectedHeadOid)
    || !isGitOid(params.expectedTreeOid)
    || params.previewDigest !== "" && !isSha256(params.previewDigest)
    || !isBoundedTaskBriefText(params.message, 8_192, false)
    || params.message !== params.message.trim()) {
    throw violation(
      "client.params-invalid",
      "Git delivery requires a preview or retained receipt, an exact operation identity, and a bounded message",
    );
  }
}

export function assertGitDeliveryPreviewResult(
  value: unknown,
  params: GitDeliveryPreviewParams,
  initialized: InitializeResult | undefined,
): GitDeliveryPreviewResult {
  assertGitDeliveryPreviewParams(params);
  const maximumFiles = initialized?.capabilities.maxGitDeliveryFiles;
  if (initialized?.capabilities.gitDelivery !== true
    || maximumFiles === undefined
    || !isRecord(value)
    || !hasExactKeys(value, [
      "outcome",
      "sessionId",
      "runId",
      "branch",
      "headOid",
      "treeOid",
      "previewDigest",
      "suggestedMessage",
      "verificationKind",
      "files",
      "receipt",
      "reasonCode",
      "explanation",
      "targetHandoff",
      "targetVerification",
      "deliveryComplete",
    ])
    || (value.outcome !== "READY"
      && value.outcome !== "ALREADY_COMMITTED"
      && value.outcome !== "UNAVAILABLE")
    || value.sessionId !== params.sessionId
    || value.runId !== params.runId
    || !isBoundedDisplayText(value.branch, 512, true)
    || !isOptionalGitOid(value.headOid)
    || !isOptionalGitOid(value.treeOid)
    || !isOptionalSha256(value.previewDigest)
    || !isBoundedTaskBriefText(value.suggestedMessage, 8_192, true)
    || value.suggestedMessage !== String(value.suggestedMessage).trim()
    || !isBoundedDisplayText(value.verificationKind, 128, true)
    || !isGitDeliveryFiles(value.files, maximumFiles)
    || !Array.isArray(value.receipt)
    || value.receipt.length > 1
    || !value.receipt.every((receipt) => isGitCommitReceipt(receipt, params))
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation(
      "client.result-invalid",
      "delivery/git/preview returned invalid or mismatched Git facts",
    );
  }
  const ready = value.outcome === "READY";
  const committed = value.outcome === "ALREADY_COMMITTED";
  const hasReadyFacts = value.branch !== ""
    && value.headOid !== ""
    && value.treeOid !== ""
    && value.previewDigest !== ""
    && value.suggestedMessage !== ""
    && value.verificationKind !== ""
    && value.files.length > 0;
  const hasAnyReadyFacts = [value.branch, value.headOid, value.treeOid, value.previewDigest,
    value.suggestedMessage, value.verificationKind].some((field) => field !== "") || value.files.length > 0;
  if (ready !== hasReadyFacts
    || ready && (value.receipt.length !== 0 || value.reasonCode !== "" || value.explanation !== "")
    || committed !== (value.receipt.length === 1)
    || committed && (hasAnyReadyFacts
      || value.reasonCode !== "" || value.explanation !== "")
    || value.outcome === "UNAVAILABLE" && (hasAnyReadyFacts
      || value.receipt.length !== 0
      || value.reasonCode === "" || value.explanation === "")
    || !isGitTargetProjection(value)) {
    throw violation(
      "client.result-invalid",
      "delivery/git/preview returned inconsistent outcome fields",
    );
  }
  return value as unknown as GitDeliveryPreviewResult;
}

export function assertGitDeliveryCommitResult(
  value: unknown,
  params: GitDeliveryCommitParams,
  initialized: InitializeResult | undefined,
): GitDeliveryCommitResult {
  assertGitDeliveryCommitParams(params);
  if (initialized?.capabilities.gitDelivery !== true
    || !isRecord(value)
    || !hasExactKeys(value, [
      "outcome",
      "operationId",
      "sessionId",
      "runId",
      "currentHeadOid",
      "receipt",
      "reasonCode",
      "explanation",
      "targetHandoff",
      "targetVerification",
      "deliveryComplete",
    ])
    || (value.outcome !== "COMMITTED"
      && value.outcome !== "ALREADY_COMMITTED"
      && value.outcome !== "STALE"
      && value.outcome !== "NOT_COMMITTED"
      && value.outcome !== "UNKNOWN")
    || value.operationId !== params.operationId
    || value.sessionId !== params.sessionId
    || value.runId !== params.runId
    || !isOptionalGitOid(value.currentHeadOid)
    || !Array.isArray(value.receipt)
    || value.receipt.length > 1
    || !value.receipt.every((receipt) => isGitCommitReceipt(receipt, params)
      && (value.outcome !== "COMMITTED" || (receipt.operationId === params.operationId
        && receipt.parentOid === params.expectedHeadOid && receipt.treeOid === params.expectedTreeOid
        && receipt.message === params.message)))
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation(
      "client.result-invalid",
      "Git delivery returned invalid or mismatched settlement facts",
    );
  }
  const committed = value.outcome === "COMMITTED" || value.outcome === "ALREADY_COMMITTED";
  if (committed !== (value.receipt.length === 1)
    || committed && (value.reasonCode !== "" || value.explanation !== "")
    || !committed && (value.reasonCode === "" || value.explanation === "")
    || !isGitTargetProjection(value)) {
    throw violation(
      "client.result-invalid",
      "Git delivery returned inconsistent settlement fields",
    );
  }
  return value as unknown as GitDeliveryCommitResult;
}

export function assertGitPushPreviewParams(params: GitPushPreviewParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "runId"])
    || !isCanonicalText(params.sessionId, 160)
    || !isBoundedText(params.runId, 160)) {
    throw violation("client.params-invalid", "Git Push preview requires one exact bounded Session run");
  }
}

/** Source commit knowledge survives incomplete handoff and target verification. */
export function isGitTargetProjection(value: Record<string, unknown>): boolean {
  const handoff = value.targetHandoff;
  const verification = value.targetVerification;
  if (!isRecord(handoff)
    || !hasExactKeys(handoff, ["kind", "status", "targetBranch", "observedHeadOid", "observedTreeOid",
      "reasonCode", "explanation"])
    || (handoff.kind !== "LOCAL" && handoff.kind !== "MANAGED")
    || typeof handoff.status !== "string"
    || !["NOT_REQUIRED", "NOT_STARTED", "OBJECTS_IMPORTED", "UNKNOWN", "CONFIRMED"].includes(handoff.status)
    || !isBoundedDisplayText(handoff.targetBranch, 512, true)
    || !isOptionalGitOid(handoff.observedHeadOid) || !isOptionalGitOid(handoff.observedTreeOid)
    || !isBoundedDisplayText(handoff.reasonCode, 128, true)
    || !isBoundedDisplayText(handoff.explanation, 1_024, true)
    || !isRecord(verification)
    || !hasExactKeys(verification, ["status", "attemptId", "verifierSpecRef", "originalCommandDigest",
      "targetTreeOid", "expectedWorkspaceDigest", "observedWorkspaceDigest", "evidenceRef", "reasonCode", "explanation"])
    || typeof verification.status !== "string"
    || !["NOT_REQUIRED", "NOT_STARTED", "RUNNING", "PASSED", "FAILED", "UNKNOWN", "UNAVAILABLE"].includes(verification.status)
    || verification.attemptId !== "" && !isBoundedText(verification.attemptId, 160)
    || !isOptionalSha256(verification.verifierSpecRef) || !isOptionalSha256(verification.originalCommandDigest)
    || !isOptionalGitOid(verification.targetTreeOid)
    || !isOptionalSha256(verification.expectedWorkspaceDigest)
    || !isOptionalSha256(verification.observedWorkspaceDigest) || !isOptionalSha256(verification.evidenceRef)
    || !isBoundedDisplayText(verification.reasonCode, 128, true)
    || !isBoundedDisplayText(verification.explanation, 1_024, true)
    || typeof value.deliveryComplete !== "boolean" || !Array.isArray(value.receipt)) return false;

  const local = handoff.kind === "LOCAL";
  const attempted = verification.status !== "NOT_REQUIRED" && verification.status !== "NOT_STARTED"
    && verification.status !== "UNAVAILABLE";
  const receipt = value.receipt.length === 1 && isRecord(value.receipt[0]) ? value.receipt[0] : undefined;
  if (local !== (handoff.status === "NOT_REQUIRED")
    || local !== (verification.status === "NOT_REQUIRED")
    || (handoff.reasonCode === "") !== (handoff.explanation === "")
    || (verification.reasonCode === "") !== (verification.explanation === "")
    || local && [handoff.targetBranch, handoff.observedHeadOid, handoff.observedTreeOid,
      handoff.reasonCode, handoff.explanation].some((field) => field !== "")
    || handoff.status === "CONFIRMED" && (handoff.targetBranch === "" || receipt === undefined
      || handoff.observedHeadOid !== receipt.commitOid || handoff.observedTreeOid !== receipt.treeOid
      || handoff.reasonCode !== "" || handoff.explanation !== "")
    || handoff.status === "UNKNOWN" && (handoff.reasonCode === "" || handoff.explanation === "")
    || attempted && (handoff.status !== "CONFIRMED" && handoff.status !== "UNKNOWN"
      || verification.attemptId === "" || verification.verifierSpecRef === ""
      || verification.originalCommandDigest === "" || verification.targetTreeOid === ""
      || verification.expectedWorkspaceDigest === "" || receipt === undefined
      || verification.targetTreeOid !== receipt.treeOid)
    || !attempted && (verification.attemptId !== "" || verification.evidenceRef !== ""
      || verification.observedWorkspaceDigest !== "")
    || local && [verification.verifierSpecRef, verification.originalCommandDigest, verification.targetTreeOid,
      verification.expectedWorkspaceDigest, verification.reasonCode, verification.explanation].some((field) => field !== "")
    || verification.status === "PASSED" && (verification.evidenceRef === ""
      || verification.expectedWorkspaceDigest !== verification.observedWorkspaceDigest
      || verification.reasonCode !== "" || verification.explanation !== "")
    || verification.status === "FAILED" && (verification.evidenceRef === ""
      || verification.reasonCode === "" || verification.explanation === "")
    || verification.status === "UNKNOWN" && (verification.reasonCode === "" || verification.explanation === "")
    || verification.status === "UNAVAILABLE" && (verification.verifierSpecRef !== ""
      || verification.originalCommandDigest !== "" || verification.targetTreeOid !== ""
      || verification.expectedWorkspaceDigest !== "" || verification.reasonCode === "" || verification.explanation === "")
    || verification.status === "RUNNING" && (verification.reasonCode !== "" || verification.explanation !== "")) return false;
  const complete = receipt !== undefined
    && (local || handoff.status === "CONFIRMED" && verification.status === "PASSED");
  return value.deliveryComplete === complete;
}

export function assertGitPushParams(params: GitPushParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["operationId", "sessionId", "runId", "remote", "remoteLocation", "branch", "remoteRef",
      "expectedLocalOid", "expectedRemoteOid", "previewDigest"])
    || !isCanonicalUuid(params.operationId)
    || !isCanonicalText(params.sessionId, 160)
    || !isBoundedText(params.runId, 160)
    || !isBoundedDisplayText(params.remote, 256, false)
    || !isBoundedDisplayText(params.remoteLocation, 2_048, false)
    || !isBoundedDisplayText(params.branch, 512, false)
    || !isGitBranchRef(params.remoteRef)
    || !isGitOid(params.expectedLocalOid)
    || !isOptionalGitOid(params.expectedRemoteOid)
    || !isSha256(params.previewDigest)) {
    throw violation("client.params-invalid", "Git Push requires one exact Java-issued preview and operation identity");
  }
}

export function isGitPushReceipt(value: unknown, sessionId: string, runId: string): value is GitPushReceipt {
  return isRecord(value)
    && hasExactKeys(value, ["sessionId", "runId", "remote", "remoteLocation", "branch", "remoteRef", "commitOid",
      "previousRemoteOid", "observedAt"])
    && value.sessionId === sessionId
    && value.runId === runId
    && isBoundedDisplayText(value.remote, 256, false)
    && isBoundedDisplayText(value.remoteLocation, 2_048, false)
    && isBoundedDisplayText(value.branch, 512, false)
    && isGitBranchRef(value.remoteRef)
    && isGitOid(value.commitOid)
    && isOptionalGitOid(value.previousRemoteOid)
    && isIsoInstant(value.observedAt);
}

export function assertGitPushPreviewResult(
  value: unknown,
  params: GitPushPreviewParams,
  initialized: InitializeResult | undefined,
): GitPushPreviewResult {
  assertGitPushPreviewParams(params);
  if (initialized?.capabilities.gitDelivery !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["outcome", "sessionId", "runId", "remote", "remoteLocation", "branch", "remoteRef", "localOid",
      "remoteOid", "previewDigest", "receipt", "reasonCode", "explanation"])
    || typeof value.outcome !== "string"
    || !["READY", "ALREADY_PUSHED", "UNAVAILABLE"].includes(value.outcome)
    || value.sessionId !== params.sessionId
    || value.runId !== params.runId
    || !isBoundedDisplayText(value.remote, 256, true)
    || !isBoundedDisplayText(value.remoteLocation, 2_048, true)
    || !isBoundedDisplayText(value.branch, 512, true)
    || !(value.remoteRef === "" || isGitBranchRef(value.remoteRef))
    || !isOptionalGitOid(value.localOid)
    || !isOptionalGitOid(value.remoteOid)
    || !isOptionalSha256(value.previewDigest)
    || !Array.isArray(value.receipt)
    || value.receipt.length > 1
    || !value.receipt.every((receipt) => isGitPushReceipt(receipt, params.sessionId, params.runId))
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation("client.result-invalid", "Git Push preview returned invalid or mismatched remote facts");
  }
  const identity = value.remote !== "" && value.remoteLocation !== "" && value.branch !== ""
    && value.remoteRef !== "" && value.localOid !== "";
  const ready = value.outcome === "READY";
  const pushed = value.outcome === "ALREADY_PUSHED";
  if (ready !== (identity && value.previewDigest !== "")
    || ready && (value.receipt.length !== 0 || value.reasonCode !== "" || value.explanation !== "")
    || pushed !== (value.receipt.length === 1)
    || pushed && (!identity || value.previewDigest !== "" || value.reasonCode !== "" || value.explanation !== "")
    || value.outcome === "UNAVAILABLE" && (identity || value.remoteOid !== "" || value.previewDigest !== ""
      || value.receipt.length !== 0 || value.reasonCode === "" || value.explanation === "")) {
    throw violation("client.result-invalid", "Git Push preview returned inconsistent outcome fields");
  }
  return value as unknown as GitPushPreviewResult;
}

export function assertGitPushResult(
  value: unknown,
  params: GitPushParams,
  initialized: InitializeResult | undefined,
): GitPushResult {
  assertGitPushParams(params);
  if (initialized?.capabilities.gitDelivery !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["outcome", "operationId", "sessionId", "runId", "currentRemoteOid", "receipt",
      "reasonCode", "explanation"])
    || typeof value.outcome !== "string"
    || !["PUSHED", "ALREADY_PUSHED", "STALE", "NOT_PUSHED", "UNKNOWN"].includes(value.outcome)
    || value.operationId !== params.operationId
    || value.sessionId !== params.sessionId
    || value.runId !== params.runId
    || !isOptionalGitOid(value.currentRemoteOid)
    || !Array.isArray(value.receipt)
    || value.receipt.length > 1
    || !value.receipt.every((receipt) => isGitPushReceipt(receipt, params.sessionId, params.runId)
      && receipt.remote === params.remote && receipt.remoteLocation === params.remoteLocation
      && receipt.branch === params.branch && receipt.remoteRef === params.remoteRef
      && receipt.commitOid === params.expectedLocalOid
      && (value.outcome !== "PUSHED" || receipt.previousRemoteOid === params.expectedRemoteOid))
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation("client.result-invalid", "Git Push returned invalid or mismatched settlement facts");
  }
  const pushed = value.outcome === "PUSHED" || value.outcome === "ALREADY_PUSHED";
  if (pushed !== (value.receipt.length === 1)
    || pushed && (value.currentRemoteOid === "" || value.reasonCode !== "" || value.explanation !== "")
    || !pushed && (value.reasonCode === "" || value.explanation === "")) {
    throw violation("client.result-invalid", "Git Push returned inconsistent settlement fields");
  }
  return value as unknown as GitPushResult;
}

export function assertGitPullRequestPreviewParams(params: GitPullRequestPreviewParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["sessionId", "runId"])
    || !isCanonicalText(params.sessionId, 160)
    || !isBoundedText(params.runId, 160)) {
    throw violation("client.params-invalid", "Pull-request preview requires one exact bounded Session run");
  }
}

export function assertGitPullRequestParams(params: GitPullRequestParams): void {
  if (!isRecord(params)
    || !hasExactKeys(params, ["operationId", "sessionId", "runId", "host", "repository", "baseBranch",
      "headBranch", "expectedCommitOid", "expectedPreviousRequestNumber", "title", "body", "draft",
      "previewDigest"])
    || !isCanonicalUuid(params.operationId)
    || !isCanonicalText(params.sessionId, 160)
    || !isBoundedText(params.runId, 160)
    || !isBoundedDisplayText(params.host, 253, false)
    || !isBoundedDisplayText(params.repository, 512, false)
    || !isBoundedDisplayText(params.baseBranch, 512, false)
    || !isBoundedDisplayText(params.headBranch, 512, false)
    || !isGitOid(params.expectedCommitOid)
    || !isIntegerInRange(params.expectedPreviousRequestNumber, 0, Number.MAX_SAFE_INTEGER)
    || !isBoundedDisplayText(params.title, 256, false)
    || !isBoundedTaskBriefText(params.body, 32_768, false)
    || typeof params.draft !== "boolean"
    || !isSha256(params.previewDigest)) {
    throw violation("client.params-invalid", "Pull-request creation requires one exact Java-issued preview");
  }
}

export function isGitPullRequestReceipt(
  value: unknown,
  params: { readonly sessionId: string; readonly runId: string },
): value is GitPullRequestReceipt {
  return isRecord(value)
    && hasExactKeys(value, ["number", "url", "host", "repository", "baseBranch", "headBranch", "commitOid",
      "title", "draft", "state", "observedAt"])
    && isIntegerInRange(value.number, 1, Number.MAX_SAFE_INTEGER)
    && isSecureExternalUrl(value.url)
    && isBoundedDisplayText(value.host, 253, false)
    && isBoundedDisplayText(value.repository, 512, false)
    && isBoundedDisplayText(value.baseBranch, 512, false)
    && isBoundedDisplayText(value.headBranch, 512, false)
    && isGitOid(value.commitOid)
    && isBoundedDisplayText(value.title, 256, false)
    && typeof value.draft === "boolean"
    && (value.state === "OPEN" || value.state === "CLOSED" || value.state === "MERGED")
    && isIsoInstant(value.observedAt)
    && params.sessionId.length > 0 && params.runId.length > 0;
}

export function assertGitPullRequestPreviewResult(
  value: unknown,
  params: GitPullRequestPreviewParams,
  initialized: InitializeResult | undefined,
): GitPullRequestPreviewResult {
  assertGitPullRequestPreviewParams(params);
  if (initialized?.capabilities.gitDelivery !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["outcome", "sessionId", "runId", "host", "repository", "baseBranch", "headBranch",
      "commitOid", "previousRequestNumber", "suggestedTitle", "suggestedBody", "previewDigest", "receipt",
      "reasonCode", "explanation"])
    || typeof value.outcome !== "string"
    || !["READY", "ALREADY_EXISTS", "UNAVAILABLE"].includes(value.outcome)
    || value.sessionId !== params.sessionId
    || value.runId !== params.runId
    || !isBoundedDisplayText(value.host, 253, true)
    || !isBoundedDisplayText(value.repository, 512, true)
    || !isBoundedDisplayText(value.baseBranch, 512, true)
    || !isBoundedDisplayText(value.headBranch, 512, true)
    || !isOptionalGitOid(value.commitOid)
    || !isIntegerInRange(value.previousRequestNumber, 0, Number.MAX_SAFE_INTEGER)
    || !isBoundedDisplayText(value.suggestedTitle, 256, true)
    || !isBoundedTaskBriefText(value.suggestedBody, 32_768, true)
    || !isOptionalSha256(value.previewDigest)
    || !Array.isArray(value.receipt)
    || value.receipt.length > 1
    || !value.receipt.every((receipt) => isGitPullRequestReceipt(receipt, params))
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation("client.result-invalid", "Pull-request preview returned invalid or mismatched hosted facts");
  }
  const identity = value.host !== "" && value.repository !== "" && value.baseBranch !== ""
    && value.headBranch !== "" && value.commitOid !== "";
  const ready = value.outcome === "READY";
  const existing = value.outcome === "ALREADY_EXISTS";
  if (ready !== (identity && value.suggestedTitle !== "" && value.suggestedBody !== ""
      && value.previewDigest !== "")
    || ready && (value.receipt.length !== 0 || value.reasonCode !== "" || value.explanation !== "")
    || existing !== (value.receipt.length === 1)
    || existing && (!identity || value.previewDigest !== "" || value.reasonCode !== "" || value.explanation !== "")
    || value.outcome === "UNAVAILABLE" && (identity || value.previousRequestNumber !== 0
      || value.suggestedTitle !== "" || value.suggestedBody !== "" || value.previewDigest !== ""
      || value.receipt.length !== 0 || value.reasonCode === "" || value.explanation === "")) {
    throw violation("client.result-invalid", "Pull-request preview returned inconsistent outcome fields");
  }
  return value as unknown as GitPullRequestPreviewResult;
}

export function assertGitPullRequestResult(
  value: unknown,
  params: GitPullRequestParams,
  initialized: InitializeResult | undefined,
): GitPullRequestResult {
  assertGitPullRequestParams(params);
  if (initialized?.capabilities.gitDelivery !== true
    || !isRecord(value)
    || !hasExactKeys(value, ["outcome", "operationId", "sessionId", "runId", "receipt", "reasonCode",
      "explanation"])
    || typeof value.outcome !== "string"
    || !["CREATED", "ALREADY_CREATED", "STALE", "NOT_CREATED", "UNKNOWN"].includes(value.outcome)
    || value.operationId !== params.operationId
    || value.sessionId !== params.sessionId
    || value.runId !== params.runId
    || !Array.isArray(value.receipt)
    || value.receipt.length > 1
    || !value.receipt.every((receipt) => isGitPullRequestReceipt(receipt, params)
      && receipt.host === params.host && receipt.repository === params.repository
      && receipt.baseBranch === params.baseBranch && receipt.headBranch === params.headBranch
      && receipt.commitOid === params.expectedCommitOid
      && (value.outcome !== "CREATED" || (receipt.title === params.title && receipt.draft === params.draft)))
    || !isBoundedDisplayText(value.reasonCode, 128, true)
    || !isBoundedDisplayText(value.explanation, 1_024, true)) {
    throw violation("client.result-invalid", "Pull-request creation returned invalid or mismatched settlement facts");
  }
  const created = value.outcome === "CREATED" || value.outcome === "ALREADY_CREATED";
  if (created !== (value.receipt.length === 1)
    || created && (value.reasonCode !== "" || value.explanation !== "")
    || !created && (value.reasonCode === "" || value.explanation === "")) {
    throw violation("client.result-invalid", "Pull-request creation returned inconsistent settlement fields");
  }
  return value as unknown as GitPullRequestResult;
}

export function isGitDeliveryFiles(value: unknown, maximum: number): value is readonly GitDeliveryFile[] {
  if (!Array.isArray(value) || value.length > maximum) return false;
  const paths = new Set<string>();
  for (const file of value) {
    if (!isRecord(file)
      || !hasExactKeys(file, ["path", "status", "additions", "deletions"])
      || !isWorkspaceRelativePath(file.path)
      || (file.status !== "ADDED" && file.status !== "MODIFIED" && file.status !== "DELETED")
      || !isIntegerInRange(file.additions, -1, 10_000_000)
      || !isIntegerInRange(file.deletions, -1, 10_000_000)
      || ((file.additions === -1) !== (file.deletions === -1))
      || paths.has(file.path)) return false;
    paths.add(file.path);
  }
  return true;
}

export function isGitCommitReceipt(
  value: unknown,
  expected: GitDeliveryPreviewParams,
): value is GitCommitReceipt {
  return isRecord(value)
    && hasExactKeys(value, [
      "operationId",
      "sessionId",
      "runId",
      "commitOid",
      "parentOid",
      "treeOid",
      "branch",
      "message",
      "committedAt",
    ])
    && isCanonicalUuid(value.operationId)
    && value.sessionId === expected.sessionId
    && value.runId === expected.runId
    && isGitOid(value.commitOid)
    && isGitOid(value.parentOid)
    && isGitOid(value.treeOid)
    && isBoundedDisplayText(value.branch, 512, false)
    && isBoundedTaskBriefText(value.message, 8_192, false)
    && value.message === String(value.message).trim()
    && isIsoInstant(value.committedAt);
}

export function isGitOid(value: unknown): value is string {
  return typeof value === "string" && /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/u.test(value);
}

export function isOptionalGitOid(value: unknown): value is string {
  return value === "" || isGitOid(value);
}

export function isGitBranchRef(value: unknown): value is string {
  return typeof value === "string"
    && value.length <= 1_024
    && value.startsWith("refs/heads/")
    && !value.endsWith("/")
    && !value.includes("..")
    && !value.includes("@{")
    && !value.endsWith(".")
    && !value.endsWith(".lock")
    && !/[\s~^:?*[\\]/u.test(value);
}
