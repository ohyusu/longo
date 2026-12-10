import { afterEach, expect, test, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { sessionObject } from "@ohyusu/longo-app-client/client";
import type { OriginalSessionCommand, SessionCommandResult, SessionPauseCauseRef, SessionPauseState, TurnTargetParams } from "@ohyusu/longo-app-client/client";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { admission, intentStorage, sessionAuthority, sessionClient, turnTarget } from "./runtime-fixtures/session-authority";

afterEach(cleanup);
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(ok => { resolve = ok; });
  return { promise, resolve };
}
function cause(id = "original-pause", target = turnTarget): SessionPauseCauseRef {
  return { turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId },
    pauseCommandRef: { scope: target.scope, commandId: id } };
}
function observation(gate: SessionPauseState["gate"] = "OPEN", activeCauses: readonly SessionPauseCauseRef[] = [],
  target = turnTarget, systemBlocked = false): SessionPauseState {
  return { apiVersion: "1", readCut: { scope: target.scope, revision: "4", viewRef: "view", observedAt: "2026-11-18T01:00:00Z" },
    turnRef: cause("unused", target).turnRef, gate, activeCauses, systemBlocked,
    source: { kind: "CF_RUN", causeRevision: "2", observedAt: "2026-11-18T01:00:00Z",
      stateRef: `sha256:${"a".repeat(64)}`, executionRef: { kind: "CF_DURABLE", runId: "run" } } };
}
function fixture(overrides: Record<string, unknown> = {}, retained = intentStorage()) {
  const { client, methods } = sessionClient({ pauseState: vi.fn(async (target: TurnTargetParams) => ({ declaration: observation("OPEN", [], target) })), ...overrides });
  const store = new SessionControlStore(client, sessionAuthority, "parent", retained, vi.fn());
  return { store, methods, retained };
}
async function observe(store: SessionControlStore, target = turnTarget) {
  await store.select(target); await store.refreshPauseState();
}
function display(store: SessionControlStore) {
  return render(<ProductI18nProvider locale="zh-CN"><SessionWorkbench store={store} /></ProductI18nProvider>);
}

test("an accepted pause remains unconfirmed until the original gate observation; settlement can change only source state", async () => {
  const held = deferred<{ declaration: SessionPauseState }>();
  const read = vi.fn(async () => ({ declaration: observation() }));
  const f = fixture({ pauseState: read }); await observe(f.store);
  read.mockImplementation(() => held.promise);
  display(f.store);
  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "暂停执行" })); });
  await vi.waitFor(() => expect(f.methods.offer).toHaveBeenCalledTimes(1));
  expect(f.store.getSnapshot().pauseState).toBeUndefined();
  expect(screen.queryByText("已暂停")).toBeNull();
  expect(f.store.getSnapshot().commands[0]?.accepted?.disposition).toBe("ACCEPTED");
  const original = f.methods.offer.mock.calls[0]![0];
  const originalCause = sessionObject(sessionObject(admission(original).declaration.receipt).result).causeRef as unknown as SessionPauseCauseRef;
  await act(async () => { held.resolve({ declaration: observation("PAUSE_REQUESTED", [originalCause]) }); });
  await vi.waitFor(() => expect(screen.getByText("正在暂停")).toBeTruthy());
  const settled = { ...observation("PAUSED", [originalCause]), source: { ...observation().source, stateRef: `sha256:${"b".repeat(64)}` } };
  read.mockResolvedValue({ declaration: settled });
  await act(async () => { await f.store.refreshPauseState(); });
  expect(screen.getByText("已暂停")).toBeTruthy();
  expect(f.store.getSnapshot().pauseState?.source.stateRef).toBe(settled.source.stateRef);
  expect(f.store.getSnapshot().pauseState?.readCut.revision).toBe("4");
});

