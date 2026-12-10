import { expect, test, vi } from "vitest";
import { SessionControlStore } from "@/product/session/session-control-store";
import { intentStorage, readCut, sessionAuthority, sessionClient, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";
import type { SessionDocument } from "@ohyusu/longo-app-client/client";

const first = { outputId: "old-answer", kind: "MESSAGE", contentRef: `sha256:${"a".repeat(64)}`, byteLength: "100", mediaType: "application/json" };
const suffix = { ...first, outputId: "old-suffix", contentRef: `sha256:${"b".repeat(64)}` };
const latest = { ...first, outputId: "latest-answer", contentRef: `sha256:${"c".repeat(64)}` };
const body = (text: string) => ({ declaration: { schema: "compileflow-agent.message-payload/v1", content: [{ type: "text", text }] } });
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(yes => { resolve = yes; });
  return { promise, resolve };
}
function fixture() {
  let cut = { ...readCut }; let references = [first, suffix]; let state = "RUNNING";
  const content = vi.fn(async (_request: { contentRef: string }) => body("current authorized body"));
  const interactionRef = { turnRef: { sessionRef: { scope: turnTarget.scope, sessionId: turnTarget.sessionId }, turnId: turnTarget.turnId }, interactionId: "original-decision" };
  const interaction = vi.fn(async () => ({ declaration: { apiVersion: "1", readCut: { ...cut },
    interaction: { interactionRef, revision: "1", state: "PENDING", preparedCallRef: "original-call", preparedCallViewRef: "original-view" } } }));
  const { client, methods } = sessionClient({
    turn: vi.fn(async () => {
      const observation = turnObservation(turnTarget, state, references.length);
      const turn = observation.turn as SessionDocument;
      return { declaration: { ...observation, readCut: { ...cut }, turn: { ...turn,
        progress: state === "WAITING" ? { state, interactionRefs: [interactionRef] } : turn.progress } } };
    }),
    outputs: vi.fn(async (request: { originalTurn: SessionDocument }) => ({ declaration: {
      apiVersion: "1", readCut: request.originalTurn.readCut, collectionRef: "outputs-1", items: [...references],
    } })),
    interaction,
    content,
  });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  return { store, content, methods, interaction, interactionRef,
    advance: (revision: string, next = [latest], nextState = "WAITING", observedAt = readCut.observedAt) => {
      cut = { ...readCut, revision, viewRef: "view-" + revision, observedAt }; references = next; state = nextState;
    } };
}

test.each(["changed", "retained"] as const)("a new cut publishes with %s references while old content is pending; late content cannot overwrite it", async referenceMode => {
  const f = fixture(); const old = deferred<ReturnType<typeof body>>(); f.content.mockImplementationOnce(() => old.promise);
  const pending = [f.store.select(turnTarget)];
  const latePublications: unknown[] = [];
  let contentSettled = false; void pending[0]!.then(() => { contentSettled = true; });
  const unsubscribe = f.store.subscribe(() => {
    if (JSON.stringify(f.store.getSnapshot().outputs).includes("obsolete body")) latePublications.push(f.store.getSnapshot());
  });
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(1));
    const references = referenceMode === "changed" ? [latest] : [first];
    f.advance("2", references); pending.push(f.store.refresh());
    // This assertion must pass before the old body resolves.
    await vi.waitFor(() => expect(f.store.getSnapshot().turn?.readCut).toMatchObject({ revision: "2" }), { timeout: 300 });
    expect(f.store.getSnapshot().turn).toMatchObject({ turn: { progress: { state: "WAITING" } } });
    expect(f.store.getSnapshot().outputs).toEqual(references.map(reference => ({ reference })));
    expect(f.store.getSnapshot().interactions).toMatchObject([{ interaction: { interactionRef: f.interactionRef, state: "PENDING" } }]);
    expect(f.store.getSnapshot().busy).toBe(false);
    expect(f.content).toHaveBeenCalledTimes(1); // one body RPC, no overlapping reader
    expect(contentSettled).toBe(false); // state is usable even if the old RPC never settles
    old.resolve(body("obsolete body")); await Promise.all(pending);
    expect(f.store.getSnapshot().outputs).toEqual(references.map(reference => ({ reference, content: body("current authorized body").declaration })));
    expect(f.content.mock.calls.map(([request]) => request.contentRef)).toEqual([first.contentRef, references[0]!.contentRef]);
    expect(latePublications).toEqual([]);
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { old.resolve(body("obsolete body")); await Promise.all(pending); unsubscribe(); }
});

