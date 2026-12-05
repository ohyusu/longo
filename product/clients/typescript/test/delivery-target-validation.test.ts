import { describe, expect, test } from "bun:test";
import type { InitializeResult } from "../../protocol/generated/app-protocol.js";
import { assertGitDeliveryCommitResult, assertGitDeliveryPreviewResult } from "../src/delivery-protocol-validation.js";

const initialized = { capabilities: { gitDelivery: true, maxGitDeliveryFiles: 256 } } as InitializeResult;
const params = { operationId: "123e4567-e89b-42d3-a456-426614174000", sessionId: "session", runId: "run",
  expectedHeadOid: "a".repeat(40), expectedTreeOid: "b".repeat(40), previewDigest: "d".repeat(64), message: "Reviewed change" };
const receipt = { operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
  parentOid: params.expectedHeadOid, treeOid: params.expectedTreeOid, commitOid: "c".repeat(40), branch: "isolated",
  message: params.message, committedAt: "2026-10-30T00:00:00Z" };
const handoff = { kind: "MANAGED", status: "CONFIRMED", targetBranch: "main", observedHeadOid: receipt.commitOid,
  observedTreeOid: receipt.treeOid, reasonCode: "", explanation: "" };
const verification = { status: "PASSED", attemptId: "original-attempt", verifierSpecRef: "1".repeat(64),
  originalCommandDigest: "2".repeat(64), targetTreeOid: receipt.treeOid, expectedWorkspaceDigest: "3".repeat(64),
  observedWorkspaceDigest: "3".repeat(64), evidenceRef: "4".repeat(64), reasonCode: "", explanation: "" };
function result() {
  return { outcome: "ALREADY_COMMITTED", operationId: params.operationId, sessionId: params.sessionId,
    runId: params.runId, currentHeadOid: receipt.commitOid, receipt: [receipt], reasonCode: "", explanation: "",
    targetHandoff: { ...handoff }, targetVerification: { ...verification }, deliveryComplete: true };
}
function notStarted() {
  return { status: "NOT_STARTED", attemptId: "", verifierSpecRef: "", originalCommandDigest: "", targetTreeOid: "",
    expectedWorkspaceDigest: "", observedWorkspaceDigest: "", evidenceRef: "", reasonCode: "", explanation: "" };
}
function previewOf(value: ReturnType<typeof result>) {
  return { outcome: "ALREADY_COMMITTED", sessionId: params.sessionId,
    runId: params.runId, branch: "", headOid: "", treeOid: "", previewDigest: "", suggestedMessage: "",
    verificationKind: "", files: [], receipt: value.receipt, reasonCode: "", explanation: "",
    targetHandoff: value.targetHandoff, targetVerification: value.targetVerification, deliveryComplete: value.deliveryComplete,
  };
}
function assertBoth(value: ReturnType<typeof result>) {
  const commit = assertGitDeliveryCommitResult(value, params, initialized);
  const preview = assertGitDeliveryPreviewResult(previewOf(value), { sessionId: params.sessionId, runId: params.runId }, initialized);
  expect(commit.receipt).toEqual([receipt]);
  expect(preview.deliveryComplete).toBe(commit.deliveryComplete);
}

