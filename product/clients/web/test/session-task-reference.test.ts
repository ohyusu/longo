import { expect, test, vi } from "vitest";
import { SessionControlStore, type SessionIntentStorage } from "@/product/session/session-control-store";
import { browserSessionIntentStorage } from "@/product/session/session-journal-storage";
import type { SessionDeliveryCommitParams } from "@ohyusu/longo-app-client/client";
import { intentStorage, sessionAuthority, sessionClient, turnTarget } from "./runtime-fixtures/session-authority";

const deliveryStorageKey = "compileflow.original-session-deliveries.v1.parent";
function originalDelivery(index = 1, changes: Partial<SessionDeliveryCommitParams> = {}): SessionDeliveryCommitParams {
  const hex = index.toString(16).padStart(64, "0");
  return { scope: turnTarget.scope, sessionId: turnTarget.sessionId,
    reviewRef: `sha256:${hex}`, operationId: `00000000-0000-4000-8000-${index.toString(16).padStart(12, "0")}`,
    expectedHeadOid: "a".repeat(40), expectedTreeOid: "b".repeat(40), previewDigest: "c".repeat(64),
    message: "Deliver the reviewed original result", ...changes };
}
function fixture(storage: SessionIntentStorage = intentStorage()) {
  const deliveryCommit = vi.fn();
  const deliveryReconcile = vi.fn(async (params: SessionDeliveryCommitParams) => ({ ...params, outcome: "COMMITTED" }));
  const client = sessionClient({ deliveryCommit, deliveryReconcile });
  const navigate = vi.fn();
  const store = new SessionControlStore(client.client, sessionAuthority, "parent", storage, navigate);
  return { store, navigate, methods: client.methods, deliveryCommit, deliveryReconcile, storage };
}
function reference(deliveryIntents: readonly SessionDeliveryCommitParams[] = [originalDelivery()], ref = turnTarget): string {
  return JSON.stringify({ version: 1, ref, deliveryIntents });
}
function retained(entries: readonly SessionDeliveryCommitParams[]) {
  const storage = intentStorage(); storage.setItem(deliveryStorageKey, JSON.stringify(entries));
  return { storage, setItem: vi.spyOn(storage, "setItem") };
}
async function rejectsWithoutImport(text: string, entries: readonly SessionDeliveryCommitParams[] = []) {
  const saved = retained(entries); const target = fixture(saved.storage);
  const previous = target.store.getSnapshot().deliveryIntents;
  await target.store.openReference(text);
  expect(target.store.getSnapshot().diagnostic).toBeTruthy();
  expect(target.store.getSnapshot().selection).toBeUndefined();
  expect(target.store.getSnapshot().deliveryIntents).toBe(previous);
  expect(saved.setItem).not.toHaveBeenCalled();
  expect(target.navigate).not.toHaveBeenCalled();
  expect(target.methods.snapshot).not.toHaveBeenCalled();
  expect(target.methods.offer).not.toHaveBeenCalled();
  expect(target.deliveryCommit).not.toHaveBeenCalled();
  expect(target.deliveryReconcile).not.toHaveBeenCalled();
  return target;
}

test("portable reference restores the exact original delivery in empty storage and reconciles only on explicit action", async () => {
  const original = originalDelivery();
  const oldStorage = intentStorage(); oldStorage.setItem(deliveryStorageKey, JSON.stringify([original]));
  const source = fixture(oldStorage); await source.store.select(turnTarget);
  const text = source.store.exportReference();
  expect(text).toBeTypeOf("string");
  expect(JSON.parse(text!)).toEqual({ version: 1, ref: turnTarget, deliveryIntents: [original] });

  const fresh = fixture();
  await fresh.store.openReference(text!);
  expect(fresh.store.getSnapshot().selection).toEqual(turnTarget);
  expect(fresh.store.getSnapshot().deliveryIntents).toEqual([original]);
  expect(fresh.methods.offer).not.toHaveBeenCalled();
  expect(fresh.deliveryCommit).not.toHaveBeenCalled();
  expect(fresh.deliveryReconcile).not.toHaveBeenCalled();
  expect(fresh.methods.snapshot).toHaveBeenCalledWith({ scope: turnTarget.scope, sessionId: turnTarget.sessionId });
  expect(fresh.methods.turn).toHaveBeenCalledWith(turnTarget);
  const retained = fresh.store.getSnapshot().deliveryIntents[0]!;
  await fresh.store.reconcileDelivery(retained);
  expect(fresh.deliveryReconcile).toHaveBeenCalledExactlyOnceWith(original);
  expect(fresh.deliveryReconcile.mock.calls[0]![0]).toBe(retained);
  expect(fresh.deliveryCommit).not.toHaveBeenCalled();
  expect(fresh.methods.offer).not.toHaveBeenCalled();
  const restarted = fixture(fresh.storage);
  expect(restarted.store.getSnapshot().deliveryIntents).toEqual([original]);
  expect(restarted.deliveryCommit).not.toHaveBeenCalled();
  expect(restarted.deliveryReconcile).not.toHaveBeenCalled();
});

