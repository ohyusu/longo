import { afterEach, expect, test, vi } from "vitest";
import { act, cleanup, render, screen, within } from "@testing-library/react";
import type { SessionReadResult, TurnTargetParams } from "@ohyusu/longo-app-client/client";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { intentStorage, sessionAuthority, sessionClient, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";

afterEach(() => { cleanup(); vi.useRealTimers(); });
const prefix = { observationId: "observation-a", throughSequence: "1", text: "partial",
  truncated: false, observationClosed: false };
function response(target: TurnTargetParams = turnTarget, preview: typeof prefix | undefined = prefix): SessionReadResult {
  return { declaration: { apiVersion: "1", turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId },
    ...(preview === undefined ? {} : { preview }) } };
}
function absent(target = turnTarget): SessionReadResult {
  return { declaration: { apiVersion: "1", turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId } } };
}
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(accept => { resolve = accept; });
  return { promise, resolve };
}
function fixture() {
  const modelProgress = vi.fn(async (target: TurnTargetParams) => response(target));
  const { client, methods } = sessionClient({ modelProgress });
  const storage = intentStorage(); const retained = vi.spyOn(storage, "setItem");
  const store = new SessionControlStore(client, sessionAuthority, "parent", storage, () => {});
  return { store, modelProgress, methods, retained };
}

test("replaces cumulative text and a new observation without writing an intent or durable output", async () => {
  const f = fixture();
  await f.store.select(turnTarget);
  expect(f.store.getSnapshot().modelProgress?.text).toBe("partial");
  f.modelProgress.mockResolvedValueOnce(response(turnTarget, { ...prefix, throughSequence: "2", text: "partial text" }));
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress?.text).toBe("partial text");
  f.modelProgress.mockResolvedValueOnce(response(turnTarget, { ...prefix, observationId: "observation-b", throughSequence: "0", text: "new call" }));
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress?.text).toBe("new call");
  expect(f.store.getSnapshot().outputs).toEqual([]);
  expect(f.store.getSnapshot().commands).toEqual([]);
  expect(f.retained).not.toHaveBeenCalled();
  expect(f.methods.offer).not.toHaveBeenCalled();
});

test("absence and transport failure clear only the transient preview; reconnect rereads original target", async () => {
  const f = fixture(); await f.store.select(turnTarget);
  const originalTurn = f.store.getSnapshot().turn;
  f.modelProgress.mockResolvedValueOnce(absent());
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress?.text).toBe("partial");
  f.modelProgress.mockRejectedValueOnce(new Error("connection lost"));
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  expect(f.store.getSnapshot().turn).toEqual(originalTurn);
  expect(f.store.getSnapshot().submissionReadiness).toBe("READY");
  expect(f.store.getSnapshot().diagnostic).toBeUndefined();
  await f.store.refresh();
  expect(f.modelProgress).toHaveBeenLastCalledWith(turnTarget);
  expect(f.store.getSnapshot().modelProgress?.text).toBe("partial");
  expect(f.retained).not.toHaveBeenCalled();
});

test("a stalled preview is bounded to one read and cannot delay authoritative state or cancellation", async () => {
  const f = fixture(); const pending = deferred<SessionReadResult>();
  f.modelProgress.mockReturnValueOnce(pending.promise);
  await f.store.select(turnTarget);
  expect(f.store.getSnapshot().turn).toEqual(turnObservation());
  await f.store.refresh(); await f.store.refresh();
  expect(f.modelProgress).toHaveBeenCalledTimes(1);
  expect(f.methods.turn).toHaveBeenCalledTimes(3);
  await f.store.cancel();
  expect(f.methods.offer).toHaveBeenCalledTimes(1);
  expect(f.methods.offer.mock.calls[0]?.[0].method).toBe("turn/cancel");
  pending.resolve(response()); await pending.promise;
});

test("authoritative terminal state clears existing preview and ignores an already pending late response", async () => {
  const f = fixture(); await f.store.select(turnTarget);
  const pending = deferred<SessionReadResult>(); f.modelProgress.mockReturnValueOnce(pending.promise);
  await f.store.refresh();
  f.methods.turn.mockResolvedValueOnce({ declaration: turnObservation(turnTarget, "TERMINAL") });
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  expect(f.store.getSnapshot().turn).toEqual(turnObservation(turnTarget, "TERMINAL"));
  pending.resolve(response(turnTarget, { ...prefix, text: "late text" })); await pending.promise;
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  expect(f.modelProgress).toHaveBeenCalledTimes(2);
});