test("periodic observation advances state and original decision references without waiting for content", async () => {
  vi.useFakeTimers();
  const f = fixture(); const old = deferred<ReturnType<typeof body>>(); f.content.mockImplementationOnce(() => old.promise);
  const selected = f.store.select(turnTarget); let stop = () => {};
  try {
    await vi.advanceTimersByTimeAsync(0);
    expect(f.content).toHaveBeenCalledTimes(1);
    stop = f.store.observe(20);
    await vi.advanceTimersByTimeAsync(0);
    f.advance("2");
    await vi.advanceTimersByTimeAsync(40);
    expect(f.store.getSnapshot().turn?.readCut).toMatchObject({ revision: "2" });
    expect(f.store.getSnapshot().interactions).toHaveLength(1);
    expect(f.store.getSnapshot().outputs).toEqual([{ reference: latest }]);
    expect(f.content).toHaveBeenCalledTimes(1);
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { stop(); old.resolve(body("obsolete body")); await selected; vi.useRealTimers(); }
});

test("only the latest pending cut is materialized after one old content request", async () => {
  const f = fixture(); const old = deferred<ReturnType<typeof body>>(); f.content.mockImplementationOnce(() => old.promise);
  const pending = [f.store.select(turnTarget)];
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(1));
    f.advance("2"); pending.push(f.store.refresh());
    await vi.waitFor(() => expect(f.store.getSnapshot().turn?.readCut).toMatchObject({ revision: "2" }), { timeout: 300 });
    const final = { ...latest, outputId: "final-answer", contentRef: `sha256:${"d".repeat(64)}` };
    f.advance("3", [final], "TERMINAL"); pending.push(f.store.refresh());
    await vi.waitFor(() => expect(f.store.getSnapshot().turn?.readCut).toMatchObject({ revision: "3" }));
    expect(f.content).toHaveBeenCalledTimes(1);
    old.resolve(body("obsolete body")); await Promise.all(pending);
    expect(f.content.mock.calls.map(([request]) => request.contentRef)).toEqual([first.contentRef, final.contentRef]);
    expect(f.store.getSnapshot().outputs).toEqual([{ reference: final, content: body("current authorized body").declaration }]);
    expect(f.store.getSnapshot().refreshing).toBe(false);
  } finally { old.resolve(body("obsolete body")); await Promise.all(pending); }
});

test("observedAt-only updates coalesce pending content but later refreshes recheck permission", async () => {
  const f = fixture(); const old = deferred<ReturnType<typeof body>>(); f.content.mockImplementationOnce(() => old.promise);
  const pending = [f.store.select(turnTarget)];
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(1));
    for (let second = 1; second <= 3; second++) {
      const observedAt = `2026-11-05T00:00:0${second}Z`;
      f.advance("1", [first, suffix], "RUNNING", observedAt); pending.push(f.store.refresh());
      await vi.waitFor(() => expect(f.store.getSnapshot().turn?.readCut).toMatchObject({ observedAt }), { timeout: 300 });
      expect(f.content).toHaveBeenCalledTimes(1);
    }
    old.resolve(body("same cut authorized body")); await Promise.all(pending);
    expect(f.content.mock.calls.map(([request]) => request.contentRef)).toEqual([first.contentRef, suffix.contentRef]);
    expect(f.store.getSnapshot().outputs[0]?.content).toEqual(body("same cut authorized body").declaration);
    f.content.mockRejectedValueOnce(new Error("FORBIDDEN"));
    await f.store.refresh();
    expect(f.content).toHaveBeenCalledTimes(4);
    expect(f.store.getSnapshot().outputs[0]).toEqual({ reference: first, unavailable: "FORBIDDEN" });
  } finally { old.resolve(body("same cut authorized body")); await Promise.all(pending); }
});
test("a denied state observation retires pending content without restoring previously visible bodies", async () => {
  const f = fixture(); await f.store.select(turnTarget);
  expect(f.store.getSnapshot().outputs.every(view => view.content !== undefined)).toBe(true);
  const old = deferred<ReturnType<typeof body>>(); f.content.mockImplementationOnce(() => old.promise);
  const pending = [f.store.refresh()];
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(3));
    f.methods.snapshot.mockRejectedValueOnce(new Error("FORBIDDEN"));
    pending.push(f.store.refresh());
    await vi.waitFor(() => expect(f.store.getSnapshot().diagnostic).toBe("FORBIDDEN"));
    expect(f.store.getSnapshot().turn).toBeUndefined();
    expect(f.store.getSnapshot().outputs).toEqual([]);
    expect(f.store.getSnapshot().interactions).toEqual([]);
    old.resolve(body("late formerly authorized content")); await Promise.all(pending);
    expect(f.store.getSnapshot().outputs).toEqual([]);
    expect(f.content).toHaveBeenCalledTimes(3);
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { old.resolve(body("late formerly authorized content")); await Promise.all(pending); }
});

