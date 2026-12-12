import { expect, test, vi } from "vitest";
import { SessionControlStore, type SessionIntentStorage } from "@/product/session/session-control-store";
import { readCut } from "./runtime-fixtures/session-authority";
import type { LongoSessionClient, SessionAuthorityInfo, SessionCommandResult, SessionWorkspaceReadinessResult } from "@ohyusu/longo-app-client/client";
const authority: SessionAuthorityInfo = { available: true, mode: "MANAGED", intentVersion: "cfa.command-intent/1", defaultCreateRequest: { releaseRef: `sha256:${"a".repeat(64)}` } };
function storage(): SessionIntentStorage {
  const data = new Map<string, string>(); return { getItem: key => data.get(key) ?? null, setItem: (key, value) => { data.set(key, value); } };
}
function accepted(key: string): SessionCommandResult {
  return { disposition: "ACCEPTED", scope: "parent", commandKey: key, unconfirmedReason: "", projectionFailure: "",
    declaration: { receipt: { result: { type: "SESSION_CREATED", sessionRef: { scope: "session-scope", sessionId: "original-session" } } } } };
}
test("persistence failure prevents offering a command", async () => {
  const offer = vi.fn(); const store = new SessionControlStore({ offer } as unknown as LongoSessionClient, authority, "parent",
    { getItem: () => null, setItem: () => { throw new Error("storage unavailable"); } }, () => {});
  await store.create(); expect(offer).not.toHaveBeenCalled(); expect(store.getSnapshot().diagnostic).toContain("storage unavailable");
});
test("lost reply retains exact command across recreation and explicit retry does not allocate a new key", async () => {
  const retained = storage(); const offer = vi.fn().mockRejectedValueOnce(new Error("lost reply"));
  const client = { offer } as unknown as LongoSessionClient;
  const first = new SessionControlStore(client, authority, "parent", retained, () => {});
  await first.create(); const original = first.getSnapshot().commands[0]!.original;
  expect(Object.isFrozen(original.params)).toBe(true);
  expect(first.getSnapshot().commands[0]!.diagnostic).toContain("Acceptance was not confirmed");
  const restored = new SessionControlStore(client, authority, "parent", retained, () => {});
  expect(offer).toHaveBeenCalledTimes(1);
  offer.mockResolvedValueOnce(accepted(original.params.commandKey));
  await restored.retry(restored.getSnapshot().commands[0]!.original);
  expect(offer.mock.calls[1]).toEqual([original, true]);
  expect(restored.getSnapshot().selection).toEqual({ scope: "session-scope", sessionId: "original-session" });
});
test("a later failed attempt preserves the already accepted original receipt", async () => {
  const offer = vi.fn().mockImplementation(async (original) => accepted(original.params.commandKey));
  const store = new SessionControlStore({ offer } as unknown as LongoSessionClient, authority, "parent", storage(), () => {});
  await store.create(); const original = store.getSnapshot().commands[0]!.original;
  const receipt = store.getSnapshot().commands[0]!.accepted;
  offer.mockRejectedValueOnce(new Error("permission changed")); await store.retry(original);
  expect(store.getSnapshot().commands[0]!.accepted).toBe(receipt);
  expect(store.getSnapshot().commands[0]!.diagnostic).toContain("permission changed");
});
test("unavailable observations clear prior current-state projections without replacing the full target", async () => {
  const snapshot = vi.fn().mockResolvedValueOnce({ declaration: { lifecycle: "OPEN" } })
    .mockRejectedValueOnce(new Error("FORBIDDEN"));
  const store = new SessionControlStore({ snapshot, workspaceReadiness: async () => ({ state: "UNKNOWN", preparationFailure: [] }) } as unknown as LongoSessionClient, authority, "parent", storage(), () => {});
  const selected = { scope: "original-scope", sessionId: "same-local-id" };
  await store.select(selected); expect(store.getSnapshot().snapshot).toBeDefined();
  await store.refresh(); expect(store.getSnapshot().snapshot).toBeUndefined();
  expect(store.getSnapshot().selection).toEqual(selected);
  expect(snapshot).toHaveBeenNthCalledWith(2, selected);
});
test.each(["original Turn reference", "accepted submission"])("observes %s through closed Session and Turn parameter shapes", async source => {
  const session = { scope: "scope", sessionId: "session" };
  const target = { ...session, turnId: "original-turn" };
  const interactionRef = { turnRef: { sessionRef: session, turnId: target.turnId }, interactionId: "decision" };
  const observed = { interaction: { interactionRef, revision: "1", state: "PENDING" } };
  const snapshot = vi.fn(async (params: Record<string, unknown>) => {
    // The installed Java Session decoder rejects Turn fields instead of ignoring them.
    for (const key of Object.keys(params)) if (!(key in session)) throw new Error(`Unknown params field: ${key}`);
    expect(params).toEqual(session); return { declaration: { lifecycle: "OPEN" } };
  });
  const readiness = vi.fn(async (params: unknown) => {
    expect(params).toEqual(session); return { ...session, state: "READY", preparationFailure: [] };
  });
  const turn = vi.fn(async (params: unknown) => {
    expect(params).toEqual(target); return { declaration: { readCut, turn: {
      outputs: { count: "0", collectionRef: "outputs-1" }, progress: { state: "WAITING", interactionRefs: [interactionRef] },
    } } };
  });
  const interaction = vi.fn(async (params: unknown) => {
    expect(params).toEqual({ ...target, interactionId: "decision" }); return { declaration: observed };
  });
  const offer = vi.fn(async (original) => ({ disposition: "ACCEPTED", ...session, commandKey: original.params.commandKey,
    unconfirmedReason: "", projectionFailure: "", declaration: { receipt: { result: { turnRef: interactionRef.turnRef } } } }));
  const store = new SessionControlStore({ snapshot, workspaceReadiness: readiness, turn, interaction, offer,
    outputs: async () => ({ declaration: { apiVersion: "1", readCut, collectionRef: "outputs-1", items: [] } }),
  } as unknown as LongoSessionClient, authority, "parent", storage(), () => {});
  if (source === "original Turn reference") await store.select(target);
  else { await store.select(session); await store.submit("the original instruction"); }
  await store.refresh();
  expect(store.getSnapshot().diagnostic).toBeUndefined();
  expect(store.getSnapshot().selection).toEqual(target);
  expect(store.getSnapshot().turn).toBeDefined();
  expect(store.getSnapshot().interactions).toEqual([observed]);
  expect(snapshot).toHaveBeenLastCalledWith(session); expect(turn).toHaveBeenLastCalledWith(target);
  expect(offer).toHaveBeenCalledTimes(source === "original Turn reference" ? 0 : 1);
});
test("approval uses the reviewed original revision and prepared operation digest, never the disclosure digest", async () => {
  const ref = { scope: "scope", sessionId: "session", turnId: "turn" };
  const interactionRef = { turnRef: { sessionRef: { scope: ref.scope, sessionId: ref.sessionId }, turnId: ref.turnId }, interactionId: "decision" };
  const prepared = `sha256:${"b".repeat(64)}`, disclosure = `sha256:${"c".repeat(64)}`;
  const observed = { interaction: { interactionRef, revision: "7", preparedCallRef: prepared,
    preparedCallViewRef: disclosure, state: "PENDING" } };
  const offer = vi.fn().mockResolvedValue({ disposition: "ACCEPTANCE_UNCONFIRMED", scope: ref.scope,
    commandKey: "unused", declaration: {}, unconfirmedReason: "TRANSPORT", projectionFailure: "" });
  const client = { workspaceReadiness: async () => ({ state: "UNKNOWN", preparationFailure: [] }), snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }),
    turn: async () => ({ declaration: { readCut, turn: { outputs: { count: "0", collectionRef: "outputs-1" }, progress: { state: "WAITING", interactionRefs: [interactionRef] } } } }),
    interaction: async () => ({ declaration: observed }),
    outputs: async () => ({ declaration: { apiVersion: "1", readCut, collectionRef: "outputs-1", items: [] } }),
    preparedView: vi.fn().mockResolvedValue({ declaration: { interactionRef, interactionRevision: "7", preparedCallRef: prepared } }), offer,
  } as unknown as LongoSessionClient;
  const store = new SessionControlStore(client, authority, "parent", storage(), () => {});
  await store.select(ref); await store.review(store.getSnapshot().interactions[0]!);
  await store.approve(store.getSnapshot().reviews[0]!);
  expect(offer.mock.calls[0]![0]).toMatchObject({ method: "interaction/respond", params: {
    ...ref, interactionId: "decision", request: { expectedRevision: "7", decision: { kind: "APPROVE", preparedCallRef: prepared } },
  } });
  expect(JSON.stringify(offer.mock.calls[0])).not.toContain(disclosure);
});


