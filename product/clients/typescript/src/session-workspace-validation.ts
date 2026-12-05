import { hasExactKeys, isRecord, isSha256, isOptionalSha256, isCanonicalUuid, isIsoInstant,
  isBoundedDisplayText, isBoundedTaskBriefText, isWorkspaceRelativePath, violation } from "./protocol-value-validation.js";
import { isGitOid, isOptionalGitOid, isGitDeliveryFiles, isGitTargetProjection } from "./delivery-protocol-validation.js";

type WorkspaceMethod = "session/workspaceReview" | "session/deliveryPreview" | "session/deliveryCommit" | "session/deliveryReconcile";
const ref = (value: unknown): value is string => typeof value === "string" && /^sha256:[a-f0-9]{64}$/u.test(value);
const opaque = (value: unknown): value is string => typeof value === "string" && /^[A-Za-z0-9._~-]{1,256}$/u.test(value);
function fail(): never { throw violation("client.session-workspace-invalid", "Session workspace facts failed original identity or state checks"); }
function object(value: unknown): Record<string, unknown> { if (!isRecord(value)) fail(); return value; }
function exact(value: Record<string, unknown>, fields: readonly string[]): void { if (!hasExactKeys(value, fields)) fail(); }

/** Validates public Session identity directly; no Local Run or storage alias is synthesized. */
export function validateSessionWorkspaceResult(method: WorkspaceMethod, params: unknown, value: unknown): unknown {
  const p = object(params), r = object(value);
  if (!opaque(p.scope) || !opaque(p.sessionId) || r.scope !== p.scope || r.sessionId !== p.sessionId || !ref(r.reviewRef)) fail();
  if (method === "session/workspaceReview") {
    exact(r, ["scope", "sessionId", "reviewRef", "baseCommit", "workspaceDigest", "files", "verification"]);
    if (!isGitOid(r.baseCommit) || !isSha256(r.workspaceDigest) || !Array.isArray(r.files) || r.files.length > 256) fail();
    const paths = new Set<string>(); let bytes = 0;
    for (const raw of r.files) {
      const f = object(raw); exact(f, ["path", "baselineDigest", "currentDigest", "additions", "deletions", "patch"]);
      if (!isWorkspaceRelativePath(f.path) || f.path === "." || f.path.split("/").some(v => v === ".." || v === "." || v === "")
        || paths.has(f.path) || f.baselineDigest !== "absent" && !isSha256(f.baselineDigest)
        || f.currentDigest !== "absent" && !isSha256(f.currentDigest) || f.baselineDigest === f.currentDigest
        || !Number.isSafeInteger(f.additions) || Number(f.additions) < -1 || !Number.isSafeInteger(f.deletions) || Number(f.deletions) < -1
        || (f.additions === -1) !== (f.deletions === -1) || typeof f.patch !== "string") fail();
      const size = new TextEncoder().encode(f.patch).length; bytes += size;
      if (size > 262144 || bytes > 524288) fail(); paths.add(f.path);
    }
    const v = object(r.verification); exact(v, ["status", "kind", "commandDigest", "turnId", "executionId", "preparedCallRef", "reasonCode"]);
    if (v.status !== "VERIFIED" && v.status !== "UNAVAILABLE" || !isBoundedDisplayText(v.kind, 128, true)
      || !isOptionalSha256(v.commandDigest) || v.turnId !== "" && !opaque(v.turnId) || v.executionId !== "" && !opaque(v.executionId)
      || v.preparedCallRef !== "" && !ref(v.preparedCallRef) || !isBoundedDisplayText(v.reasonCode, 128, true)) fail();
    const proof = [v.kind, v.commandDigest, v.turnId, v.executionId, v.preparedCallRef];
    if (v.status === "VERIFIED" ? proof.some(x => x === "") || v.reasonCode !== "" : proof.some(x => x !== "") || v.reasonCode === "") fail();
    return value;
  }
  if (r.reviewRef !== p.reviewRef || !Array.isArray(r.receipt) || r.receipt.length > 1) fail();
  for (const raw of r.receipt) {
    const receipt = object(raw); exact(receipt, ["scope", "sessionId", "reviewRef", "operationId", "commitOid", "parentOid", "treeOid", "branch", "message", "committedAt"]);
    if (receipt.scope !== p.scope || receipt.sessionId !== p.sessionId || receipt.reviewRef !== p.reviewRef
      || !isCanonicalUuid(receipt.operationId) || !isGitOid(receipt.commitOid) || !isGitOid(receipt.parentOid) || !isGitOid(receipt.treeOid)
      || !isBoundedDisplayText(receipt.branch, 512, false) || !isBoundedTaskBriefText(receipt.message, 8192, false)
      || !isIsoInstant(receipt.committedAt)) fail();
    if (method !== "session/deliveryPreview" && (receipt.operationId !== p.operationId || receipt.treeOid !== p.expectedTreeOid
      || receipt.parentOid !== p.expectedHeadOid || receipt.message !== p.message)) fail();
  }
  if (!isBoundedDisplayText(r.reasonCode, 128, true) || !isBoundedDisplayText(r.explanation, 1024, true)
    || object(r.targetHandoff).kind !== "MANAGED" || !isGitTargetProjection(r)) fail();
  if (method === "session/deliveryPreview") {
    exact(r, ["scope", "sessionId", "reviewRef", "outcome", "branch", "headOid", "treeOid", "previewDigest", "suggestedMessage", "verificationKind", "files", "receipt", "reasonCode", "explanation", "targetHandoff", "targetVerification", "deliveryComplete"]);
    if (!["READY", "ALREADY_COMMITTED", "UNAVAILABLE"].includes(String(r.outcome)) || !isBoundedDisplayText(r.branch, 512, true)
      || !isOptionalGitOid(r.headOid) || !isOptionalGitOid(r.treeOid) || !isOptionalSha256(r.previewDigest)
      || !isBoundedTaskBriefText(r.suggestedMessage, 8192, true) || !isBoundedDisplayText(r.verificationKind, 128, true)
      || !isGitDeliveryFiles(r.files, 256)) fail();
    const ready = r.outcome === "READY", committed = r.outcome === "ALREADY_COMMITTED";
    const fields = [r.branch, r.headOid, r.treeOid, r.previewDigest, r.suggestedMessage, r.verificationKind];
    if (ready ? fields.some(x => x === "") || r.files.length === 0 || r.receipt.length !== 0 || r.reasonCode !== "" || r.explanation !== ""
      : fields.some(x => x !== "") || r.files.length !== 0) fail();
    if (committed !== (r.receipt.length === 1) || committed && (r.reasonCode !== "" || r.explanation !== "")
      || r.outcome === "UNAVAILABLE" && (r.receipt.length !== 0 || r.reasonCode === "" || r.explanation === "")) fail();
  } else {
    exact(r, ["scope", "sessionId", "reviewRef", "outcome", "operationId", "currentHeadOid", "receipt", "reasonCode", "explanation", "targetHandoff", "targetVerification", "deliveryComplete"]);
    if (!["COMMITTED", "ALREADY_COMMITTED", "STALE", "NOT_COMMITTED", "UNKNOWN"].includes(String(r.outcome))
      || r.operationId !== p.operationId || !isCanonicalUuid(r.operationId) || !isOptionalGitOid(r.currentHeadOid)) fail();
    const committed = r.outcome === "COMMITTED" || r.outcome === "ALREADY_COMMITTED";
    if (committed !== (r.receipt.length === 1) || (committed ? r.reasonCode !== "" || r.explanation !== "" : r.reasonCode === "" || r.explanation === "")) fail();
  }
  return value;
}