test("stopping observation fences late bodies and their unread suffix without cancelling the owner", async () => {
  const f = fixture(); const old = deferred<ReturnType<typeof body>>(); f.content.mockImplementationOnce(() => old.promise);
  const selected = f.store.select(turnTarget); let stop = () => {};
  try {
    await vi.waitFor(() => expect(f.content).toHaveBeenCalledTimes(1));
    stop = f.store.observe(20); stop();
    old.resolve(body("late after unmount")); await selected;
    expect(f.store.getSnapshot().outputs).toEqual([{ reference: first }, { reference: suffix }]);
    expect(f.content).toHaveBeenCalledTimes(1);
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { stop(); old.resolve(body("late after unmount")); await selected; }
});

test("a replaced selection stops dispatching the obsolete snapshot's unread suffix", async () => {
  const f = fixture();
  const held = deferred<{ declaration: { lifecycle: string } }>();
  f.methods.snapshot.mockImplementationOnce(() => held.promise);
  const old = f.store.select(turnTarget);
  const selected = { scope: "other-scope", sessionId: "other-session" };
  try {
    await vi.waitFor(() => expect(f.methods.snapshot).toHaveBeenCalledTimes(1));
    const replacement = f.store.select(selected);
    held.resolve({ declaration: { lifecycle: "OPEN" } });
    await Promise.all([old, replacement]);
    expect(f.methods.workspaceReadiness.mock.calls).toEqual([[selected]]);
    expect(f.methods.turn).not.toHaveBeenCalled();
    expect(f.methods.outputs).not.toHaveBeenCalled();
    expect(f.store.getSnapshot().selection).toEqual(selected);
    expect(f.store.getSnapshot().submissionReadiness).toBe("READY");
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { held.resolve({ declaration: { lifecycle: "OPEN" } }); await old; }
});

test("a stopped observer cannot start interactions or outputs when its outstanding Turn read settles", async () => {
  const f = fixture();
  const held = deferred<{ declaration: SessionDocument }>();
  f.methods.turn.mockImplementationOnce(() => held.promise);
  const selected = f.store.select(turnTarget);
  let stop = () => {};
  try {
    await vi.waitFor(() => expect(f.methods.turn).toHaveBeenCalledTimes(1));
    stop = f.store.observe(20); stop();
    const old = turnObservation(turnTarget, "WAITING", 2);
    held.resolve({ declaration: { ...old, turn: { ...old.turn as SessionDocument,
      progress: { state: "WAITING", interactionRefs: [f.interactionRef] } } } });
    await selected;
    expect(f.interaction).not.toHaveBeenCalled();
    expect(f.methods.outputs).not.toHaveBeenCalled();
    expect(f.store.getSnapshot().turn).toBeUndefined();
    expect(f.methods.offer).not.toHaveBeenCalled();
  } finally { stop(); held.resolve({ declaration: turnObservation(turnTarget) }); await selected; }
});