test("OPEN is not READY; only an explicit original retry can reoffer an unresolved submission", async () => {
  const original = { method: "session/submit", params: { scope: "scope", sessionId: "session", commandKey: "retained-not-ready",
    intentVersion: "cfa.command-intent/1", retryOriginal: false, request: { input: { content: [{ type: "text", text: "retained input" }] } } } };
  const retained = storage(); retained.setItem("compileflow.original-session-intents.v1.parent", JSON.stringify([original]));
  const offer = vi.fn(); const client = { offer, workspaceReadiness: async () => ({ state: "UNKNOWN", preparationFailure: [] }), snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }) } as unknown as LongoSessionClient;
  const store = new SessionControlStore(client, authority, "parent", retained, () => {});
  await store.select({ scope: "scope", sessionId: "session" }); await store.submit("new input");
  expect(offer).not.toHaveBeenCalled();
  await store.retry(store.getSnapshot().commands[0]!.original);
  expect(offer).toHaveBeenCalledExactlyOnceWith(original, true); expect(store.getSnapshot().submissionReadiness).toBe("UNKNOWN");
  expect(store.getSnapshot().commands.map(card => card.original)).toEqual([original]);
  expect(store.getSnapshot().commands[0]!.accepted).toBeUndefined();
});


test("only current typed READY opens new submit; retained originals are not automatically offered", async () => {
  const original = { method: "session/submit", params: { scope: "scope", sessionId: "session", commandKey: "old-key",
    intentVersion: "cfa.command-intent/1", retryOriginal: false, request: { input: { content: [{ type: "text", text: "old input" }] } } } };
  const retained = storage(); retained.setItem("compileflow.original-session-intents.v1.parent", JSON.stringify([original]));
  const readiness = vi.fn().mockResolvedValueOnce({ scope: "scope", sessionId: "session", state: "READY", preparationFailure: [] })
    .mockResolvedValueOnce({ scope: "scope", sessionId: "session", state: "UNKNOWN", preparationFailure: [] });
  const offer = vi.fn().mockResolvedValue({ disposition: "ACCEPTANCE_UNCONFIRMED", declaration: {}, unconfirmedReason: "TRANSPORT" });
  const client = { offer, workspaceReadiness: readiness, snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }) } as unknown as LongoSessionClient;
  const store = new SessionControlStore(client, authority, "parent", retained, () => {});
  await store.select({ scope: "scope", sessionId: "session" });
  expect(offer).not.toHaveBeenCalled();
  await store.submit("new authorized intent"); expect(offer).toHaveBeenCalledTimes(1);
  expect(offer.mock.calls[0]![0].params.commandKey).not.toBe("old-key");
  expect(offer.mock.calls[0]![0].params.request.input.content[0].text).toBe("new authorized intent");
  await store.submit("new authorized intent"); expect(offer).toHaveBeenCalledTimes(1);
  expect(store.getSnapshot().commands).toHaveLength(2);
  await store.refresh(); await store.submit("must not send after UNKNOWN"); expect(offer).toHaveBeenCalledTimes(1);
});


