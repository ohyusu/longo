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
    currentHeadOid: params.expectedHeadOid, receipt: [] as readonly unknown[], reasonCode: "git.commit-outcome-unknown",
    explanation: "The original delivery could not be confirmed", deliveryComplete: false,
    targetHandoff: { status: "UNKNOWN" }, targetVerification: { status: "NOT_STARTED" } };
}
function fixture(storage = intentStorage(), review = reviewRef) {
  const deliveryCommit = vi.fn(async (params: SessionDeliveryCommitParams) => unconfirmed(params));
  const deliveryReconcile = vi.fn(async (params: SessionDeliveryCommitParams) => unconfirmed(params));
  const client = sessionClient({ deliveryCommit, deliveryReconcile,
    workspaceReview: async () => ({ ...session, reviewRef: review }),
    deliveryPreview: async () => ({ ...session, reviewRef: review, outcome: "READY",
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

async function prepareDelivery(store: SessionControlStore): Promise<void> {
  await store.select(session);
  await store.reviewWorkspace();
  await store.previewDelivery();
}

test("opening an old portable reference preserves another tab's unconfirmed delivery for recovery", async () => {
  const storage = intentStorage();
  const first = fixture(storage); const reopened = fixture(storage);
  await prepareDelivery(first.store);
  await first.store.commitDelivery("First review");
  const original = first.deliveryCommit.mock.calls[0]![0];

  await reopened.store.openReference(JSON.stringify({ version: 1, ref: session, deliveryIntents: [] }));
  expect(fixture(storage).store.getSnapshot().deliveryIntents).toEqual([original]);
  const recovered = reopened.store.getSnapshot().deliveryIntents[0]!;
  expect(recovered).toEqual(original);
  expect(JSON.parse(reopened.store.exportReference()!).deliveryIntents).toEqual([original]);
  expect(reopened.deliveryCommit).not.toHaveBeenCalled();

  await reopened.store.reconcileDelivery(recovered);
  expect(reopened.deliveryReconcile).toHaveBeenCalledExactlyOnceWith(original);
  await reopened.store.retryDelivery(recovered);
  expect(reopened.deliveryCommit).toHaveBeenCalledExactlyOnceWith(original);
});

test("two tabs offering the same review retain and dispatch just one original operation", async () => {
  const storage = intentStorage(); const first = fixture(storage); const second = fixture(storage);
  await Promise.all([prepareDelivery(first.store), prepareDelivery(second.store)]);
  await Promise.all([first.store.commitDelivery("First review"), second.store.commitDelivery("Another message")]);

  const offers = [...first.deliveryCommit.mock.calls, ...second.deliveryCommit.mock.calls];
  expect(offers).toHaveLength(1);
  const other = first.deliveryCommit.mock.calls.length ? second : first;
  expect(other.store.getSnapshot().diagnostic).toContain("already has an original delivery");
  const original = other.store.getSnapshot().deliveryIntents[0]!;
  expect(original).toEqual(offers[0]![0]);
  expect(fixture(storage).store.getSnapshot().deliveryIntents).toEqual([original]);
  await other.store.reconcileDelivery(original);
  expect(other.deliveryReconcile).toHaveBeenCalledExactlyOnceWith(original);
});

test("concurrent deliveries of different reviews both survive a fresh workbench", async () => {
  const storage = intentStorage(); const first = fixture(storage); const second = fixture(storage, `sha256:${"e".repeat(64)}`);
  await Promise.all([prepareDelivery(first.store), prepareDelivery(second.store)]);
  await Promise.all([first.store.commitDelivery("First review"), second.store.commitDelivery("Second review")]);

  expect(first.deliveryCommit).toHaveBeenCalledTimes(1);
  expect(second.deliveryCommit).toHaveBeenCalledTimes(1);
  const originals = fixture(storage).store.getSnapshot().deliveryIntents;
  expect(originals).toHaveLength(2);
  expect(originals).toEqual(expect.arrayContaining([first.deliveryCommit.mock.calls[0]![0], second.deliveryCommit.mock.calls[0]![0]]));
});

test("a stale tab refuses a conflicting portable delivery without replacing the acquired original", async () => {
  const storage = intentStorage(); const first = fixture(storage); const second = fixture(storage);
  await prepareDelivery(first.store);
  await first.store.commitDelivery("First review");
  const original = first.deliveryCommit.mock.calls[0]![0];
  const conflict = { ...original, message: "Altered message" };
  await second.store.openReference(JSON.stringify({ version: 1, ref: session, deliveryIntents: [conflict] }));

  expect(second.store.getSnapshot().diagnostic).toContain("Conflicting original delivery reference");
  expect(second.store.getSnapshot().selection).toBeUndefined();
  expect(fixture(storage).store.getSnapshot().deliveryIntents).toEqual([original]);
  expect(second.deliveryCommit).not.toHaveBeenCalled();
});

test("an import waiting for another tab's lock leaves a newly selected task alone", async () => {
  const storage = intentStorage();
  let unlock!: () => void;
  const waiting = new Promise<void>(resolve => { unlock = resolve; });
  const lockedStorage = { ...storage, async withLock<T>(key: string, update: () => T): Promise<T> {
    expect(key).toBe(deliveryStorageKey);
    await waiting;
    return update();
  } };
  const tab = fixture(lockedStorage);
  const pending = tab.store.openReference(JSON.stringify({ version: 1, ref: session, deliveryIntents: [originalDelivery()] }));
  const other = { ...session, sessionId: "selected-while-waiting" };
  await tab.store.select(other);
  unlock();
  await pending;

  expect(tab.store.getSnapshot().selection).toEqual(other);
  expect(tab.store.getSnapshot().deliveryIntents).toEqual([]);
  expect(storage.getItem(deliveryStorageKey)).toBeNull();
  expect(tab.deliveryCommit).not.toHaveBeenCalled();
});

test("a failed delivery journal write preserves the other tab's original and offers no new commit", async () => {
  const storage = intentStorage();
  const first = fixture(storage); const second = fixture(storage, `sha256:${"e".repeat(64)}`);
  await Promise.all([prepareDelivery(first.store), prepareDelivery(second.store)]);
  await first.store.commitDelivery("First review");
  const original = first.deliveryCommit.mock.calls[0]![0];
  vi.spyOn(storage, "setItem").mockImplementation(() => { throw new Error("storage quota exhausted"); });

  await second.store.commitDelivery("Second review");
  expect(second.store.getSnapshot().diagnostic).toContain("storage quota exhausted");
  expect(second.deliveryCommit).not.toHaveBeenCalled();
  expect(fixture(storage).store.getSnapshot().deliveryIntents).toEqual([original]);
});

test.each(["scope", "sessionId", "previewDigest"] as const)("commit message drafts stay with the reviewed delivery when %s changes", async field => {
  const first = { ...session, previewDigest: "c".repeat(64) };
  const second = { ...first, [field]: field === "previewDigest" ? "e".repeat(64) : "another" };
  let target = first;
  const workspaceReview = async () => ({ scope: target.scope, sessionId: target.sessionId, reviewRef, files: [],
    verification: { status: "VERIFIED", kind: "TEST", turnId: turnTarget.turnId } });
  const deliveryPreview = async () => ({ ...target, reviewRef, outcome: "READY", files: [], branch: "main",
    headOid: "a".repeat(40), treeOid: "b".repeat(40), suggestedMessage: target === first ? "Deliver A" : "Deliver B" });
  const deliveryCommit = vi.fn(async (params: SessionDeliveryCommitParams) => unconfirmed(params));
  const { client } = sessionClient({ workspaceReview, deliveryPreview, deliveryCommit });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  async function preview(next: typeof first) {
    target = next;
    await act(async () => {
      await store.select({ scope: next.scope, sessionId: next.sessionId });
      await store.reviewWorkspace();
      await store.previewDelivery();
    });
  }
  const input = () => screen.getByRole("textbox", { name: "Commit message" }) as HTMLInputElement;
  await preview(first);
  fireEvent.change(input(), { target: { value: "Message for A only" } });
  await preview(second);
  expect(input().value).toBe("");
  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Commit reviewed changes" })); });
  expect(deliveryCommit.mock.calls[0]?.[0]).toMatchObject({ ...second, message: "Deliver B" });
  await preview(first);
  expect(input().value).toBe("Message for A only");
});

test.each([0, 1, 128])("a full journal preserves %i unresolved originals on the next delivery", async (pending) => {
  const storage = intentStorage();
  const originals = Array.from({ length: 128 }, (_, index) => ({
    ...originalDelivery(), reviewRef: "sha256:" + index.toString(16).padStart(64, "0"),
    operationId: "11111111-1111-4111-8111-" + index.toString(16).padStart(12, "0"),
  }));
  // A different tab filled the journal after this page opened. Re-reading
  // its immutable records twice must not depend on JS object identity.
  const first = fixture(storage);
  await prepareDelivery(first.store);
  storage.setItem(deliveryStorageKey, JSON.stringify(originals));
  const other = fixture(storage);
  first.deliveryReconcile.mockImplementation(async (p) => {
    if (originals.slice(0, pending).some((old) => old.operationId === p.operationId)) return unconfirmed(p);
    return { ...unconfirmed(p), outcome: "COMMITTED", deliveryComplete: true,
      receipt: [{ ...p, parentOid: p.expectedHeadOid, treeOid: p.expectedTreeOid }] };
  });
  await first.store.commitDelivery("Next reviewed change");
  const saved = fixture(storage).store.getSnapshot().deliveryIntents;
  expect(saved).toHaveLength(128);
  expect(saved.slice(0, pending)).toEqual(originals.slice(0, pending));
  expect(first.deliveryCommit).toHaveBeenCalledTimes(pending < 128 ? 1 : 0);
  await other.store.select(session);
  expect(JSON.parse(other.store.exportReference()!).deliveryIntents).toEqual(saved);
});
