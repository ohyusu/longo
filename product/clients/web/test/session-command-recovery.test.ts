import { expect, test, vi } from "vitest";
import { SessionControlStore } from "@/product/session/session-control-store";
import { admission, found, intentStorage, sessionAuthority, sessionClient, submitOriginal, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";
import type { OriginalSessionCommand } from "@ohyusu/longo-app-client/client";
const key = "compileflow.original-session-intents.v1.parent";

test("129 accepted creations retire confirmed intents and survive reload without exhausting new-work capacity", async () => {
  const storage = intentStorage(); const { client, methods } = sessionClient();
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  for (let i = 0; i < 129; i++) await store.create();
  expect(methods.offer).toHaveBeenCalledTimes(129);
  expect(store.getSnapshot().commands).toHaveLength(32);
  expect(store.getSnapshot().commands.every(card => card.retired && card.accepted?.disposition === "ACCEPTED")).toBe(true);
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  expect(restored.getSnapshot().commands.at(-1)?.accepted).toEqual(store.getSnapshot().commands.at(-1)?.accepted);
  await restored.create(); expect(methods.offer).toHaveBeenCalledTimes(130);
});

test("128 unresolved work intents remain retained while cancel and response have reserved control capacity", async () => {
  const storage = intentStorage(); const originals = Array.from({ length: 128 }, (_, i) => submitOriginal(`work-${i}`));
  storage.setItem(key, JSON.stringify(originals));
  const { client, methods } = sessionClient(); const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.select(turnTarget); await store.submit("new work cannot be admitted");
  expect(methods.offer).not.toHaveBeenCalled();
  await store.cancel(); expect(methods.offer).toHaveBeenCalledTimes(1);
  expect(store.getSnapshot().commands.filter(card => card.original.method === "session/submit").map(card => card.original)).toEqual(originals);
  // A repeated explicit cancellation reuses its original key and body instead of filling the control reserve.
  const cancel = store.getSnapshot().commands.at(-1)!.original;
  await store.cancel(); expect(methods.offer).toHaveBeenLastCalledWith(cancel, true);
  expect(store.getSnapshot().commands).toHaveLength(129);
});

test("reload before the first send only reads until an explicit retry sends the exact original key and intent", async () => {
  const storage = intentStorage(); const original = submitOriginal(); storage.setItem(key, JSON.stringify([original]));
  const { client, methods } = sessionClient(); const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.recoverCommands(); expect(methods.offer).not.toHaveBeenCalled();
  expect(store.getSnapshot().commands[0]?.lookup?.status).toBe("ABSENT_AT_READ");
  await store.retry(store.getSnapshot().commands[0]!.original);
  expect(methods.offer).toHaveBeenCalledExactlyOnceWith(original, true);
  expect(store.getSnapshot().selection).toEqual({ ...turnTarget, turnId: "turn-original-key" });
});

test("lost ACK FOUND stays unconfirmed until explicit original recovery establishes its accepted receipt", async () => {
  const storage = intentStorage(); const original = submitOriginal(); storage.setItem(key, JSON.stringify([original]));
  const offer = vi.fn(async () => admission(original)); const command = vi.fn(async () => found(original));
  const { client } = sessionClient({ offer, command });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.recoverCommands();
  expect(offer).not.toHaveBeenCalled(); expect(store.getSnapshot().commands[0]?.accepted).toBeUndefined();
  expect(store.getSnapshot().commands[0]?.lookup?.status).toBe("FOUND");
  await store.retry(store.getSnapshot().commands[0]!.original);
  expect(offer).toHaveBeenCalledExactlyOnceWith(original, true);
  expect(store.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  expect(store.getSnapshot().selection).toEqual({ ...turnTarget, turnId: "turn-original-key" });
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  expect(restored.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
});

test("authority TERMINAL retires admitted work, but UNKNOWN lookup never retires or generates a new command", async () => {
  const original = submitOriginal(); const storage = intentStorage(); storage.setItem(key, JSON.stringify([{ original, accepted: admission(original) }]));
  const command = vi.fn().mockRejectedValueOnce(new Error("UNDISCLOSED")).mockResolvedValueOnce(found(original));
  const { client, methods } = sessionClient({ command, turn: async (ref: typeof turnTarget) => ({ declaration: turnObservation(ref, "TERMINAL") }) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.recoverCommands(); expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  await store.recoverCommands(); expect(store.getSnapshot().commands[0]?.retired).toBe(true);
  expect(methods.offer).not.toHaveBeenCalled();
});

test("a FOUND receipt for a different original kind or target is never adopted", async () => {
  const original = submitOriginal(); const storage = intentStorage(); storage.setItem(key, JSON.stringify([original]));
  const other: OriginalSessionCommand = { method: "turn/cancel", params: { ...turnTarget, commandKey: original.params.commandKey,
    intentVersion: "cfa.command-intent/1", retryOriginal: false } };
  const { client } = sessionClient({ command: async () => found(other) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.lookup(store.getSnapshot().commands[0]!.original);
  expect(store.getSnapshot().commands[0]?.accepted).toBeUndefined(); expect(store.getSnapshot().selection).toBeUndefined();
});

test("read-only refresh does not hold the command channel while a snapshot response is stalled", async () => {
  let finish!: (v: { declaration: { lifecycle: string } }) => void;
  const pending = new Promise<{ declaration: { lifecycle: string } }>(resolve => { finish = resolve; });
  const snapshot = vi.fn().mockResolvedValueOnce({ declaration: { lifecycle: "OPEN" } }).mockReturnValueOnce(pending);
  const { client, methods } = sessionClient({ snapshot });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  await store.select(turnTarget); const refresh = store.refresh();
  expect(store.getSnapshot().refreshing).toBe(true); await store.cancel();
  expect(methods.offer).toHaveBeenCalledTimes(1);
  finish({ declaration: { lifecycle: "OPEN" } }); await refresh;
});

test("accepted creation with a stalled projection proof releases the command channel for selecting and cancelling an existing Turn", async () => {
  let finish!: (v: { declaration: { lifecycle: string } }) => void;
  const pending = new Promise<{ declaration: { lifecycle: string } }>(resolve => { finish = resolve; });
  const snapshot = vi.fn().mockReturnValueOnce(pending).mockResolvedValue({ declaration: { lifecycle: "OPEN" } });
  const { client, methods } = sessionClient({ snapshot });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  const creation = store.create();
  await vi.waitFor(() => { expect(snapshot).toHaveBeenCalledTimes(1); expect(store.getSnapshot().busy).toBe(false); });
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  await store.select(turnTarget); await store.cancel();
  expect(methods.offer).toHaveBeenCalledTimes(2);
  expect(methods.offer.mock.calls[1]?.[0]).toMatchObject({ method: "turn/cancel", params: turnTarget });
  finish({ declaration: { lifecycle: "OPEN" } }); await creation;
  expect(store.getSnapshot().commands.find(card => card.original.method === "session/create")?.retired).toBe(true);
});

test("a late successful creation projection read cannot retire a newer failed projection acknowledgement", async () => {
  let finish!: (v: { declaration: { lifecycle: string } }) => void;
  const pending = new Promise<{ declaration: { lifecycle: string } }>(resolve => { finish = resolve; });
  const snapshot = vi.fn().mockReturnValueOnce(pending);
  const offer = vi.fn().mockImplementationOnce(async (original: OriginalSessionCommand) => admission(original))
    .mockImplementationOnce(async (original: OriginalSessionCommand) => ({ ...admission(original), projectionFailure: "projection unavailable" }));
  const { client } = sessionClient({ snapshot, offer });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  const creation = store.create();
  await vi.waitFor(() => { expect(snapshot).toHaveBeenCalledTimes(1); expect(store.getSnapshot().busy).toBe(false); });
  await store.retry(store.getSnapshot().commands[0]!.original);
  finish({ declaration: { lifecycle: "OPEN" } }); await creation;
  expect(store.getSnapshot().commands[0]?.accepted?.projectionFailure).toBe("projection unavailable");
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
});

test("creation proof storage failure preserves the accepted original without rejecting or falsely retiring it", async () => {
  const storage = intentStorage(); const setItem = vi.spyOn(storage, "setItem");
  const { client } = sessionClient({ snapshot: async () => {
    setItem.mockImplementation(() => { throw new Error("storage full"); });
    return { declaration: { lifecycle: "OPEN" } };
  } });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await expect(store.create()).resolves.toBeUndefined();
  expect(store.getSnapshot().busy).toBe(false); expect(store.getSnapshot().diagnostic).toContain("storage full");
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  expect(restored.getSnapshot().commands[0]?.accepted?.disposition).toBe("ACCEPTED");
  expect(restored.getSnapshot().commands[0]?.retired).not.toBe(true);
});

test("a late creation proof after UI unsubscribe persists only its original receipt without notifying or offering again", async () => {
  let finish!: (v: { declaration: { lifecycle: string } }) => void;
  const pending = new Promise<{ declaration: { lifecycle: string } }>(resolve => { finish = resolve; });
  const { client, methods } = sessionClient({ snapshot: () => pending }); const storage = intentStorage();
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  const listener = vi.fn(); const unsubscribe = store.subscribe(listener); const creation = store.create();
  await vi.waitFor(() => expect(store.getSnapshot().busy).toBe(false)); unsubscribe(); listener.mockClear();
  finish({ declaration: { lifecycle: "OPEN" } }); await creation;
  expect(listener).not.toHaveBeenCalled(); expect(methods.offer).toHaveBeenCalledTimes(1);
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  expect(restored.getSnapshot().commands[0]?.accepted).toEqual(store.getSnapshot().commands[0]?.accepted);
  expect(restored.getSnapshot().commands[0]?.retired).toBe(true);
});

test("128 unresolved submissions do not prevent responding to an original pending interaction", async () => {
  const storage = intentStorage(); storage.setItem(key, JSON.stringify(Array.from({ length: 128 }, (_, i) => submitOriginal(`active-${i}`))));
  const interactionRef = { turnRef: { sessionRef: { scope: "scope", sessionId: "session" }, turnId: "turn" }, interactionId: "approval" };
  const originalTurn = turnObservation();
  const observed = { ...originalTurn, turn: { ...(originalTurn.turn as Record<string, never>),
    progress: { state: "WAITING", interactionRefs: [interactionRef] } } };
  const { client, methods } = sessionClient({ turn: async () => ({ declaration: observed }),
    interaction: async () => ({ declaration: { interaction: { interactionRef, revision: "4", state: "PENDING" } } }) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.select(turnTarget); await store.reject(store.getSnapshot().interactions[0]!);
  expect(methods.offer).toHaveBeenCalledTimes(1);
  expect(methods.offer.mock.calls[0]?.[0]).toMatchObject({ method: "interaction/respond", params: { interactionId: "approval",
    request: { expectedRevision: "4", decision: { kind: "REJECT", reasonCode: "USER_REJECTED" } } } });
  expect(store.getSnapshot().commands.filter(card => card.original.method === "session/submit")).toHaveLength(128);
});

test.each(["turn/cancel", "interaction/respond"] as const)("terminal Turn cannot retire an accepted %s whose own application is UNKNOWN", async method => {
  const params = { ...turnTarget, commandKey: "unknown-control", intentVersion: "cfa.command-intent/1", retryOriginal: false };
  const original: OriginalSessionCommand = method === "turn/cancel" ? { method, params }
    : { method, params: { ...params, interactionId: "approval", request: { expectedRevision: "1", decision: { kind: "REJECT", reasonCode: "USER_REJECTED" } } } };
  const storage = intentStorage(); storage.setItem(key, JSON.stringify([{ original, accepted: admission(original) }]));
  const lookup = found(original);
  const { client } = sessionClient({ command: async () => ({ declaration: { ...lookup.declaration,
    commandView: { ...lookup.declaration.commandView, control: { application: { state: "UNKNOWN", reasonCode: "ACK_LOST" } } } } }),
    turn: async (target: typeof turnTarget) => ({ declaration: turnObservation(target, "TERMINAL") }) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.recoverCommands(); await store.select(turnTarget);
  expect(store.getSnapshot().commands.find(card => card.original.params.commandKey === "unknown-control")?.retired).not.toBe(true);
  for (let i = 0; i < 40; i++) await store.create();
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  const retained = restored.getSnapshot().commands.find(card => card.original.params.commandKey === "unknown-control");
  expect(retained?.original).toEqual(original); expect(retained?.accepted).toEqual(admission(original));
  expect(retained?.retired).not.toBe(true);
  expect(restored.getSnapshot().commands.filter(card => card.retired)).toHaveLength(32);
});

test.each(["APPLIED", "NOT_APPLIED"])("a control retires only when its own authoritative application is %s", async state => {
  const original: OriginalSessionCommand = { method: "turn/cancel", params: { ...turnTarget, commandKey: "settled-control",
    intentVersion: "cfa.command-intent/1", retryOriginal: false } };
  const storage = intentStorage(); storage.setItem(key, JSON.stringify([{ original, accepted: admission(original) }]));
  const lookup = found(original);
  const { client } = sessionClient({ command: async () => ({ declaration: { ...lookup.declaration,
    commandView: { ...lookup.declaration.commandView, control: { application: { state } } } } }) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.lookup(store.getSnapshot().commands[0]!.original);
  expect(store.getSnapshot().commands[0]?.retired).toBe(true);
});

test("accepted creation with a projection failure survives reload, FOUND lookup and recent-history pruning until explicit original retry repairs it", async () => {
  const original: OriginalSessionCommand = { method: "session/create", params: { parentScope: "parent", commandKey: "create-needs-repair",
    intentVersion: "cfa.command-intent/1", retryOriginal: false, request: sessionAuthority.defaultCreateRequest } };
  const accepted = { ...admission(original), projectionFailure: "session.projection-unavailable" };
  const storage = intentStorage(); storage.setItem(key, JSON.stringify([{ original, accepted }]));
  const { client, methods } = sessionClient({ creationCommand: async () => found(original) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.lookup(store.getSnapshot().commands[0]!.original);
  expect(store.getSnapshot().commands[0]?.accepted?.projectionFailure).toBe("session.projection-unavailable");
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  for (let i = 0; i < 40; i++) await store.create();
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  const pending = restored.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!;
  expect(pending.accepted?.projectionFailure).toBe("session.projection-unavailable"); expect(pending.retired).not.toBe(true);
  await restored.retry(pending.original);
  expect(methods.offer).toHaveBeenLastCalledWith(original, true);
  const repaired = restored.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!;
  expect(repaired.accepted?.projectionFailure).toBe(""); expect(repaired.retired).toBe(true);
});

test("lost creation ACK followed by FOUND does not retire the intent while its Session projection remains unreadable", async () => {
  const original: OriginalSessionCommand = { method: "session/create", params: { parentScope: "parent", commandKey: "create-lost-ack",
    intentVersion: "cfa.command-intent/1", retryOriginal: false, request: sessionAuthority.defaultCreateRequest } };
  const storage = intentStorage(); storage.setItem(key, JSON.stringify([original]));
  const snapshot = vi.fn().mockRejectedValue(new Error("projection missing"));
  const { client, methods } = sessionClient({ snapshot, creationCommand: async () => found(original) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.recoverCommands();
  expect(store.getSnapshot().commands[0]?.accepted).toBeUndefined(); expect(methods.offer).not.toHaveBeenCalled();
  await store.retry(store.getSnapshot().commands[0]!.original);
  expect(store.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  expect(store.getSnapshot().commands[0]?.diagnostic).toContain("projection missing");
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  expect(restored.getSnapshot().commands[0]?.retired).not.toBe(true); expect(methods.offer).toHaveBeenCalledExactlyOnceWith(original, true);
  snapshot.mockResolvedValue({ declaration: { lifecycle: "OPEN" } });
  await restored.lookup(restored.getSnapshot().commands[0]!.original);
  expect(restored.getSnapshot().commands[0]?.retired).toBe(true); expect(methods.offer).toHaveBeenCalledTimes(1);
});

test.each(["projection failure", "unreadable snapshot"])("retrying a retired creation with %s retains the original through history pruning until a new successful proof", async failure => {
  let failingKey: string | undefined;
  const offer = vi.fn(async (original: OriginalSessionCommand) => original.params.commandKey === failingKey && failure === "projection failure"
    ? { ...admission(original), projectionFailure: "projection write failed" } : admission(original));
  const snapshot = vi.fn().mockResolvedValue({ declaration: { lifecycle: "OPEN" } });
  const { client } = sessionClient({ offer, snapshot }); const storage = intentStorage();
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.create(); const original = store.getSnapshot().commands[0]!.original;
  expect(store.getSnapshot().commands[0]?.retired).toBe(true);
  failingKey = original.params.commandKey;
  if (failure === "unreadable snapshot") snapshot.mockRejectedValueOnce(new Error("projection unreadable"));
  await store.retry(original);
  expect(store.getSnapshot().commands[0]?.retired).toBe(false);
  for (let i = 0; i < 40; i++) await store.create();
  const restored = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  const retained = restored.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)!;
  expect(retained.original).toEqual(original); expect(retained.retired).not.toBe(true);
  if (failure === "projection failure") expect(retained.accepted?.projectionFailure).toBe("projection write failed");
  failingKey = undefined; await restored.retry(retained.original);
  expect(offer).toHaveBeenLastCalledWith(original, true);
  expect(restored.getSnapshot().commands.find(card => card.original.params.commandKey === original.params.commandKey)?.retired).toBe(true);
});

test.each(["session/submit", "interaction/respond"] as const)("FOUND for the same key and target cannot confirm a different %s body", async method => {
  const original: OriginalSessionCommand = method === "session/submit" ? submitOriginal("same-key") : { method, params: { ...turnTarget,
    commandKey: "same-key", intentVersion: "cfa.command-intent/1", retryOriginal: false, interactionId: "approval",
    request: { expectedRevision: "1", decision: { kind: "REJECT", reasonCode: "original-decision" } } } };
  const different: OriginalSessionCommand = original.method === "session/submit"
    ? { ...original, params: { ...original.params, request: { input: { content: [{ type: "text", text: "different input" }] } } } }
    : { ...original, params: { ...original.params, request: { expectedRevision: "2", decision: { kind: "REJECT", reasonCode: "different-decision" } } } };
  const storage = intentStorage(); storage.setItem(key, JSON.stringify([original]));
  const { client, methods } = sessionClient({ command: async () => found(different) });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  await store.lookup(store.getSnapshot().commands[0]!.original);
  expect(store.getSnapshot().commands[0]?.lookup?.status).toBe("FOUND");
  expect(store.getSnapshot().commands[0]?.accepted).toBeUndefined(); expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  expect(store.getSnapshot().commands[0]?.original).toEqual(original);
  expect(store.getSnapshot().selection).toBeUndefined(); expect(methods.offer).not.toHaveBeenCalled();
});

test.each([false, true])("stopped background recovery ignores the settled lookup (failure: %s)", async failed => {
  const original = submitOriginal(); const storage = intentStorage();
  storage.setItem(key, JSON.stringify([{ original, accepted: admission(original) }]));
  let finish!: (value: ReturnType<typeof found>) => void;
  let reject!: (cause: Error) => void;
  const held = new Promise<ReturnType<typeof found>>((resolve, fail) => { finish = resolve; reject = fail; });
  const command = vi.fn(() => held);
  const { client, methods } = sessionClient({ command });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  let stopped = false;
  const recovering = store.recoverCommands(() => stopped);
  expect(command).toHaveBeenCalledTimes(1);
  stopped = true;
  if (failed) reject(new Error("old observer disconnected")); else finish(found(original));
  await recovering;
  expect(store.getSnapshot().commands[0]).toEqual({ original, accepted: admission(original) });
  expect(methods.turn).not.toHaveBeenCalled(); expect(methods.offer).not.toHaveBeenCalled();
});

test("remounts share one outstanding background recovery and the current observer resumes reading", async () => {
  vi.useFakeTimers();
  const original = submitOriginal(); const storage = intentStorage();
  storage.setItem(key, JSON.stringify([{ original, accepted: admission(original) }]));
  let finish!: (value: ReturnType<typeof found>) => void;
  const held = new Promise<ReturnType<typeof found>>(resolve => { finish = resolve; });
  const command = vi.fn().mockReturnValueOnce(held).mockResolvedValue(found(original));
  const { client, methods } = sessionClient({ command });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  let stop = () => {};
  try {
    for (let i = 0; i < 8; i++) { stop = store.observe(10); stop(); }
    stop = store.observe(10);
    await vi.advanceTimersByTimeAsync(40);
    expect(command).toHaveBeenCalledTimes(1);
    expect(methods.turn).not.toHaveBeenCalled();
    finish(found(original));
    await vi.advanceTimersByTimeAsync(10);
    expect(command).toHaveBeenCalledTimes(2);
    expect(methods.turn).toHaveBeenCalledTimes(1);
    expect(store.getSnapshot().commands[0]?.lookup?.status).toBe("FOUND");
    expect(methods.offer).not.toHaveBeenCalled();
  } finally { stop(); finish(found(original)); vi.useRealTimers(); }
});

test("background recovery cannot retire a command from a terminal read that settles after it stops", async () => {
  const original = submitOriginal(); const storage = intentStorage();
  storage.setItem(key, JSON.stringify([{ original, accepted: admission(original) }]));
  const target = { ...turnTarget, turnId: "turn-original-key" };
  let finish!: (value: { declaration: ReturnType<typeof turnObservation> }) => void;
  const held = new Promise<{ declaration: ReturnType<typeof turnObservation> }>(resolve => { finish = resolve; });
  const turn = vi.fn().mockReturnValueOnce(held).mockResolvedValue({ declaration: turnObservation(target, "TERMINAL") });
  const { client, methods } = sessionClient({ command: async () => found(original), turn });
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  let stopped = false;
  const recovering = store.recoverCommands(() => stopped);
  await vi.waitFor(() => expect(turn).toHaveBeenCalledTimes(1));
  stopped = true; finish({ declaration: turnObservation(target, "TERMINAL") });
  await recovering;
  expect(store.getSnapshot().commands[0]?.retired).not.toBe(true);
  await store.recoverCommands();
  expect(store.getSnapshot().commands[0]?.retired).toBe(true);
  expect(methods.offer).not.toHaveBeenCalled();
});
