import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import type { SessionDeliveryCommitParams, SessionDeliveryCommitResult, SessionDeliveryPreviewResult } from "@ohyusu/longo-app-client/client";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { intentStorage, sessionAuthority, sessionClient } from "./runtime-fixtures/session-authority";

const session = { scope: "workspace-a", sessionId: "task" };
const first = original("a", "11111111-1111-4111-8111-111111111111");
const second = original("b", "22222222-2222-4222-8222-222222222222");
const failedCheck = "The target verification failed or changed the reviewed workspace";
const unknownHandoff = "The original target handoff is incomplete or its current workspace changed";

function original(hash: string, operationId: string): SessionDeliveryCommitParams {
  return { ...session, reviewRef: "sha256:" + hash.repeat(64), operationId, expectedHeadOid: "c".repeat(40),
    expectedTreeOid: "d".repeat(40), previewDigest: hash.repeat(64), message: "Reviewed change " + hash };
}
function settled(p: SessionDeliveryCommitParams): SessionDeliveryCommitResult {
  const failed = p.operationId === first.operationId;
  const oid = "e".repeat(40), digest = "a".repeat(64);
  return { scope: p.scope, sessionId: p.sessionId, reviewRef: p.reviewRef, operationId: p.operationId,
    outcome: "ALREADY_COMMITTED", currentHeadOid: oid, reasonCode: "", explanation: "", deliveryComplete: false,
    receipt: [{ scope: p.scope, sessionId: p.sessionId, reviewRef: p.reviewRef, operationId: p.operationId, branch: "review",
      commitOid: oid, parentOid: p.expectedHeadOid, treeOid: p.expectedTreeOid, message: p.message, committedAt: "2026-12-07T00:00:00Z" }],
    targetHandoff: { kind: "MANAGED", status: failed ? "CONFIRMED" : "UNKNOWN", targetBranch: "review", observedHeadOid: failed ? oid : "",
      observedTreeOid: failed ? p.expectedTreeOid : "", reasonCode: failed ? "" : "git.target-delivery-unconfirmed", explanation: failed ? "" : unknownHandoff },
    targetVerification: { status: failed ? "FAILED" : "NOT_STARTED", attemptId: failed ? "check-1" : "", verifierSpecRef: failed ? digest : "",
      originalCommandDigest: failed ? digest : "", targetTreeOid: failed ? p.expectedTreeOid : "", expectedWorkspaceDigest: failed ? digest : "",
      observedWorkspaceDigest: failed ? digest : "", evidenceRef: failed ? digest : "", reasonCode: failed ? "git.target-verification-failed" : "",
      explanation: failed ? failedCheck : "" } };
}

function workbench(extra: Record<string, unknown> = {}) {
  const observe = vi.fn(async (p: SessionDeliveryCommitParams) => settled(p));
  const retry = vi.fn(async (p: SessionDeliveryCommitParams) => settled(p));
  const { client } = sessionClient({ deliveryReconcile: observe, deliveryCommit: retry, ...extra });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  return { store, observe, retry };
}

test("after reopening two originals, observe and retry show the affected target stage on the exact delivery", async () => {
  const f = workbench();
  await act(() => f.store.openReference(JSON.stringify({ version: 1, ref: session, deliveryIntents: [first, second] })));
  const row = (id: string) => within(screen.getByRole("group", { name: "Original delivery: " + id }));
  await act(async () => { fireEvent.click(row(first.operationId).getByRole("button", { name: "Observe original delivery" })); });
  expect(f.observe).toHaveBeenCalledExactlyOnceWith(first);
  expect(f.retry).not.toHaveBeenCalled();
  expect(row(first.operationId).getByRole("status").textContent).toContain(failedCheck);
  expect(row(first.operationId).getByRole("status").textContent).toContain("git.target-verification-failed");
  expect(row(second.operationId).queryByRole("status")).toBeNull();

  await act(async () => { fireEvent.click(row(second.operationId).getByRole("button", { name: "Retry exact original delivery" })); });
  expect(f.retry).toHaveBeenCalledExactlyOnceWith(second);
  expect(row(second.operationId).getByRole("status").textContent).toContain(unknownHandoff);
  expect(row(second.operationId).getByRole("status").textContent).toContain("git.target-delivery-unconfirmed");
  expect(row(first.operationId).queryByRole("status")).toBeNull();

  const beforeCommit = settled(second);
  f.observe.mockResolvedValueOnce({ ...beforeCommit, outcome: "UNKNOWN", receipt: [], reasonCode: "git.commit-outcome-unknown",
    explanation: "The original commit could not be confirmed", targetHandoff: { ...beforeCommit.targetHandoff,
      status: "NOT_STARTED", reasonCode: "", explanation: "" } });
  await act(async () => { fireEvent.click(row(second.operationId).getByRole("button", { name: "Observe original delivery" })); });
  expect(row(second.operationId).getByRole("status").textContent).toContain("git.commit-outcome-unknown");
  expect(row(second.operationId).getByRole("status").textContent).not.toContain("git.target-delivery-unconfirmed");

  await act(() => f.store.select({ ...session, scope: "different-workspace" }));
  expect(screen.queryByRole("group", { name: "Original delivery: " + second.operationId })).toBeNull();
  expect(screen.queryByText(/git.commit-outcome-unknown/)).toBeNull();
});

test("an already committed preview exposes the observed target failure without creating a browser retry intent", async () => {
  const result = settled(first);
  const preview: SessionDeliveryPreviewResult = { ...session, reviewRef: first.reviewRef, outcome: "ALREADY_COMMITTED",
    branch: "", headOid: "", treeOid: "", previewDigest: "", suggestedMessage: "", verificationKind: "", files: [],
    receipt: result.receipt, targetHandoff: result.targetHandoff, targetVerification: result.targetVerification,
    reasonCode: "", explanation: "", deliveryComplete: false };
  const f = workbench({ workspaceReview: async () => ({ ...session, reviewRef: first.reviewRef, baseCommit: first.expectedHeadOid,
    files: [], verification: { status: "VERIFIED", kind: "TEST", turnId: "turn" } }), deliveryPreview: async () => preview });
  await act(() => f.store.select(session));
  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Review workspace" })); });
  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Preview delivery" })); });
  const status = screen.getByRole("status");
  expect(status.textContent).toContain(first.operationId);
  expect(status.textContent).toContain(failedCheck);
  expect(status.textContent).toContain("Delivery is not confirmed complete");
  expect(screen.queryByRole("button", { name: "Retry exact original delivery" })).toBeNull();
  expect(f.store.getSnapshot().deliveryIntents).toEqual([]);
  expect(f.retry).not.toHaveBeenCalled();
});