test("export has no reference before selection and includes only that Session's retained originals", async () => {
  const current = originalDelivery();
  const foreign = originalDelivery(2, { scope: "other-scope" });
  const otherSession = originalDelivery(3, { sessionId: "other-session" });
  const saved = retained([foreign, current, otherSession]); const source = fixture(saved.storage);
  expect(source.store.exportReference()).toBeUndefined();
  await source.store.select(turnTarget);
  expect(JSON.parse(source.store.exportReference()!)).toEqual({ version: 1, ref: turnTarget, deliveryIntents: [current] });
  expect(saved.setItem).not.toHaveBeenCalled();
  expect(source.deliveryCommit).not.toHaveBeenCalled();
  expect(source.deliveryReconcile).not.toHaveBeenCalled();
  expect(source.methods.offer).not.toHaveBeenCalled();
});

test("imports a Session-only reference without adding a synthetic Turn or delivery fields to SDK params", async () => {
  const session = { scope: turnTarget.scope, sessionId: turnTarget.sessionId };
  const target = fixture();
  await target.store.openReference(JSON.stringify({ version: 1, ref: session, deliveryIntents: [] }));
  expect(target.store.getSnapshot().selection).toEqual(session);
  expect(target.navigate).toHaveBeenCalledExactlyOnceWith(session);
  expect(target.methods.snapshot).toHaveBeenCalledExactlyOnceWith(session);
  expect(target.methods.workspaceReadiness).toHaveBeenCalledExactlyOnceWith(session);
  expect(target.methods.turn).not.toHaveBeenCalled();
  expect(target.methods.offer).not.toHaveBeenCalled();
});

test.each([
  ["unknown envelope field", { version: 1, ref: turnTarget, deliveryIntents: [], commandKey: "injected" }],
  ["unknown version", { version: 2, ref: turnTarget, deliveryIntents: [] }],
  ["string version", { version: "1", ref: turnTarget, deliveryIntents: [] }],
  ["missing delivery list", { version: 1, ref: turnTarget }],
  ["non-array delivery list", { version: 1, ref: turnTarget, deliveryIntents: {} }],
  ["extra Turn ref field", { version: 1, ref: { ...turnTarget, operationId: "injected" }, deliveryIntents: [] }],
  ["empty scope", { version: 1, ref: { ...turnTarget, scope: "" }, deliveryIntents: [] }],
  ["null Turn", { version: 1, ref: { ...turnTarget, turnId: null }, deliveryIntents: [] }],
  ["delivery field injection", { version: 1, ref: turnTarget, deliveryIntents: [{ ...originalDelivery(), retryOriginal: true }] }],
  ["delivery owner scope", { version: 1, ref: turnTarget, deliveryIntents: [originalDelivery(1, { scope: "other" })] }],
  ["delivery owner Session", { version: 1, ref: turnTarget, deliveryIntents: [originalDelivery(1, { sessionId: "other" })] }],
  ["invalid original operation", { version: 1, ref: turnTarget, deliveryIntents: [originalDelivery(1, { operationId: "replacement" })] }],
  ["untrimmed message", { version: 1, ref: turnTarget, deliveryIntents: [originalDelivery(1, { message: " changed " })] }],
] as const)("rejects %s without retaining or offering an operation", async (_label, payload) => {
  await rejectsWithoutImport(JSON.stringify(payload));
});