test("switching the selected turn discards the old response and uses the new target on the next read", async () => {
  const f = fixture(); const pending = deferred<SessionReadResult>();
  f.modelProgress.mockReturnValueOnce(pending.promise);
  await f.store.select(turnTarget);
  const another = { ...turnTarget, turnId: "another-turn" };
  await f.store.select(another);
  pending.resolve(response()); await pending.promise; await Promise.resolve();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  await f.store.refresh();
  expect(f.modelProgress).toHaveBeenLastCalledWith(another);
  expect(f.store.getSnapshot().modelProgress?.text).toBe("partial");
});

test("unsubscribing clears preview and ignores late reads without cancelling business work", async () => {
  const f = fixture(); await f.store.select(turnTarget);
  const pending = deferred<SessionReadResult>(); f.modelProgress.mockReturnValueOnce(pending.promise);
  await f.store.refresh();
  const stop = f.store.observe(); stop();
  pending.resolve(response()); await pending.promise;
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  expect(f.methods.offer).not.toHaveBeenCalled();
});

test("invalid target or unsafe extra provider fields fail closed without erasing task facts", async () => {
  const f = fixture(); await f.store.select(turnTarget);
  f.modelProgress.mockResolvedValueOnce(response({ ...turnTarget, scope: "another-scope" }));
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  f.modelProgress.mockResolvedValueOnce({ declaration: { ...response().declaration,
    preview: { ...prefix, toolArguments: { secret: "never render" } } } });
  await f.store.refresh();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();
  expect(f.store.getSnapshot().turn).toEqual(turnObservation());
  expect(f.store.getSnapshot().diagnostic).toBeUndefined();
});

test("closed or truncated preview remains plain escaped text, separate from task state and final results", async () => {
  const f = fixture(); const text = '<img src=x onerror="alert(1)">partial';
  f.modelProgress.mockResolvedValueOnce(response(turnTarget, { ...prefix, text, truncated: true, observationClosed: true }));
  await f.store.select(turnTarget);
  vi.spyOn(f.store, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={f.store} /></ProductI18nProvider>);
  const region = screen.getByRole("region", { name: "Live model preview" });
  expect(within(region).getByText(text).textContent).toBe(text);
  expect(region.querySelector("img")).toBeNull();
  expect(within(region).getByText("The preview reached its length limit. Check the final results.")).toBeTruthy();
  expect(within(region).getByText("This preview has ended. Check task state to see whether the task has finished.")).toBeTruthy();
  expect(screen.getByText("Turn: RUNNING")).toBeTruthy();
  expect(screen.getByText("No committed output is available yet.")).toBeTruthy();
  expect(f.store.getSnapshot().outputs).toEqual([]);
  await act(async () => { f.methods.turn.mockResolvedValueOnce({ declaration: turnObservation(turnTarget, "TERMINAL") }); await f.store.refresh(); });
  expect(screen.queryByRole("region", { name: "Live model preview" })).toBeNull();
});

test.each(["FORBIDDEN", "connection lost"])("a %s state read retires a pending preview even after metadata becomes readable again", async failure => {
  const f = fixture(); const pending = deferred<SessionReadResult>();
  f.modelProgress.mockReturnValueOnce(pending.promise);
  await f.store.select(turnTarget);
  f.methods.snapshot.mockRejectedValueOnce(new Error(failure));
  await f.store.refresh();
  expect(f.store.getSnapshot().turn).toBeUndefined();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();

  await f.store.refresh();
  expect(f.store.getSnapshot().turn).toEqual(turnObservation());
  expect(f.modelProgress).toHaveBeenCalledTimes(1);
  pending.resolve(response(turnTarget, { ...prefix, text: "authorized before the failed observation" }));
  await pending.promise; await Promise.resolve();
  expect(f.store.getSnapshot().modelProgress).toBeUndefined();

  await f.store.refresh();
  expect(f.modelProgress).toHaveBeenCalledTimes(2);
  expect(f.store.getSnapshot().modelProgress?.text).toBe("partial");
  expect(f.methods.offer).not.toHaveBeenCalled();
});