test("resume releases one exact active cause and never clears a second cause or a system block", async () => {
  const first = cause("pause-a"), second = cause("pause-b");
  let current = observation("PAUSED", [first, second], turnTarget, true);
  const f = fixture({ pauseState: vi.fn(async () => ({ declaration: current })),
    offer: vi.fn(async (original: OriginalSessionCommand) => { current = observation("PAUSED", [second], turnTarget, true); return admission(original); }) });
  await observe(f.store); const stale = cause("not-active");
  await f.store.resume(stale); expect(f.methods.offer).not.toHaveBeenCalled();
  await f.store.resume(first); await f.store.refreshPauseState();
  expect(f.methods.offer).toHaveBeenCalledTimes(1);
  expect(f.methods.offer.mock.calls[0]![0]).toMatchObject({ method: "turn/resume", params: { ...turnTarget, request: { causeRef: first } } });
  expect(f.store.getSnapshot().pauseState).toMatchObject({ gate: "PAUSED", activeCauses: [second], systemBlocked: true });
  expect(JSON.stringify(f.methods.offer.mock.calls)).not.toContain('"actor"');
  current = observation("STOPPING", [second]);
  await f.store.refreshPauseState(); await f.store.resume(second);
  expect(f.methods.offer).toHaveBeenCalledTimes(1);
});

test("a lost pause offer survives reconnect and permission changes without inventing a replacement key", async () => {
  const f = fixture({ offer: vi.fn(async () => { throw new Error("lost acknowledgement"); }) });
  await observe(f.store); await f.store.pause();
  const original = f.store.getSnapshot().commands[0]!.original;
  const hidden = { disposition: "ACCEPTANCE_UNCONFIRMED", scope: turnTarget.scope, commandKey: original.params.commandKey,
    declaration: { apiVersion: "1", reply: "error", error: { code: "FORBIDDEN", phase: "AUTHORIZE", admissionKnowledge: "UNDISCLOSED", recovery: [] } },
    unconfirmedReason: "AUTHORITY_UNDISCLOSED", projectionFailure: "" } as const;
  const restored = fixture({ offer: vi.fn(async () => hidden) }, f.retained);
  await observe(restored.store); await restored.store.recoverCommands();
  expect(restored.methods.offer).not.toHaveBeenCalled();
  await restored.store.retry(restored.store.getSnapshot().commands[0]!.original);
  expect(restored.methods.offer.mock.calls[0]).toEqual([original, true]);
  expect(restored.store.getSnapshot().commands).toHaveLength(1);
  expect(restored.store.getSnapshot().commands[0]?.retired).not.toBe(true);
  expect(restored.store.getSnapshot().pauseState?.gate).not.toBe("PAUSED");
});

test("a stale read from a previous selection cannot replace the current turn's gate", async () => {
  const held = deferred<{ declaration: SessionPauseState }>();
  const next = { ...turnTarget, turnId: "next-turn" };
  const read = vi.fn((target: TurnTargetParams) => target.turnId === turnTarget.turnId
    ? held.promise : Promise.resolve({ declaration: observation("OPEN", [], target) }));
  const f = fixture({ pauseState: read });
  await f.store.select(turnTarget); await f.store.select(next);
  held.resolve({ declaration: observation("PAUSED", [cause()]) });
  await vi.waitFor(() => expect(f.store.getSnapshot().pauseState?.turnRef.turnId).toBe(next.turnId));
  expect(f.store.getSnapshot().pauseState?.gate).toBe("OPEN");
  expect(f.store.getSnapshot().selection).toEqual(next);
});

test("slow pause reads and slow workspace review cannot occupy the cancellation channel", async () => {
  const heldPause = deferred<{ declaration: SessionPauseState }>(), heldReview = deferred<unknown>();
  const f = fixture({ pauseState: vi.fn(() => heldPause.promise), workspaceReview: vi.fn(() => heldReview.promise) });
  await f.store.select(turnTarget);
  const review = f.store.reviewWorkspace();
  await f.store.cancel();
  expect(f.methods.offer).toHaveBeenCalledTimes(1);
  expect(f.methods.offer.mock.calls[0]![0].method).toBe("turn/cancel");
  expect(f.store.getSnapshot().busy).toBe(true);
  heldPause.resolve({ declaration: observation() });
  heldReview.resolve({ scope: turnTarget.scope, sessionId: turnTarget.sessionId, reviewRef: `sha256:${"c".repeat(64)}`, files: [] });
  await review;
});

test("a new pause after an observed release creates a new cause instead of replaying the old pause", async () => {
  let current = observation();
  const offer = vi.fn(async (original: OriginalSessionCommand) => {
    const result = admission(original);
    const originalCause = sessionObject(sessionObject(result.declaration.receipt).result).causeRef as unknown as SessionPauseCauseRef;
    current = original.method === "turn/pause" ? observation("PAUSED", [originalCause]) : observation();
    return result;
  });
  const f = fixture({ pauseState: vi.fn(async () => ({ declaration: current })), offer });
  await observe(f.store); await f.store.pause(); await f.store.refreshPauseState();
  const first = f.store.getSnapshot().pauseState!.activeCauses[0]!;
  await f.store.resume(first); await f.store.refreshPauseState();
  await f.store.pause(); await f.store.refreshPauseState();
  expect(offer.mock.calls.map(call => call[0].method)).toEqual(["turn/pause", "turn/resume", "turn/pause"]);
  expect(offer.mock.calls[2]![0].params.commandKey).not.toBe(offer.mock.calls[0]![0].params.commandKey);
  expect(offer.mock.calls[1]![0]).toMatchObject({ params: { request: { causeRef: first } } });
});