test.each([
  ["envelope version", () => reference().replace('"version":1', '"version":1,"\\u0076ersion":1')],
  ["reference scope", () => reference().replace('"scope":"scope"', '"scope":"scope","\\u0073cope":"scope"')],
  ["original operation", () => reference().replace('"operationId":', '"\\u006fperationId":"00000000-0000-4000-8000-000000000001","operationId":')],
] as const)("rejects a semantic duplicate JSON key in %s before native JSON parsing erases it", async (_label, payload) => {
  const target = await rejectsWithoutImport(payload());
  expect(target.store.getSnapshot().diagnostic).toMatch(/repeats object key/iu);
});

test("rejects excessive JSON nesting before publishing an imported task", async () => {
  const target = await rejectsWithoutImport('['.repeat(40) + '0' + ']'.repeat(40));
  expect(target.store.getSnapshot().diagnostic).toMatch(/nesting|depth/iu);
});

test("uses UTF-8 bytes for the 4 MiB import limit instead of JavaScript character count", async () => {
  const valid = reference([originalDelivery(1, { message: "界".repeat(8192) })]);
  const text = valid + " ".repeat(4_194_304 - valid.length);
  expect(text.length).toBe(4_194_304);
  expect(new TextEncoder().encode(text).length).toBeGreaterThan(4_194_304);
  const target = await rejectsWithoutImport(text);
  expect(target.store.getSnapshot().diagnostic).toMatch(/size/iu);
});

test.each([
  ["same operation twice", [originalDelivery(), originalDelivery()]],
  ["same review under two operations", [originalDelivery(), originalDelivery(2, { reviewRef: originalDelivery().reviewRef })]],
] as const)("rejects a single reference package containing %s", async (_label, deliveries) => {
  await rejectsWithoutImport(reference(deliveries));
});

test("reimport of an already retained exact operation is idempotent regardless of JSON property order", async () => {
  const original = originalDelivery(); const other = originalDelivery(2, { sessionId: "another-session" });
  const saved = retained([other, original]); const target = fixture(saved.storage);
  const originalObject = target.store.getSnapshot().deliveryIntents[1];
  const reordered = Object.fromEntries(Object.entries(original).reverse()) as unknown as SessionDeliveryCommitParams;
  await target.store.openReference(reference([reordered]));
  await target.store.openReference(reference([reordered]));
  expect(target.store.getSnapshot().deliveryIntents).toEqual([other, original]);
  expect(target.store.getSnapshot().deliveryIntents[1]).toBe(originalObject);
  expect(target.methods.offer).not.toHaveBeenCalled();
  expect(target.deliveryCommit).not.toHaveBeenCalled();
  expect(target.deliveryReconcile).not.toHaveBeenCalled();
});

test.each([
  ["reviewRef", { reviewRef: `sha256:${"d".repeat(64)}` }],
  ["expectedHeadOid", { expectedHeadOid: "d".repeat(40) }],
  ["expectedTreeOid", { expectedTreeOid: "e".repeat(40) }],
  ["previewDigest", { previewDigest: "f".repeat(64) }],
  ["message", { message: "a changed commit message" }],
] as const)("rejects an existing operation whose %s differs instead of replacing its original", async (_field, change) => {
  await rejectsWithoutImport(reference([originalDelivery(1, change)]), [originalDelivery()]);
});

test("rejects an existing operation rebound to a different matching envelope owner", async () => {
  const ref = { ...turnTarget, sessionId: "different-session" };
  await rejectsWithoutImport(reference([originalDelivery(1, { sessionId: ref.sessionId })], ref), [originalDelivery()]);
});

test("rejects a different operation for an already retained review", async () => {
  await rejectsWithoutImport(reference([originalDelivery(2, { reviewRef: originalDelivery().reviewRef })]), [originalDelivery()]);
});

