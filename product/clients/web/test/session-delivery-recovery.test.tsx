import { expect, test, vi } from "vitest";
import { act, fireEvent, render, screen } from "@testing-library/react";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import type { SessionDeliveryCommitParams } from "@ohyusu/longo-app-client/client";
import { intentStorage, sessionAuthority, sessionClient, turnTarget } from "./runtime-fixtures/session-authority";

const deliveryStorageKey = "compileflow.original-session-deliveries.v1.parent";
const session = { scope: turnTarget.scope, sessionId: turnTarget.sessionId };
const reviewRef = `sha256:${"d".repeat(64)}`;
function originalDelivery(): SessionDeliveryCommitParams {
  return { ...session, reviewRef, operationId: "11111111-1111-4111-8111-111111111111",
    expectedHeadOid: "a".repeat(40), expectedTreeOid: "b".repeat(40), previewDigest: "c".repeat(64),
    message: "Deliver the reviewed original result" };
}
function unconfirmed(params: SessionDeliveryCommitParams) {
  return { ...session, reviewRef: params.reviewRef, operationId: params.operationId, outcome: "UNKNOWN",
    currentHeadOid: params.expectedHeadOid, receipt: [], reasonCode: "git.commit-outcome-unknown",
    explanation: "The original delivery could not be confirmed", deliveryComplete: false,
    targetHandoff: { status: "UNKNOWN" }, targetVerification: { status: "NOT_STARTED" } };
}
function fixture(storage = intentStorage()) {
  const deliveryCommit = vi.fn(async (params: SessionDeliveryCommitParams) => unconfirmed(params));
  const deliveryReconcile = vi.fn(async (params: SessionDeliveryCommitParams) => unconfirmed(params));
  const client = sessionClient({ deliveryCommit, deliveryReconcile,
    workspaceReview: async () => ({ ...session, reviewRef }),
    deliveryPreview: async () => ({ ...session, reviewRef, outcome: "READY",
      headOid: "a".repeat(40), treeOid: "b".repeat(40), previewDigest: "c".repeat(64),
      suggestedMessage: "Deliver the reviewed original result" }),
  });
  const store = new SessionControlStore(client.client, sessionAuthority, "parent", storage, () => {});
  return { store, client: client.client, deliveryCommit, deliveryReconcile, storage };
}
function retainedFixture() {
  const storage = intentStorage();
  storage.setItem(deliveryStorageKey, JSON.stringify([originalDelivery()]));
  return fixture(storage);
}

test("delivery retained before reaching the Host survives reload and is resent only by an explicit original retry", async () => {
  const f = fixture();
  f.deliveryCommit.mockImplementationOnce(async params => {
    expect(JSON.parse(f.storage.getItem(deliveryStorageKey)!)).toEqual([params]);
    throw new Error("connection lost before reaching Host");
  });
  await f.store.select(session); await f.store.reviewWorkspace(); await f.store.previewDelivery();
  await f.store.commitDelivery("Deliver the reviewed original result");
  const first = f.store.getSnapshot().deliveryIntents[0]!;
  const saved = f.storage.getItem(deliveryStorageKey);
  expect(Object.isFrozen(first)).toBe(true);
  expect(f.store.getSnapshot().diagnostic).toContain("connection lost before reaching Host");

  const restored = new SessionControlStore(f.client, sessionAuthority, "parent", f.storage, () => {});
  await restored.select(session); await restored.refresh();
  const original = restored.getSnapshot().deliveryIntents[0]!;
  expect(original).toEqual(first);
  expect(f.deliveryCommit).toHaveBeenCalledTimes(1);
  await restored.reconcileDelivery(original);
  expect(f.deliveryReconcile).toHaveBeenCalledExactlyOnceWith(original);
  expect(restored.getSnapshot().deliveryResult?.outcome).toBe("UNKNOWN");
  expect(f.deliveryCommit).toHaveBeenCalledTimes(1);

  await restored.retryDelivery(original);
  expect(f.deliveryCommit).toHaveBeenCalledTimes(2);
  expect(f.deliveryCommit.mock.calls[1]![0]).toBe(original);
  expect(f.deliveryCommit.mock.calls[1]![0]).toEqual(first);
  expect(restored.getSnapshot().deliveryIntents).toEqual([first]);
  expect(f.storage.getItem(deliveryStorageKey)).toBe(saved);
});

test("UNKNOWN offers separate observe and explicit retry actions using the retained delivery without a new preview", async () => {
  const f = retainedFixture(); await f.store.select(session);
  const original = f.store.getSnapshot().deliveryIntents[0]!;
  await f.store.reconcileDelivery(original); await f.store.refresh();
  expect(f.deliveryCommit).not.toHaveBeenCalled();
  vi.spyOn(f.store, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={f.store} /></ProductI18nProvider>);
  expect(screen.getByText("Delivery is not confirmed complete")).toBeTruthy();
  expect(f.deliveryCommit).not.toHaveBeenCalled();
  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Observe original delivery" })); });
  expect(f.deliveryReconcile).toHaveBeenCalledTimes(2);
  expect(f.deliveryCommit).not.toHaveBeenCalled();
  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Retry exact original delivery" })); });
  expect(f.deliveryCommit).toHaveBeenCalledExactlyOnceWith(original);
  expect(f.deliveryCommit.mock.calls[0]![0]).toBe(original);
  expect(f.store.getSnapshot().workspaceReview).toBeUndefined();
  expect(f.store.getSnapshot().deliveryPreview).toBeUndefined();
  expect(f.store.getSnapshot().deliveryIntents).toEqual([original]);
});

test("original delivery retry rejects reconstructed parameters and a different selected Session", async () => {
  const f = retainedFixture(); await f.store.select(session);
  const original = f.store.getSnapshot().deliveryIntents[0]!;
  await f.store.retryDelivery({ ...original, message: "replacement message" });
  await f.store.retryDelivery({ ...original });
  expect(f.deliveryCommit).not.toHaveBeenCalled();
  await f.store.select({ ...session, scope: "another-scope" });
  await f.store.retryDelivery(original);
  expect(f.deliveryCommit).not.toHaveBeenCalled();
  expect(f.store.getSnapshot().deliveryIntents[0]).toBe(original);
  expect(f.store.getSnapshot().diagnostic).toContain("Select the original delivery Session first");
});

test("pending original delivery retry blocks duplicate dispatch and selection changes", async () => {
  const f = retainedFixture(); await f.store.select(session);
  const original = f.store.getSnapshot().deliveryIntents[0]!;
  let finish!: (result: ReturnType<typeof unconfirmed>) => void;
  f.deliveryCommit.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  const pending = f.store.retryDelivery(original);
  expect(f.store.getSnapshot().busy).toBe(true);
  await expect(f.store.retryDelivery(original)).rejects.toThrow("Wait for the current Session operation");
  await f.store.select({ ...session, sessionId: "another-session" });
  expect(f.store.getSnapshot().selection).toEqual(session);
  expect(f.store.getSnapshot().diagnostic).toContain("Wait for the current Session operation");
  expect(f.deliveryCommit).toHaveBeenCalledExactlyOnceWith(original);
  finish(unconfirmed(original)); await pending;
  expect(f.store.getSnapshot().busy).toBe(false);
  expect(f.store.getSnapshot().selection).toEqual(session);
  expect(f.store.getSnapshot().deliveryIntents[0]).toBe(original);
});