test("a denied state read clears stale resume controls while retaining the accepted original pause", async () => {
  const f = fixture(); await observe(f.store); await f.store.pause(); await f.store.refreshPauseState();
  const accepted = f.store.getSnapshot().commands[0]?.accepted;
  (f.methods.pauseState as ReturnType<typeof vi.fn>).mockResolvedValue({ declaration: { apiVersion: "1", reply: "error",
    error: { code: "FORBIDDEN", phase: "AUTHORIZE", admissionKnowledge: "UNDISCLOSED", recovery: [] } } });
  await f.store.refreshPauseState(); display(f.store);
  expect(f.store.getSnapshot().pauseState).toBeUndefined();
  expect(f.store.getSnapshot().commands[0]?.accepted).toEqual(accepted);
  expect((screen.getByRole("button", { name: "暂停执行" }) as HTMLButtonElement).disabled).toBe(true);
  expect(screen.queryByRole("button", { name: "请求继续" })).toBeNull();
});

test("pause offers share the existing eight-control bound and duplicate clicks never allocate a second original", async () => {
  const held = deferred<SessionCommandResult>();
  const offer = vi.fn((_original: OriginalSessionCommand) => held.promise);
  const f = fixture({ offer });
  const pending: Promise<void>[] = [];
  for (let i = 0; i < 9; i++) {
    await observe(f.store, { ...turnTarget, turnId: `turn-${i}` });
    pending.push(f.store.pause()); pending.push(f.store.pause());
    await Promise.resolve(); await Promise.resolve();
  }
  expect(offer).toHaveBeenCalledTimes(8);
  expect(f.store.getSnapshot().commands).toHaveLength(8);
  expect(f.store.getSnapshot().controlsInFlight).toHaveLength(8);
  held.resolve({ disposition: "ACCEPTANCE_UNCONFIRMED", scope: turnTarget.scope, commandKey: "unused",
    declaration: {}, unconfirmedReason: "TRANSPORT", projectionFailure: "" });
  await Promise.all(pending);
  expect(f.store.getSnapshot().busy).toBe(false);
  expect(f.store.getSnapshot().controlsInFlight).toEqual([]);
});

test.each(["pause", "resume"] as const)("the %s control remains usable while a workspace review is held", async kind => {
  const held = deferred<unknown>(), originalCause = cause();
  const read = vi.fn(async () => ({ declaration: kind === "pause" ? observation() : observation("PAUSED", [originalCause]) }));
  const f = fixture({ pauseState: read, workspaceReview: vi.fn(() => held.promise) });
  await observe(f.store); display(f.store);
  let review!: Promise<void>;
  await act(async () => { review = f.store.reviewWorkspace(); });
  const control = screen.getByRole("button", { name: kind === "pause" ? "暂停执行" : "请求继续" });
  expect((control as HTMLButtonElement).disabled).toBe(false);
  await act(async () => { fireEvent.click(control); });
  expect(f.methods.offer).toHaveBeenCalledTimes(1);
  expect(f.methods.offer.mock.calls[0]![0].method).toBe(kind === "pause" ? "turn/pause" : "turn/resume");
  expect(f.store.getSnapshot().busy).toBe(true);
  await act(async () => { held.resolve({ scope: turnTarget.scope, sessionId: turnTarget.sessionId,
    reviewRef: `sha256:${"c".repeat(64)}`, files: [] }); await review; });
});