test.each(["empty", "already stored"] as const)("opens a %s reference without a write lock", async mode => {
  const storage = browserSessionIntentStorage(localStorage, undefined);
  const target = fixture(storage);
  const original = originalDelivery();
  try {
    if (mode === "already stored") localStorage.setItem(deliveryStorageKey, JSON.stringify([original]));
    const write = vi.spyOn(storage, "setItem");
    const lock = vi.spyOn(storage, "withLock");
    const incoming = mode === "empty" ? [] : [original];
    await target.store.openReference(reference(incoming));
    expect(target.store.getSnapshot().selection).toEqual(turnTarget);
    expect(target.store.getSnapshot().deliveryIntents).toEqual(incoming);
    expect(target.methods.snapshot).toHaveBeenCalledOnce();
    expect(target.deliveryCommit).not.toHaveBeenCalled();
    expect(lock).not.toHaveBeenCalled();
    expect(write).not.toHaveBeenCalled();
  } finally { localStorage.removeItem(deliveryStorageKey); }
});

test.each([false, true])("rechecks the import after another tab writes under the lock (conflicting: %s)", async conflict => {
  const original = originalDelivery();
  const acquired = conflict ? { ...original, message: "A different original" } : original;
  const disk = intentStorage();
  const storage: SessionIntentStorage = {
    ...disk,
    async withLock(_key, update) {
      disk.setItem(deliveryStorageKey, JSON.stringify([acquired]));
      return update();
    },
  };
  const target = fixture(storage);
  const write = vi.spyOn(storage, "setItem");
  await target.store.openReference(reference([original]));
  expect(write).not.toHaveBeenCalled();
  expect(disk.getItem(deliveryStorageKey)).toBe(JSON.stringify([acquired]));
  if (conflict) {
    expect(target.store.getSnapshot().diagnostic).toContain("Conflicting original");
    expect(target.navigate).not.toHaveBeenCalled();
  } else {
    expect(target.store.getSnapshot().deliveryIntents).toEqual([original]);
    expect(target.navigate).toHaveBeenCalledExactlyOnceWith(turnTarget);
  }
});

test("a cached original that disappeared from storage still needs a write lock for reimport", async () => {
  const original = originalDelivery();
  localStorage.setItem(deliveryStorageKey, JSON.stringify([original]));
  try {
    const storage = browserSessionIntentStorage(localStorage, undefined);
    const target = fixture(storage);
    localStorage.removeItem(deliveryStorageKey);
    await target.store.openReference(reference([original]));
    expect(target.store.getSnapshot().diagnostic).toContain("Web Locks");
    expect(target.navigate).not.toHaveBeenCalled();
    expect(target.methods.snapshot).not.toHaveBeenCalled();
    expect(localStorage.getItem(deliveryStorageKey)).toBeNull();
  } finally { localStorage.removeItem(deliveryStorageKey); }
});

test.each([false, true])("the latest reference owns navigation and diagnostics while both imports wait for a journal lock (first lock fails: %s)", async failFirst => {
  const locks: { grant: () => void; fail: () => void }[] = [];
  const storage: SessionIntentStorage = {
    ...intentStorage(),
    async withLock(_key, update) {
      await new Promise<void>((resolve, reject) => locks.push({ grant: resolve, fail: () => reject(new Error("earlier lock failed")) }));
      return update();
    },
  };
  const target = fixture(storage);
  const next = { ...turnTarget, sessionId: "latest-session" };
  const latestOriginal = originalDelivery(2, { sessionId: next.sessionId });
  const first = target.store.openReference(reference());
  const second = target.store.openReference(reference([latestOriginal], next));
  expect(locks).toHaveLength(2);
  if (failFirst) locks[0]!.fail();
  else locks[0]!.grant();
  await first;
  expect.soft(target.navigate).not.toHaveBeenCalled();
  expect.soft(target.store.getSnapshot().diagnostic).toBeUndefined();
  locks[1]!.grant();
  await second;
  expect(target.navigate).toHaveBeenCalledExactlyOnceWith(next);
  expect(target.store.getSnapshot().selection).toEqual(next);
  expect(target.store.getSnapshot().deliveryIntents).toEqual([latestOriginal]);
  expect(target.methods.offer).not.toHaveBeenCalled();
  expect(target.deliveryCommit).not.toHaveBeenCalled();
});

test("opening an empty reference validates the current delivery journal", async () => {
  const storage = intentStorage();
  const target = fixture(storage);
  storage.setItem(deliveryStorageKey, "not json");
  const write = vi.spyOn(storage, "setItem");
  await target.store.openReference(reference([]));
  expect(target.store.getSnapshot().diagnostic).toBeTruthy();
  expect(target.navigate).not.toHaveBeenCalled();
  expect(write).not.toHaveBeenCalled();
});