const failureTarget = { scope: "session-scope", sessionId: "original-session" };
test("queued workspace keeps the original session and blocks submission until a fresh READY", async () => {
  const readiness = vi.fn().mockResolvedValueOnce({ ...failureTarget, state: "WAITING_FOR_CAPACITY", preparationFailure: [] })
    .mockResolvedValueOnce({ ...failureTarget, state: "READY", preparationFailure: [] });
  const offer = vi.fn();
  const store = new SessionControlStore({ offer, workspaceReadiness: readiness,
    snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }),
  } as unknown as LongoSessionClient, authority, "parent", storage(), () => {});
  await store.select(failureTarget);
  expect(store.getSnapshot().diagnostic).toContain("queued until a slot becomes available");
  expect(store.getSnapshot().submissionReadiness).toBe("WAITING_FOR_CAPACITY");
  await store.submit("wait for the original workspace");
  expect(offer).not.toHaveBeenCalled();
  await store.refresh();
  expect(store.getSnapshot().submissionReadiness).toBe("READY");
  expect(store.getSnapshot().selection).toEqual(failureTarget);
  expect(store.getSnapshot().diagnostic).toBeUndefined();
  expect(offer).not.toHaveBeenCalled();
});

function preparationFailure(reasonCode: "VOLUME_SPACE_BUDGET_EXCEEDED" | "PREPARATION_FAILED"): SessionWorkspaceReadinessResult {
  return { ...failureTarget, state: "NOT_READY", preparationFailure: [{
    operationId: "11111111-1111-4111-8111-111111111111",
    attemptId: "22222222-2222-4222-8222-222222222222", reasonCode,
  }] };
}