test("a pre-offer read cannot restore an old gate after a lost resume acknowledgement", async () => {
  const first = cause("pause-a"), second = cause("pause-b");
  const held = deferred<{ declaration: SessionPauseState }>();
  const read = vi.fn(async () => ({ declaration: observation("PAUSED", [first]) }));
  const f = fixture({ pauseState: read, offer: vi.fn(async () => { throw new Error("lost acknowledgement"); }) });
  await observe(f.store);
  read.mockImplementationOnce(() => held.promise);
  const oldRead = f.store.refreshPauseState();
  await Promise.resolve();
  read.mockResolvedValue({ declaration: observation("PAUSED", [second]) });
  await f.store.resume(first);
  const seen: Array<SessionPauseState | undefined> = [];
  const stop = f.store.subscribe(() => seen.push(f.store.getSnapshot().pauseState));
  held.resolve({ declaration: observation("OPEN") });
  await oldRead;
  await vi.waitFor(() => expect(f.store.getSnapshot().pauseState?.activeCauses).toEqual([second]));
  stop();
  expect(seen.some(value => value?.gate === "OPEN")).toBe(false);
  expect(f.store.getSnapshot().commands[0]?.original).toMatchObject({ method: "turn/resume", params: { request: { causeRef: first } } });
  expect(f.methods.offer).toHaveBeenCalledTimes(1);
});
test("stopping observation settles the outstanding pause read without restarting it; a new observer can refresh", async () => {
  const held = deferred<{ declaration: SessionPauseState }>();
  const read = vi.fn(async () => ({ declaration: observation() }));
  const f = fixture({ pauseState: read }); await observe(f.store);
  read.mockClear(); read.mockImplementationOnce(() => held.promise);
  const pending = f.store.refreshPauseState();
  let stop = () => {};
  try {
    await vi.waitFor(() => expect(read).toHaveBeenCalledTimes(1));
    stop = f.store.observe(20); stop();
    held.resolve({ declaration: observation("PAUSED", [cause("obsolete")]) });
    await pending;
    expect(read).toHaveBeenCalledTimes(1);
    expect(f.store.getSnapshot().pauseState?.gate).toBe("OPEN");
    stop = f.store.observe(60_000);
    await vi.waitFor(() => expect(read).toHaveBeenCalledTimes(2));
    expect(f.store.getSnapshot().pauseState?.gate).toBe("OPEN");
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { stop(); held.resolve({ declaration: observation() }); await pending; }
});

test("a pause accepted after observer stop keeps its receipt without launching another observation", async () => {
  const read = vi.fn(async () => ({ declaration: observation() }));
  const offered = deferred<SessionCommandResult>();
  const offer = vi.fn((_original: OriginalSessionCommand) => offered.promise);
  const f = fixture({ pauseState: read, offer }); await observe(f.store);
  const command = f.store.pause();
  let stop = () => {};
  try {
    await vi.waitFor(() => expect(offer).toHaveBeenCalledTimes(1));
    stop = f.store.observe(20); stop();
    const readCount = read.mock.calls.length;
    offered.resolve(admission(offer.mock.calls[0]![0]));
    await command;
    expect(f.store.getSnapshot().commands[0]?.accepted?.disposition).toBe("ACCEPTED");
    expect(read).toHaveBeenCalledTimes(readCount);
  } finally { stop(); if (offer.mock.calls[0]) offered.resolve(admission(offer.mock.calls[0][0])); await command; }
});

test.each(["capability", "resume-action", "allowance"] as const)("a profile without pause %s has no controls or pause polling", async missing => {
  const declaration = (await sessionClient().methods.creationReceipt(turnTarget)).declaration;
  const receipt = declaration.commandView.receipt;
  const profile = receipt.effectiveProfile.value;
  const value = missing === "capability" ? { ...profile, capabilities: [] }
    : missing === "resume-action" ? { ...profile, execution: { actions: ["PAUSE_TURN"] } }
      : { ...profile, limits: { session: { maxSessionPauseCauses: "0" } } };
  const creationReceipt = vi.fn(async () => ({ declaration: { ...declaration, commandView: {
    receipt: { ...receipt, effectiveProfile: { ...receipt.effectiveProfile, value } } } } }));
  const f = fixture({ creationReceipt });
  await observe(f.store); await f.store.refreshPauseState(); await f.store.refresh();
  display(f.store);
  expect(f.store.getSnapshot().pauseSupport).toBe("UNSUPPORTED");
  expect(creationReceipt).toHaveBeenCalledTimes(1);
  expect(f.methods.pauseState).not.toHaveBeenCalled();
  expect(screen.queryByRole("region", { name: "暂停与继续" })).toBeNull();
  expect(screen.queryByRole("button", { name: "暂停执行" })).toBeNull();
  await act(async () => { await f.store.pause(); await f.store.resume(cause()); });
  expect(f.methods.offer).not.toHaveBeenCalled();
});