test("merges up to 128 originals and permits an exact reimport at capacity", async () => {
  const entries = Array.from({ length: 127 }, (_, index) => originalDelivery(index + 1));
  const saved = retained(entries); const target = fixture(saved.storage);
  await target.store.openReference(reference([originalDelivery(128)]));
  expect(target.store.getSnapshot().deliveryIntents).toEqual([...entries, originalDelivery(128)]);
  const originalObject = target.store.getSnapshot().deliveryIntents[127];
  await target.store.openReference(reference([originalDelivery(128)]));
  expect(target.store.getSnapshot().deliveryIntents).toHaveLength(128);
  expect(target.store.getSnapshot().deliveryIntents[127]).toBe(originalObject);
  expect(target.deliveryCommit).not.toHaveBeenCalled();
  expect(target.deliveryReconcile).not.toHaveBeenCalled();
});

test("rejects merged capacity overflow without dropping another Session's retained operation", async () => {
  const entries = Array.from({ length: 128 }, (_, index) => originalDelivery(index + 1, { sessionId: "other-session" }));
  await rejectsWithoutImport(reference([originalDelivery(129)]), entries);
});

test("rejects a package with 129 operations before any persistence", async () => {
  await rejectsWithoutImport(reference(Array.from({ length: 129 }, (_, index) => originalDelivery(index + 1))));
});

test("storage failure keeps the prior selection and originals without navigation or authority calls", async () => {
  const original = originalDelivery(2, { sessionId: "previous-session" });
  const saved = retained([original]); const target = fixture(saved.storage);
  await target.store.select({ ...turnTarget, sessionId: "previous-session" });
  const previous = target.store.getSnapshot();
  target.navigate.mockClear(); target.methods.snapshot.mockClear(); target.methods.workspaceReadiness.mockClear();
  target.methods.turn.mockClear();
  saved.setItem.mockImplementation(() => { throw new Error("durable storage refused"); });
  await target.store.openReference(reference());
  expect(target.store.getSnapshot().diagnostic).toContain("durable storage refused");
  expect(target.store.getSnapshot().selection).toBe(previous.selection);
  expect(target.store.getSnapshot().deliveryIntents).toBe(previous.deliveryIntents);
  expect(target.navigate).not.toHaveBeenCalled();
  expect(target.methods.snapshot).not.toHaveBeenCalled();
  expect(target.methods.workspaceReadiness).not.toHaveBeenCalled();
  expect(target.methods.turn).not.toHaveBeenCalled();
  expect(target.methods.offer).not.toHaveBeenCalled();
  expect(target.deliveryCommit).not.toHaveBeenCalled();
  expect(target.deliveryReconcile).not.toHaveBeenCalled();
});

test("persists the complete original before publishing, selecting, navigating or reading the authority", async () => {
  const storage = intentStorage(); const target = fixture(storage);
  const sequence: string[] = [];
  target.store.subscribe(() => { sequence.push("publish"); });
  const persist = storage.setItem.bind(storage);
  vi.spyOn(storage, "setItem").mockImplementation((key, value) => {
    expect(sequence).toEqual([]);
    expect(target.store.getSnapshot().deliveryIntents).toEqual([]);
    expect(target.store.getSnapshot().selection).toBeUndefined();
    expect(target.navigate).not.toHaveBeenCalled();
    expect(target.methods.snapshot).not.toHaveBeenCalled();
    expect(key).toBe(deliveryStorageKey);
    expect(JSON.parse(value)).toEqual([originalDelivery()]);
    persist(key, value); sequence.push("persist");
  });
  await target.store.openReference(reference());
  expect(target.store.getSnapshot().diagnostic).toBeUndefined();
  expect(sequence[0]).toBe("persist");
  expect(sequence).toContain("publish");
  expect(target.navigate).toHaveBeenCalledExactlyOnceWith(turnTarget);
  expect(target.store.getSnapshot().selection).toEqual(turnTarget);
  expect(target.methods.snapshot).toHaveBeenCalledExactlyOnceWith({ scope: turnTarget.scope, sessionId: turnTarget.sessionId });
  expect(target.methods.turn).toHaveBeenCalledExactlyOnceWith(turnTarget);
});
