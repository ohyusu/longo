import { afterEach, expect, test, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import type { OriginalSessionCommand, SessionDocument, SessionCommandResult, SessionDeliveryCommitParams } from "@ohyusu/longo-app-client/client";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { admission, intentStorage, sessionAuthority, sessionClient, turnObservation, turnTarget } from "./runtime-fixtures/session-authority";

afterEach(cleanup);
const journalKey = "compileflow.original-session-intents.v1.parent";
const session = { scope: turnTarget.scope, sessionId: turnTarget.sessionId };
const reviewRef = `sha256:${"d".repeat(64)}`;
const preparedCallRef = `sha256:${"b".repeat(64)}`;
const preparedCallViewRef = `sha256:${"c".repeat(64)}`;
const interactionRef = { turnRef: { sessionRef: session, turnId: turnTarget.turnId }, interactionId: "decision" };
const observed: SessionDocument = { interaction: { interactionRef, revision: "7", state: "PENDING", preparedCallRef, preparedCallViewRef } };
const reviewView = { interactionRef, interactionRevision: "7", preparedCallRef, approvalDeadline: "2099-01-01T00:00:00Z", toolBindingId: "tool" };
const workspace = { ...session, reviewRef, baseCommit: "a".repeat(40), files: [],
  verification: { status: "VERIFIED", kind: "TEST", turnId: turnTarget.turnId } };
function deferred<T>() {
  let resolve!: (value: T) => void; let reject!: (cause: unknown) => void;
  const promise = new Promise<T>((ok, fail) => { resolve = ok; reject = fail; });
  return { promise, resolve, reject };
}
function delivery(): SessionDeliveryCommitParams {
  return { ...session, reviewRef, operationId: "11111111-1111-4111-8111-111111111111",
    expectedHeadOid: "a".repeat(40), expectedTreeOid: "b".repeat(40), previewDigest: "c".repeat(64), message: "Deliver exact original" };
}
function deliveryResult(params = delivery()) {
  return { ...session, reviewRef, operationId: params.operationId, outcome: "UNKNOWN", currentHeadOid: params.expectedHeadOid,
    receipt: [], reasonCode: "git.commit-outcome-unknown", explanation: "Unconfirmed original", deliveryComplete: false,
    targetHandoff: { status: "UNKNOWN" }, targetVerification: { status: "NOT_STARTED" } };
}
function fixture(overrides: Record<string, unknown> = {}, retained = intentStorage()) {
  const pendingTurn = turnObservation(turnTarget, "WAITING");
  const { client, methods } = sessionClient({
    turn: vi.fn(async () => ({ declaration: { ...pendingTurn, turn: { ...pendingTurn.turn as object, progress: { state: "WAITING", interactionRefs: [interactionRef] } } } })),
    interaction: vi.fn(async () => ({ declaration: observed })),
    preparedView: vi.fn(async () => ({ declaration: reviewView })),
    workspaceReview: vi.fn(async () => workspace),
    deliveryPreview: vi.fn(async () => ({ ...session, reviewRef, outcome: "READY",
      headOid: "a".repeat(40), treeOid: "b".repeat(40), previewDigest: "c".repeat(64), suggestedMessage: "Deliver original", files: [] })),
    deliveryReconcile: vi.fn(async () => deliveryResult()), ...overrides,
  });
  const navigate = vi.fn(); const store = new SessionControlStore(client, sessionAuthority, "parent", retained, navigate);
  return { store, methods, retained, navigate };
}
async function attempt(work: Promise<void>) { try { await work; return undefined; } catch (cause) { return cause; } }

test.each(["workspace", "prepared", "preview", "reconcile"] as const)(
  "a held %s read cannot block original cancel or release ordinary busy", async kind => {
    const held = deferred<unknown>(); const retained = intentStorage();
    retained.setItem("compileflow.original-session-deliveries.v1.parent", JSON.stringify([delivery()]));
    const method = { workspace: "workspaceReview", prepared: "preparedView", preview: "deliveryPreview", reconcile: "deliveryReconcile" }[kind];
    const read = vi.fn(() => held.promise); const f = fixture({ [method]: read }, retained);
    await f.store.select(turnTarget);
    if (kind === "preview") await f.store.reviewWorkspace();
    const pending = kind === "workspace" ? f.store.reviewWorkspace() : kind === "prepared" ? f.store.review(observed)
      : kind === "preview" ? f.store.previewDelivery() : f.store.reconcileDelivery(f.store.getSnapshot().deliveryIntents[0]!);
    expect(read).toHaveBeenCalledTimes(1);
    const busyDuringRead = f.store.getSnapshot().busy;
    await attempt(f.store.cancel());
    const offeredBeforeRelease = f.methods.offer.mock.calls.length;
    const busyAfterControl = f.store.getSnapshot().busy;
    held.resolve(kind === "workspace" ? workspace : kind === "prepared" ? { declaration: reviewView }
      : kind === "reconcile" ? deliveryResult() : { ...session, reviewRef, outcome: "NOT_READY" });
    await pending;
    expect(busyDuringRead).toBe(true);
    expect(offeredBeforeRelease).toBe(1);
    expect(busyAfterControl).toBe(true);
    expect(f.store.getSnapshot().busy).toBe(false);
    expect(f.store.getSnapshot().commands[0]?.original).toMatchObject({ method: "turn/cancel", params: turnTarget });
    expect(f.store.getSnapshot().workspaceReview).toBeUndefined();
    expect(f.store.getSnapshot().deliveryPreview).toBeUndefined();
    expect(f.store.getSnapshot().deliveryResult).toBeUndefined();
    expect(f.store.getSnapshot().reviews).toEqual([]);
  });

test.each(["unchanged", "new revision", "different material"] as const)(
  "a pending review settles against the %s interaction returned by the next poll", async change => {
    const held = deferred<unknown>();
    let interaction = observed.interaction;
    const f = fixture({ preparedView: () => held.promise,
      interaction: async () => ({ declaration: { interaction: structuredClone(interaction) } }) });
    await f.store.select(turnTarget);
    const initial = f.store.getSnapshot().interactions[0]!;
    const pending = f.store.review(initial);
    if (change === "new revision") interaction = { ...interaction as object, revision: "8" };
    if (change === "different material") interaction = { ...interaction as object, preparedCallViewRef: `sha256:${"f".repeat(64)}` };
    await f.store.refresh();
    const latest = f.store.getSnapshot().interactions[0]!;
    expect(latest).not.toBe(initial);
    held.resolve({ declaration: reviewView });
    await pending;
    expect(f.methods.offer).not.toHaveBeenCalled();
    if (change === "unchanged") {
      const [review] = f.store.getSnapshot().reviews;
      expect(review?.interaction).toBe(latest);
      await f.store.approve(review!);
      expect(f.methods.offer.mock.calls[0]?.[0]).toMatchObject({ method: "interaction/respond",
        params: { ...turnTarget, request: { expectedRevision: "7", decision: { kind: "APPROVE", preparedCallRef } } } });
    } else {
      expect(f.store.getSnapshot().reviews).toEqual([]);
    }
  });

test("reject does not need a slow prepared view, while approval still requires the exact completed review", async () => {
  const held = deferred<unknown>(); const f = fixture({ preparedView: vi.fn(() => held.promise) });
  await f.store.select(turnTarget); const read = f.store.review(observed);
  await expect(f.store.approve({ interaction: observed, view: reviewView })).rejects.toThrow("Review the original operation");
  await attempt(f.store.reject(observed));
  const calls = [...f.methods.offer.mock.calls]; held.resolve({ declaration: reviewView }); await read;
  expect(calls).toHaveLength(1);
  expect(calls[0]?.[0]).toMatchObject({ method: "interaction/respond", params: { ...turnTarget,
    interactionId: "decision", request: { expectedRevision: "7", decision: { kind: "REJECT", reasonCode: "USER_REJECTED" } } } });
  expect(f.store.getSnapshot().reviews).toEqual([]);
});

test("completed exact approval stays available during an unrelated read and is saved before send", async () => {
  const held = deferred<unknown>(); const f = fixture({ workspaceReview: vi.fn(() => held.promise) });
  await f.store.select(turnTarget); await f.store.review(observed); const reviewed = f.store.getSnapshot().reviews[0]!;
  f.methods.offer.mockImplementation(async original => {
    expect(JSON.parse(f.retained.getItem(journalKey)!)[0].original).toEqual(original);
    return admission(original);
  });
  const read = f.store.reviewWorkspace(); await attempt(f.store.approve(reviewed));
  const calls = [...f.methods.offer.mock.calls]; held.resolve(workspace); await read;
  expect(calls).toHaveLength(1);
  expect(calls[0]?.[0]).toMatchObject({ method: "interaction/respond", params: { request: {
    expectedRevision: "7", decision: { kind: "APPROVE", preparedCallRef } } } });
  expect(JSON.stringify(calls)).not.toContain(preparedCallViewRef);
  await expect(f.store.approve(reviewed)).rejects.toThrow("Review the original operation");
});

test("simultaneous duplicate control offers share one retained original and one authority request", async () => {
  const held = deferred<SessionCommandResult>(); const offer = vi.fn((_original: OriginalSessionCommand) => held.promise); const f = fixture({ offer });
  await f.store.select(turnTarget);
  const first = attempt(f.store.cancel()); const second = attempt(f.store.cancel());
  await vi.waitFor(() => expect(offer).toHaveBeenCalledTimes(1));
  const original = offer.mock.calls[0]![0] as OriginalSessionCommand;
  const during = f.store.getSnapshot();
  held.resolve(admission(original)); const outcomes = await Promise.all([first, second]);
  expect(outcomes).toEqual([undefined, undefined]);
  expect(during.commands.map(card => card.original)).toEqual([original]);
  expect(during.busy).toBe(false);
  expect(f.store.getSnapshot().commands).toHaveLength(1);
  expect(offer).toHaveBeenCalledTimes(1);
});

test("explicit concurrent retries join the already retained original key while ordinary work remains serialized", async () => {
  const held = deferred<SessionCommandResult>();
  const offer = vi.fn(async (original: OriginalSessionCommand) => admission(original));
  const read = deferred<unknown>(); const workspaceReview = vi.fn(() => read.promise);
  offer.mockRejectedValueOnce(new Error("lost acknowledgement")); const f = fixture({ offer, workspaceReview });
  await f.store.select(turnTarget); await f.store.cancel();
  const original = f.store.getSnapshot().commands[0]!.original;
  const ordinary = f.store.reviewWorkspace(); offer.mockImplementation(() => held.promise);
  const first = attempt(f.store.retry(original)); const second = attempt(f.store.retry(original));
  await vi.waitFor(() => expect(offer).toHaveBeenCalledTimes(2));
  const persisted = JSON.parse(f.retained.getItem(journalKey)!);
  await expect(f.store.create()).rejects.toThrow("Wait for the current Session operation");
  held.resolve(admission(original)); expect(await Promise.all([first, second])).toEqual([undefined, undefined]);
  expect(f.store.getSnapshot().busy).toBe(true); expect(f.store.getSnapshot().controlsInFlight).toEqual([]);
  read.resolve(workspace); await ordinary;
  expect(persisted.map((entry: { original: OriginalSessionCommand }) => entry.original)).toEqual([original]);
  expect(offer.mock.calls[1]).toEqual([original, true]);
  expect(f.store.getSnapshot().commands).toHaveLength(1);
});

test("control persistence failure never reaches authority and releases only its own admission", async () => {
  const held = deferred<unknown>(); const retained = { getItem: () => null, setItem: () => { throw new Error("storage unavailable"); } };
  const f = fixture({ workspaceReview: vi.fn(() => held.promise) }, retained);
  await f.store.select(turnTarget); const read = f.store.reviewWorkspace(); await attempt(f.store.cancel());
  const busy = f.store.getSnapshot().busy; const diagnostic = f.store.getSnapshot().diagnostic;
  held.resolve(workspace); await read;
  expect(f.methods.offer).not.toHaveBeenCalled(); expect(busy).toBe(true);
  expect(diagnostic).toContain("storage unavailable");
});

test("a delayed accepted control preserves its receipt without navigating away from a newer selection", async () => {
  const held = deferred<SessionCommandResult>(); const offer = vi.fn((_original: OriginalSessionCommand) => held.promise); const f = fixture({ offer });
  await f.store.select(turnTarget); const control = attempt(f.store.cancel());
  await vi.waitFor(() => expect(offer).toHaveBeenCalledTimes(1));
  const next = { scope: "new-scope", sessionId: "new-session" }; await f.store.select(next);
  const selectionBeforeReply = f.store.getSnapshot().selection;
  const original = offer.mock.calls[0]![0] as OriginalSessionCommand;
  held.resolve(admission(original)); await control;
  expect(selectionBeforeReply).toEqual(next);
  expect(f.store.getSnapshot().selection).toEqual(next);
  expect(f.store.getSnapshot().commands[0]?.accepted).toEqual(admission(original));
  expect(f.navigate).toHaveBeenLastCalledWith(next);
});

test("eight independent controls are bounded without blocking ordinary work or allocating a ninth original", async () => {
  const held = deferred<SessionCommandResult>(); const offer = vi.fn((_original: OriginalSessionCommand) => held.promise); const f = fixture({ offer });
  const controls: Promise<unknown>[] = [];
  for (let i = 0; i < 9; i++) {
    await f.store.select({ ...turnTarget, turnId: `turn-${i}` }); controls.push(attempt(f.store.cancel()));
    await Promise.resolve(); await Promise.resolve();
  }
  const calls = [...offer.mock.calls]; const snapshot = f.store.getSnapshot();
  held.resolve({ disposition: "ACCEPTANCE_UNCONFIRMED", scope: session.scope, commandKey: "unused",
    declaration: {}, unconfirmedReason: "TRANSPORT", projectionFailure: "" }); await Promise.all(controls);
  expect(calls).toHaveLength(8); expect(snapshot.commands).toHaveLength(8);
  expect(snapshot.busy).toBe(false); expect(snapshot.diagnostic).toContain("control requests");
  expect(f.store.getSnapshot().controlsInFlight).toEqual([]);
});

test("the workbench keeps cancel and reject enabled while ordinary review is held", async () => {
  const held = deferred<unknown>(); const f = fixture({ preparedView: vi.fn(() => held.promise) });
  await f.store.select(turnTarget); vi.spyOn(f.store, "observe").mockReturnValue(() => {});
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={f.store} /></ProductI18nProvider>);
  let reading!: Promise<void>;
  await act(async () => { reading = f.store.review(observed); });
  const cancel = screen.getByRole("button", { name: "Request cancellation" }) as HTMLButtonElement;
  const reject = screen.getByRole("button", { name: "Reject this proposal" }) as HTMLButtonElement;
  const enabled = { cancel: !cancel.disabled, reject: !reject.disabled };
  await act(async () => { fireEvent.click(cancel); });
  const calls = f.methods.offer.mock.calls.length;
  await act(async () => { held.resolve({ declaration: reviewView }); await reading; });
  expect(enabled).toEqual({ cancel: true, reject: true }); expect(calls).toBe(1);
});
