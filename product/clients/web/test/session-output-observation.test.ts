import { expect, test, vi } from "vitest";
import { SessionControlStore } from "@/product/session/session-control-store";
import { intentStorage, readCut, sessionAuthority, sessionClient, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";
import type { SessionDocument } from "@ohyusu/longo-app-client/client";

const first = { outputId: "answer", kind: "MESSAGE", contentRef: `sha256:${"a".repeat(64)}`, byteLength: "100", mediaType: "application/json" };
const second = { ...first, outputId: "tool", kind: "TOOL_RESULT", contentRef: `sha256:${"b".repeat(64)}` };
const body = (text: string) => ({ declaration: { schema: "compileflow-agent.message-payload/v1", content: [{ type: "text", text }] } });
function deferred<T>() {
  let resolve!: (value: T) => void; let reject!: (cause: Error) => void;
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}
function fixture() {
  let cut = { ...readCut }; let references = [first, second];
  const content = vi.fn(async () => body("approved body"));
  const { client, methods } = sessionClient({
    turn: async () => ({ declaration: { ...turnObservation(turnTarget, "TERMINAL", references.length), readCut: cut } }),
    outputs: async (request: { originalTurn: SessionDocument }) => ({ declaration: {
      apiVersion: "1", readCut: request.originalTurn.readCut, collectionRef: "outputs-1", items: references,
    } }), content,
  });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  return { store, content, methods, setCut: (next: typeof cut) => { cut = next; },
    setReferences: (next: typeof references) => { references = next; } };
}

test("slow content cannot hide an observed terminal Turn or its complete original references", async () => {
  const f = fixture(); const one = deferred<ReturnType<typeof body>>(); const two = deferred<ReturnType<typeof body>>();
  f.content.mockImplementationOnce(() => one.promise).mockImplementationOnce(() => two.promise);
  const pending = f.store.select(turnTarget);
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(1));
    expect(f.store.getSnapshot().turn).toMatchObject({ turn: { progress: { state: "TERMINAL" } } });
    expect(f.store.getSnapshot().outputs).toEqual([{ reference: first }, { reference: second }]);
    expect(f.store.getSnapshot().refreshing).toBe(true);
    one.resolve(body("first arrived"));
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(2));
    expect(f.store.getSnapshot().outputs[0]?.content).toEqual(body("first arrived").declaration);
    expect(f.store.getSnapshot().outputs[1]).toEqual({ reference: second });
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { one.resolve(body("first arrived")); two.resolve(body("second arrived")); await pending; }
  expect(f.store.getSnapshot().refreshing).toBe(false);
});

test("late content from a replaced selection cannot publish or start reading its remaining references", async () => {
  const f = fixture(); const late = deferred<ReturnType<typeof body>>();
  f.content.mockImplementationOnce(() => late.promise);
  const original = f.store.select(turnTarget);
  await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(1));
  const selected = { scope: "other-scope", sessionId: "other-session" };
  const replacement = f.store.select(selected);
  late.resolve(body("must not appear in the other Session"));
  await Promise.all([original, replacement]);
  expect(f.store.getSnapshot().selection).toEqual(selected);
  expect(f.store.getSnapshot().turn).toBeUndefined();
  expect(f.store.getSnapshot().outputs).toEqual([]);
  expect(f.content).toHaveBeenCalledTimes(1);
  expect(f.methods.offer).not.toHaveBeenCalled();
});

test("same-prefix continuity never skips current permission reads and a denial replaces content immediately", async () => {
  const f = fixture(); await f.store.select(turnTarget);
  const previouslyRead = f.store.getSnapshot().outputs[0]?.content;
  f.setCut({ ...readCut, observedAt: "2026-11-05T00:00:01Z" });
  const denied = deferred<ReturnType<typeof body>>(); const later = deferred<ReturnType<typeof body>>();
  f.content.mockImplementationOnce(() => denied.promise).mockImplementationOnce(() => later.promise);
  const pending = f.store.refresh();
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(3));
    expect(f.store.getSnapshot().outputs[0]?.content).toBe(previouslyRead);
    denied.reject(new Error("FORBIDDEN"));
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(4));
    expect(f.store.getSnapshot().outputs[0]).toEqual({ reference: first, unavailable: "FORBIDDEN" });
    expect(f.store.getSnapshot().turn).toMatchObject({ turn: { progress: { state: "TERMINAL" } } });
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { denied.resolve(body("ignored after denial")); later.resolve(body("second revalidated")); await pending; }
});

test.each(["cut", "reference"] as const)("a changed %s does not inherit previously disclosed content", async change => {
  const f = fixture(); await f.store.select(turnTarget);
  const next = change === "reference" ? { ...first, contentRef: `sha256:${"c".repeat(64)}` } : first;
  if (change === "cut") f.setCut({ ...readCut, revision: "2", viewRef: "view-2" });
  else f.setReferences([next, second]);
  const fresh = deferred<ReturnType<typeof body>>(); f.content.mockImplementationOnce(() => fresh.promise);
  const pending = f.store.refresh();
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(3));
    expect(f.store.getSnapshot().outputs[0]).toEqual({ reference: next });
    if (change === "cut") expect(f.store.getSnapshot().outputs[1]).toEqual({ reference: second });
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { fresh.resolve(body("fresh disclosure")); await pending; }
  expect(f.content).toHaveBeenCalledTimes(4);
});

test("newly readable content and retained bodies share one inline display budget during refresh", async () => {
  const f = fixture();
  f.setReferences(Array.from({ length: 5 }, (_, index) => ({ ...first, outputId: "output-" + index,
    contentRef: "sha256:" + String(index + 1).repeat(64), byteLength: "262144" })));
  f.content.mockRejectedValueOnce(new Error("temporarily unavailable"));
  await f.store.select(turnTarget);
  const visibleBytes = () => f.store.getSnapshot().outputs.reduce((sum, view) =>
    sum + (view.content === undefined ? 0 : Number(view.reference.byteLength)), 0);
  expect(visibleBytes()).toBe(1048576);
  let peak = visibleBytes();
  const unsubscribe = f.store.subscribe(() => { peak = Math.max(peak, visibleBytes()); });
  const slower = deferred<ReturnType<typeof body>>();
  f.content.mockResolvedValueOnce(body("first is now readable")).mockImplementationOnce(() => slower.promise);
  const pending = f.store.refresh();
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(7));
    expect(peak).toBeLessThanOrEqual(1048576);
    expect(f.store.getSnapshot().outputs).toHaveLength(5);
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { slower.resolve(body("second revalidated")); await pending; unsubscribe(); }
  expect(visibleBytes()).toBeLessThanOrEqual(1048576);
});