test.each([
  ["VOLUME_SPACE_BUDGET_EXCEEDED", "available disk space is below the required reserve"],
  ["PREPARATION_FAILED", "Review the recorded preparation failure"],
] as const)("shows %s while preserving the original receipt and preventing submit", async (reason, explanation) => {
  const offer = vi.fn().mockImplementation(async original => accepted(original.params.commandKey));
  const readiness = vi.fn().mockResolvedValue(preparationFailure(reason));
  const store = new SessionControlStore({ offer, workspaceReadiness: readiness,
    snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }),
  } as unknown as LongoSessionClient, authority, "parent", storage(), () => {});
  await store.create();
  const card = store.getSnapshot().commands[0]!;
  await store.refresh();
  expect(store.getSnapshot().diagnostic).toContain(explanation);
  expect(store.getSnapshot().submissionReadiness).toBe("NOT_READY");
  expect(store.getSnapshot().selection).toEqual(failureTarget);
  expect(store.getSnapshot().commands[0]).toBe(card);
  await store.submit("must not send");
  expect(offer).toHaveBeenCalledTimes(1);
  expect(offer.mock.calls[0]![0].method).toBe("session/create");
  expect(readiness).toHaveBeenCalledTimes(1);
  expect(store.getSnapshot().commands).toEqual([card]);
});

test.each(["READY", "UNKNOWN", "NOT_READY"] as const)("a fresh %s with no failure clears the previous preparation diagnostic", async state => {
  const readiness = vi.fn().mockResolvedValueOnce(preparationFailure("PREPARATION_FAILED"))
    .mockResolvedValueOnce({ ...failureTarget, state, preparationFailure: [] });
  const offer = vi.fn();
  const store = new SessionControlStore({ offer, workspaceReadiness: readiness,
    snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }),
  } as unknown as LongoSessionClient, authority, "parent", storage(), () => {});
  await store.select(failureTarget);
  expect(store.getSnapshot().diagnostic).toContain("Workspace preparation failed");
  await store.refresh();
  expect(store.getSnapshot().diagnostic).toBeUndefined();
  expect(store.getSnapshot().submissionReadiness).toBe(state);
  expect(offer).not.toHaveBeenCalled();
});

test("pending readiness cannot retarget an observation and a new selection clears the earlier failure", async () => {
  let finish!: (value: SessionWorkspaceReadinessResult) => void;
  const pending = new Promise<SessionWorkspaceReadinessResult>(resolve => { finish = resolve; });
  const newTarget = { scope: "other-scope", sessionId: "other-session" };
  const readiness = vi.fn().mockReturnValueOnce(pending)
    .mockResolvedValueOnce({ ...newTarget, state: "READY", preparationFailure: [] });
  const navigate = vi.fn(); const offer = vi.fn();
  const store = new SessionControlStore({ offer, workspaceReadiness: readiness,
    snapshot: async () => ({ declaration: { lifecycle: "OPEN" } }),
  } as unknown as LongoSessionClient, authority, "parent", storage(), navigate);
  const first = store.select(failureTarget);
  await vi.waitFor(() => expect(readiness).toHaveBeenCalledTimes(1));
  const second = store.select(newTarget);
  expect(store.getSnapshot().selection).toEqual(newTarget);
  expect(navigate).toHaveBeenCalledTimes(2);
  finish(preparationFailure("PREPARATION_FAILED")); await first; await second;
  expect(store.getSnapshot().selection).toEqual(newTarget);
  expect(store.getSnapshot().submissionReadiness).toBe("READY");
  expect(store.getSnapshot().diagnostic).toBeUndefined();
  expect(readiness.mock.calls).toEqual([[failureTarget], [newTarget]]);
  expect(offer).not.toHaveBeenCalled();
});