describe("Git target delivery public facts", () => {
  test("confirms completion only with target and original verification evidence", () => assertBoth(result()));
  for (const status of ["NOT_STARTED", "OBJECTS_IMPORTED", "UNKNOWN"]) {
    test(`retains the source receipt while target handoff is ${status}`, () => {
      const value = result();
      value.targetHandoff = { ...handoff, status, observedHeadOid: "", observedTreeOid: "",
        reasonCode: status === "UNKNOWN" ? "git.target-unknown" : "", explanation: status === "UNKNOWN" ? "Target not observed" : "" };
      value.targetVerification = notStarted(); value.deliveryComplete = false;
      assertBoth(value);
    });
  }
  for (const status of ["RUNNING", "FAILED", "UNKNOWN"]) {
    test(`retains the source receipt and confirmed target when verification is ${status}`, () => {
      const value = result(); value.deliveryComplete = false;
      value.targetVerification = { ...verification, status,
        observedWorkspaceDigest: status === "FAILED" ? "5".repeat(64) : "", evidenceRef: status === "FAILED" ? verification.evidenceRef : "",
        reasonCode: status === "RUNNING" ? "" : "verify.unconfirmed", explanation: status === "RUNNING" ? "" : "Target verification did not pass" };
      assertBoth(value);
    });
  }
  test("keeps historical PASSED evidence when target drifts without declaring completion", () => {
    const value = result(); value.deliveryComplete = false;
    value.targetHandoff = { ...handoff, status: "UNKNOWN", observedHeadOid: "e".repeat(40),
      reasonCode: "git.target-drift", explanation: "The target moved after verification" };
    assertBoth(value);
  });
  test("unavailable observation retains the commit without inventing an unstarted attempt", () => {
    const value = result(); value.deliveryComplete = false;
    value.targetVerification = { ...notStarted(), status: "UNAVAILABLE", reasonCode: "verify.unavailable",
      explanation: "Original verification material could not be read" };
    assertBoth(value);
    value.targetHandoff = { ...handoff, status: "UNKNOWN", reasonCode: "git.target-unavailable",
      explanation: "Original target facts could not be read" };
    assertBoth(value);
    value.targetVerification.attemptId = "invented-attempt";
    expect(() => assertGitDeliveryCommitResult(value, params, initialized)).toThrow();
    expect(() => assertGitDeliveryPreviewResult(previewOf(value), { sessionId: params.sessionId, runId: params.runId }, initialized)).toThrow();
  });
  const corruptions: ReadonlyArray<readonly [string, (value: ReturnType<typeof result>) => void]> = [
    ["target head is another commit", value => { value.targetHandoff.observedHeadOid = "f".repeat(40); }],
    ["target tree differs", value => { value.targetHandoff.observedTreeOid = "f".repeat(40); }],
    ["verification binds another tree", value => { value.targetVerification.targetTreeOid = "f".repeat(40); }],
    ["workspace changed during verification", value => { value.targetVerification.observedWorkspaceDigest = "f".repeat(64); }],
    ["PASSED lacks evidence", value => { value.targetVerification.evidenceRef = ""; }],
    ["attempt lacks trusted specification", value => { value.targetVerification.verifierSpecRef = ""; }],
    ["attempt lacks original command digest", value => { value.targetVerification.originalCommandDigest = ""; }],
    ["completion lies about incomplete verification", value => { value.targetVerification = notStarted(); }],
    ["completion contradicts complete facts", value => { value.deliveryComplete = false; }],
    ["Managed is mislabeled local", value => { value.targetHandoff.kind = "LOCAL"; }],
    ["unknown verification status", value => { value.targetVerification.status = "SUCCESS"; }],
    ["verification without a prior confirmed handoff", value => { value.targetHandoff.status = "NOT_STARTED"; value.deliveryComplete = false; }],
    ["verification after only objects import", value => { value.targetHandoff.status = "OBJECTS_IMPORTED"; value.deliveryComplete = false; }],
  ];
  for (const [name, corrupt] of corruptions) test(`rejects ${name} in preview and commit`, () => {
    const value = result(); corrupt(value);
    expect(() => assertGitDeliveryCommitResult(value, params, initialized)).toThrow();
    expect(() => assertGitDeliveryPreviewResult(previewOf(value), { sessionId: params.sessionId, runId: params.runId }, initialized)).toThrow();
  });
  for (const field of ["branch", "headOid", "treeOid", "previewDigest", "suggestedMessage", "verificationKind"] as const) {
    test(`rejects a retained-receipt preview leaking candidate ${field}`, () => {
      const preview = previewOf(result());
      preview[field] = field.endsWith("Oid") ? "a".repeat(40) : field === "previewDigest" ? "1".repeat(64) : "old-candidate";
      expect(() => assertGitDeliveryPreviewResult(preview, { sessionId: params.sessionId, runId: params.runId }, initialized)).toThrow();
    });
  }
  test("requires explicit local routing with paired NOT_REQUIRED semantics", () => {
    const value = result(); value.targetHandoff = { kind: "LOCAL", status: "NOT_REQUIRED", targetBranch: "",
      observedHeadOid: "", observedTreeOid: "", reasonCode: "", explanation: "" };
    value.targetVerification = { ...notStarted(), status: "NOT_REQUIRED" }; assertBoth(value);
    const { targetHandoff: _omitted, ...legacy } = value;
    expect(() => assertGitDeliveryCommitResult(legacy, params, initialized)).toThrow();
  });
});
