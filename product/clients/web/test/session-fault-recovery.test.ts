import { afterEach, expect, test, vi } from "vitest";
import { SessionControlStore } from "@/product/session/session-control-store";
import { admission, found, intentStorage, sessionAuthority, sessionClient, submitOriginal, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";
import type { OriginalSessionCommand } from "@ohyusu/longo-app-client/client";

const journalKey = "compileflow.original-session-intents.v1.parent";
const otherTarget = { scope: "other-scope", sessionId: "other-session", turnId: "other-turn" };
function deferred<T>() {
  let resolve!: (value: T) => void; let reject!: (cause: Error) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}
function retained(...originals: OriginalSessionCommand[]) {
  const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify(originals.map(original => ({ original, accepted: admission(original) }))));
  return storage;
}
afterEach(() => vi.useRealTimers());

test("a command lookup finishing after another task is selected retains its receipt without taking over navigation", async () => {
  const original = submitOriginal(); const response = deferred<ReturnType<typeof found>>();
  const command = vi.fn(() => response.promise); const { client, methods } = sessionClient({ command });
  const navigate = vi.fn(); const store = new SessionControlStore(client, sessionAuthority, "parent", retained(original), navigate);
  await store.select(turnTarget);
  const lookup = store.lookup(store.getSnapshot().commands[0]!.original);
  await store.select(otherTarget); navigate.mockClear();
  response.resolve(found(original)); await lookup;
  expect(store.getSnapshot().selection).toEqual(otherTarget);
  expect(store.getSnapshot().commands[0]?.lookup?.status).toBe("FOUND");
  expect(store.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  expect(navigate).not.toHaveBeenCalled(); expect(methods.offer).not.toHaveBeenCalled();
});

test("a late lookup failure cannot replace the newly selected task's diagnostic", async () => {
  const original = submitOriginal(); const response = deferred<ReturnType<typeof found>>();
  const { client, methods } = sessionClient({ command: vi.fn(() => response.promise) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", retained(original), () => {});
  await store.select(turnTarget);
  const lookup = store.lookup(store.getSnapshot().commands[0]!.original);
  await store.select(otherTarget);
  response.reject(new Error("old task permission revoked")); await lookup;
  expect(store.getSnapshot().selection).toEqual(otherTarget);
  expect(store.getSnapshot().diagnostic).toBeUndefined();
  expect(store.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  expect(methods.offer).not.toHaveBeenCalled();
});

test("only the most recently requested command lookup may navigate when replies finish out of order", async () => {
  const first = submitOriginal("first"); const second = submitOriginal("second");
  const a = deferred<ReturnType<typeof found>>(); const b = deferred<ReturnType<typeof found>>();
  const command = vi.fn(({ commandKey }: { commandKey: string }) => commandKey === "first" ? a.promise : b.promise);
  const { client, methods } = sessionClient({ command }); const navigate = vi.fn();
  const store = new SessionControlStore(client, sessionAuthority, "parent", retained(first, second), navigate);
  await store.select(turnTarget); navigate.mockClear();
  const one = store.lookup(store.getSnapshot().commands[0]!.original);
  const two = store.lookup(store.getSnapshot().commands[1]!.original);
  b.resolve(found(second)); await two; a.resolve(found(first)); await one;
  expect(store.getSnapshot().selection).toEqual({ ...turnTarget, turnId: "turn-second" });
  expect(navigate).toHaveBeenCalledExactlyOnceWith({ ...turnTarget, turnId: "turn-second" });
  expect(store.getSnapshot().commands.every(card => card.lookup?.status === "FOUND")).toBe(true);
  expect(methods.offer).not.toHaveBeenCalled();
});

test("a current lookup reports its own failed Turn observation after accepting its original receipt", async () => {
  const original = submitOriginal();
  const { client, methods } = sessionClient({ command: async () => found(original), turn: vi.fn().mockRejectedValue(new Error("current Turn unavailable")) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", retained(original), () => {});
  await store.lookup(store.getSnapshot().commands[0]!.original);
  expect(store.getSnapshot().selection).toEqual({ ...turnTarget, turnId: "turn-original-key" });
  expect(store.getSnapshot().diagnostic).toBe("current Turn unavailable");
  expect(store.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  expect(methods.offer).not.toHaveBeenCalled();
});

const interactionRef = { turnRef: { sessionRef: { scope: "scope", sessionId: "session" }, turnId: "turn" }, interactionId: "approval" };
const preparedCallRef = `sha256:${"d".repeat(64)}`;
function waitingClient(overrides: Record<string, unknown> = {}) {
  const turn = turnObservation();
  const interaction = { interactionRef, revision: "7", preparedCallRef, preparedCallViewRef: `sha256:${"e".repeat(64)}`, state: "PENDING" };
  return sessionClient({
    turn: async () => ({ declaration: { ...turn, turn: { ...(turn.turn as object), progress: { state: "WAITING", interactionRefs: [interactionRef] } } } }),
    interaction: async () => ({ declaration: { interaction } }),
    preparedView: async () => ({ declaration: { interactionRef, interactionRevision: "7", preparedCallRef } }),
    ...overrides,
  });
}

test.each([false, true])("an already APPLIED response with lagging PENDING projection reuses the original control (recreated=%s)", async recreated => {
  let original: OriginalSessionCommand | undefined;
  const offer = vi.fn(async (command: OriginalSessionCommand) => { original ??= command; return admission(command); });
  const command = vi.fn(async () => {
    const view = found(original!);
    return { declaration: { ...view.declaration, commandView: { ...view.declaration.commandView, control: { application: { state: "APPLIED" } } } } };
  });
  const { client } = waitingClient({ offer, command });
  const storage = intentStorage(); let store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.select(turnTarget); await store.review(store.getSnapshot().interactions[0]!);
  await store.approve(store.getSnapshot().reviews[0]!);
  const first = store.getSnapshot().commands[0]!.original;
  await store.recoverCommands(); expect(store.getSnapshot().commands[0]?.retired).toBe(true);
  if (recreated) { store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {}); await store.select(turnTarget); }
  // The original interaction projection is deliberately still PENDING at revision 7.
  await store.refresh(); await store.review(store.getSnapshot().interactions[0]!);
  await store.approve(store.getSnapshot().reviews[0]!);
  expect(offer).toHaveBeenCalledTimes(2);
  expect(offer).toHaveBeenLastCalledWith(first, true);
  expect(store.getSnapshot().commands.map(card => card.original)).toEqual([first]);
});

test.each(["revision", "preparedCallRef", "decision"] as const)("a reviewed response with changed %s does not reuse a previous APPLIED command", async field => {
  let current = { interactionRef, revision: "7", preparedCallRef, preparedCallViewRef: `sha256:${"e".repeat(64)}`, state: "PENDING" };
  let first: OriginalSessionCommand | undefined;
  const offer = vi.fn(async (original: OriginalSessionCommand) => { first ??= original; return admission(original); });
  const { client } = waitingClient({ offer, interaction: async () => ({ declaration: { interaction: current } }),
    preparedView: async (params: { expectedRevision: string; preparedCallRef: string }) => ({ declaration: {
      interactionRef, interactionRevision: params.expectedRevision, preparedCallRef: params.preparedCallRef,
    } }),
    command: async () => {
      const view = found(first!);
      return { declaration: { ...view.declaration, commandView: { ...view.declaration.commandView, control: { application: { state: "APPLIED" } } } } };
    },
  });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); await store.review(store.getSnapshot().interactions[0]!); await store.approve(store.getSnapshot().reviews[0]!);
  await store.recoverCommands();
  if (field === "revision") current = { ...current, revision: "8" };
  if (field === "preparedCallRef") current = { ...current, preparedCallRef: `sha256:${"f".repeat(64)}` };
  await store.refresh();
  if (field === "decision") await store.reject(store.getSnapshot().interactions[0]!);
  else { await store.review(store.getSnapshot().interactions[0]!); await store.approve(store.getSnapshot().reviews[0]!); }
  expect(offer).toHaveBeenCalledTimes(2);
  const second = offer.mock.calls[1]![0];
  expect(second.params.commandKey).not.toBe(first!.params.commandKey);
  expect(offer).toHaveBeenLastCalledWith(second, false);
  expect(store.getSnapshot().commands).toHaveLength(2);
  expect(store.getSnapshot().commands[0]!.original).toEqual(first);
  expect(second).toMatchObject({ method: "interaction/respond", params: { ...turnTarget, interactionId: "approval", request: {
    expectedRevision: current.revision, decision: field === "decision" ? { kind: "REJECT", reasonCode: "USER_REJECTED" }
      : { kind: "APPROVE", preparedCallRef: current.preparedCallRef },
  } } });
});

test("detaching observation fences an outstanding lookup without closing or cancelling its original work", async () => {
  vi.useFakeTimers();
  const original = submitOriginal(); const response = deferred<ReturnType<typeof found>>();
  const command = vi.fn().mockReturnValueOnce(response.promise).mockResolvedValue(found(original));
  const close = vi.fn(); const { client, methods } = sessionClient({ command, close });
  const storage = retained(original); const navigate = vi.fn();
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, navigate);
  await store.select(turnTarget); navigate.mockClear();
  const lookup = store.lookup(store.getSnapshot().commands[0]!.original);
  const detach = store.observe(10); detach();
  response.resolve(found(original)); await lookup;
  const reads = methods.snapshot.mock.calls.length;
  await vi.advanceTimersByTimeAsync(1000);
  expect(methods.snapshot).toHaveBeenCalledTimes(reads);
  expect(store.getSnapshot().selection).toEqual(turnTarget);
  expect(navigate).not.toHaveBeenCalled(); expect(close).not.toHaveBeenCalled(); expect(methods.offer).not.toHaveBeenCalled();
  const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  expect(reopened.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
});

test("a late failed poll after detach cannot erase the retained view and reattachment resumes only reads", async () => {
  vi.useFakeTimers();
  const response = deferred<{ declaration: { lifecycle: string } }>();
  const snapshot = vi.fn().mockResolvedValueOnce({ declaration: { lifecycle: "OPEN" } }).mockReturnValueOnce(response.promise)
    .mockResolvedValue({ declaration: { lifecycle: "OPEN" } });
  const close = vi.fn(); const { client, methods } = sessionClient({ snapshot, close });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget);
  const detach = store.observe(10); expect(snapshot).toHaveBeenCalledTimes(2); detach();
  response.reject(new Error("old observer disconnected")); await vi.advanceTimersByTimeAsync(1000);
  expect(snapshot).toHaveBeenCalledTimes(2); expect(store.getSnapshot().snapshot).toEqual({ lifecycle: "OPEN" });
  expect(store.getSnapshot().diagnostic).toBeUndefined();
  const detachAgain = store.observe(10); await vi.advanceTimersByTimeAsync(20); detachAgain();
  expect(snapshot.mock.calls.length).toBeGreaterThan(2);
  expect(store.getSnapshot().selection).toEqual(turnTarget); expect(store.getSnapshot().snapshot).toEqual({ lifecycle: "OPEN" });
  expect(methods.offer).not.toHaveBeenCalled(); expect(close).not.toHaveBeenCalled();
});

test.each(["session/create", "session/submit", "interaction/respond"] as const)("%s admitted before a lost ACK survives recreation with exact original values and explicit retry", async method => {
  const admitted = new Map<string, OriginalSessionCommand>(); const wire: string[] = [];
  const offer = vi.fn(async (original: OriginalSessionCommand) => {
    wire.push(JSON.stringify(original)); const previous = admitted.get(original.params.commandKey);
    if (previous !== undefined) { expect(original).toEqual(previous); return admission(previous); }
    admitted.set(original.params.commandKey, original); throw new Error("response lost after admission");
  });
  const lookup = vi.fn(async ({ commandKey }: { commandKey: string }) => found(admitted.get(commandKey)!));
  const { client } = waitingClient({ offer, command: lookup, creationCommand: lookup });
  const storage = intentStorage(); const first = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  if (method === "session/create") await first.create();
  else if (method === "session/submit") { await first.select(turnTarget); await first.submit("original request after reconnect"); }
  else { await first.select(turnTarget); await first.review(first.getSnapshot().interactions[0]!); await first.approve(first.getSnapshot().reviews[0]!); }
  expect(offer).toHaveBeenCalledTimes(1); expect(admitted.size).toBe(1);
  const original = first.getSnapshot().commands[0]!.original; const bytes = JSON.stringify(original);
  expect(original.method).toBe(method); expect(first.getSnapshot().commands[0]?.accepted).toBeUndefined();
  const reopened = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await reopened.recoverCommands();
  expect(offer).toHaveBeenCalledTimes(1); expect(reopened.getSnapshot().commands[0]?.lookup?.status).toBe("FOUND");
  expect(reopened.getSnapshot().commands[0]?.accepted).toBeUndefined();
  await reopened.retry(reopened.getSnapshot().commands[0]!.original);
  expect(offer).toHaveBeenCalledTimes(2); expect(offer).toHaveBeenLastCalledWith(original, true);
  expect(wire).toEqual([bytes, bytes]); expect(admitted.size).toBe(1);
  expect(reopened.getSnapshot().commands).toHaveLength(1); expect(reopened.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  if (original.method === "interaction/respond") expect(original.params.request).toEqual({ expectedRevision: "7", decision: { kind: "APPROVE", preparedCallRef } });
});

test.each(["revision", "preparedCallRef", "preparedCallViewRef"] as const)("reconnect changing approval %s invalidates the old review without sending an answer", async field => {
  let current = { interactionRef, revision: "7", preparedCallRef, preparedCallViewRef: `sha256:${"e".repeat(64)}`, state: "PENDING" };
  const { client, methods } = waitingClient({ interaction: async () => ({ declaration: { interaction: current } }) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); await store.review(store.getSnapshot().interactions[0]!);
  const old = store.getSnapshot().reviews[0]!;
  current = { ...current, [field]: field === "revision" ? "8" : `sha256:${"f".repeat(64)}` };
  await store.refresh(); expect(store.getSnapshot().reviews).toEqual([]);
  await expect(store.approve(old)).rejects.toThrow("Review the original operation");
  expect(methods.offer).not.toHaveBeenCalled(); expect(store.getSnapshot().commands).toEqual([]);
});

test.each(["cfa.command-intent/0", "cfa.command-intent/2"])("retained work using unsupported intent version %s fails before any recovery request", version => {
  const original = submitOriginal(); const storage = intentStorage();
  storage.setItem(journalKey, JSON.stringify([{ original: { ...original, params: { ...original.params, intentVersion: version } } }]));
  const { client, methods } = sessionClient();
  expect(() => new SessionControlStore(client, sessionAuthority, "parent", storage, () => {})).toThrow("Invalid original command journal");
  expect(methods.offer).not.toHaveBeenCalled(); expect(methods.command).not.toHaveBeenCalled(); expect(methods.snapshot).not.toHaveBeenCalled();
});
