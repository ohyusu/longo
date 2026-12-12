import { readFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { sessionObject, sessionText } from "../src/session-protocol-validation.js";
import { describe, expect, test } from "bun:test";
import { validateSessionResult } from "../src/session-protocol-validation.js";
import { LongoSessionClient, requireSessionObservation } from "../src/session-client.js";
import type { LongoAppClient } from "../src/client.js";
import type { SessionCommandResult } from "../../protocol/generated/app-protocol.js";
const target = { scope: "scope-a", sessionId: "session-a", turnId: "turn-a" };
const params = { ...target, commandKey: "original-key", intentVersion: "cfa.command-intent/1", retryOriginal: false };
const receipt = {
  commandRef: { scope: target.scope, commandId: "command-a" }, kind: "CANCEL_TURN",
  intentFingerprint: { version: "cfa.command-intent/1", digest: `sha256:${"a".repeat(64)}` }, admittedRevision: "1",
  acceptedAt: "2026-10-31T00:00:00Z", effectiveProfile: { value: {}, digest: `sha256:${"b".repeat(64)}` },
  result: { type: "TURN_TARGETED", turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId } },
};
const result = { disposition: "ACCEPTED", scope: target.scope, commandKey: params.commandKey,
  declaration: { apiVersion: "1", reply: "accepted", receipt }, unconfirmedReason: "", projectionFailure: "" } satisfies SessionCommandResult;
const cut = { scope: target.scope, revision: "10", viewRef: "view-a", observedAt: "2026-10-31T00:00:00Z" };

describe("original Session consumer", () => {
  test("preserves exact received receipt and rejects another target, kind or caller key", () => {
    expect(validateSessionResult("turn/cancel", params, result)).toBe(result);
    for (const changed of [
      { ...result, commandKey: "other-key" },
      { ...result, declaration: { ...result.declaration, receipt: { ...receipt, kind: "SUBMIT" } } },
      { ...result, declaration: { ...result.declaration, receipt: { ...receipt, result: { ...receipt.result,
        turnRef: { ...receipt.result.turnRef, turnId: "other-turn" } } } } },
      { ...result, declaration: { ...result.declaration, receipt: { ...receipt, result: { ...receipt.result,
        turnRef: { ...receipt.result.turnRef, sessionRef: { scope: "other-scope", sessionId: target.sessionId } } } } } },
    ]) expect(() => validateSessionResult("turn/cancel", params, changed)).toThrow();
  });
  test("unconfirmed and read errors cannot be transformed into rejection or completion", () => {
    const error = { apiVersion: "1", reply: "error", error: { code: "FORBIDDEN", phase: "AUTHORIZE", admissionKnowledge: "UNDISCLOSED", recovery: [] } };
    const hidden = { ...result, disposition: "ACCEPTANCE_UNCONFIRMED", declaration: error, unconfirmedReason: "AUTHORITY_UNDISCLOSED" };
    expect(validateSessionResult("turn/cancel", params, hidden)).toBe(hidden);
    expect(() => validateSessionResult("turn/cancel", params, { ...hidden, disposition: "REJECTED", unconfirmedReason: "" })).toThrow();
    const read = { declaration: error }; expect(validateSessionResult("turn/read", target, read)).toBe(read);
    expect(() => requireSessionObservation(read)).toThrow("FORBIDDEN");
  });
  test("observations and fixed output pages retain original scope, target and read cut", () => {
    const originalTurn = { apiVersion: "1", readCut: cut, turn: { turnRef: receipt.result.turnRef, revision: "10",
      progress: { state: "RUNNING" }, outputs: { collectionRef: "outputs-a" } } };
    expect(validateSessionResult("turn/read", target, { declaration: originalTurn })).toEqual({ declaration: originalTurn });
    expect(() => validateSessionResult("turn/read", { ...target, scope: "other-scope" }, { declaration: originalTurn })).toThrow();
    const page = { apiVersion: "1", readCut: cut, collectionRef: "outputs-a", items: [] };
    const request = { originalTurn, previousPage: {}, maxItems: 100, maxBytes: 1024 };
    expect(validateSessionResult("turn/outputs", request, { declaration: page })).toEqual({ declaration: page });
    expect(() => validateSessionResult("turn/outputs", request, { declaration: { ...page, readCut: { ...cut, revision: "11" } } })).toThrow();
  });
  test("facade uses only the selected original method and exact key/body during explicit retry", async () => {
    const seen: unknown[] = [];
    const connection = { request: async (...args: unknown[]) => { seen.push(args); return result; } } as unknown as LongoAppClient;
    const client = new LongoSessionClient(connection);
    const original = { method: "turn/cancel", params } as const;
    await client.offer(original); await client.offer(original, true);
    expect(seen).toEqual([["turn/cancel", params], ["turn/cancel", { ...params, retryOriginal: true }]]);
    expect(original.params.retryOriginal).toBe(false);
  });
});


test("workspace public materials bind every ancestor, revision and both distinct digests", () => {
  for (const name of ["workspace-mutation.json", "workspace-command.json"]) {
    const bytes = readFileSync(new URL(`../../../../longo-protocol/src/test/resources/approval-material/${name}`, import.meta.url));
    const view = sessionObject(JSON.parse(bytes.toString("utf8")));
    const ref = sessionObject(view.interactionRef); const turn = sessionObject(ref.turnRef); const session = sessionObject(turn.sessionRef);
    const params = { scope: sessionText(session.scope), sessionId: sessionText(session.sessionId), turnId: sessionText(turn.turnId),
      interactionId: sessionText(ref.interactionId), expectedRevision: sessionText(view.interactionRevision),
      preparedCallRef: sessionText(view.preparedCallRef), preparedCallViewRef: `sha256:${createHash("sha256").update(bytes).digest("hex")}` };
    expect(validateSessionResult("interaction/preparedView", params, { declaration: view })).toEqual({ declaration: view });
    expect(params.preparedCallRef).not.toBe(params.preparedCallViewRef);
    // A digest-valid declaration still cannot use a retired or foreign schema.
    for (const schema of ["compileflow-agent.prepared-call-view/v2", "compileflow-agent.prepared-call-view/v1"]) {
      const replacedBytes = bytes.toString("utf8").replace("cfa.prepared-workspace-view/1", schema);
      const changed = sessionObject(JSON.parse(replacedBytes));
      const changedRef = "sha256:" + createHash("sha256").update(replacedBytes).digest("hex");
      expect(() => validateSessionResult("interaction/preparedView", {
        ...params, preparedCallViewRef: changedRef,
      }, { declaration: changed })).toThrow();
    }
    for (const changed of [{ ...params, scope: "another-scope" }, { ...params, expectedRevision: "900" },
      { ...params, preparedCallRef: params.preparedCallViewRef }, { ...params, preparedCallViewRef: params.preparedCallRef }]) {
      expect(() => validateSessionResult("interaction/preparedView", changed, { declaration: view })).toThrow();
    }
    expect(() => validateSessionResult("interaction/preparedView", params, { declaration: { ...view, toolBindingId: "replacement" } })).toThrow();
  }
});


test("typed workspace READY is bound to the whole Session and is not inferred from lifecycle", () => {
  const params = { scope: "scope", sessionId: "same-local-id" };
  expect(validateSessionResult("session/workspaceReadiness", params, { ...params, state: "READY", preparationFailure: [] })).toEqual({ ...params, state: "READY", preparationFailure: [] });
  expect(() => validateSessionResult("session/workspaceReadiness", params, { ...params, scope: "other-scope", state: "READY", preparationFailure: [] })).toThrow();
  expect(() => validateSessionResult("session/workspaceReadiness", params, { ...params, state: "OPEN", preparationFailure: [] })).toThrow();
});


test("workspace preparation failure is one settled original attempt, never a queue entry or retry grant", () => {
  const params = { scope: "scope", sessionId: "session" };
  const failure = { operationId: "11111111-1111-1111-1111-111111111111",
    attemptId: "22222222-2222-2222-2222-222222222222", reasonCode: "VOLUME_SPACE_BUDGET_EXCEEDED" };
  for (const reasonCode of ["VOLUME_SPACE_BUDGET_EXCEEDED", "PREPARATION_FAILED"]) {
    const result = { ...params, state: "NOT_READY", preparationFailure: [{ ...failure, reasonCode }] };
    expect(validateSessionResult("session/workspaceReadiness", params, result)).toBe(result);
  }
  for (const state of ["READY", "NOT_READY", "WAITING_FOR_CAPACITY", "UNKNOWN"]) {
    const value = { ...params, state, preparationFailure: [] };
    expect(validateSessionResult("session/workspaceReadiness", params, value)).toBe(value);
  }
  for (const changed of [
    { ...params, state: "NOT_READY" }, // A V1 three-field result is not a valid V2 response.
    { ...params, state: "NOT_READY", preparationFailure: null },
    { ...params, state: "NOT_READY", preparationFailure: [failure, failure] },
    ...["READY", "WAITING_FOR_CAPACITY", "UNKNOWN", "FAILED"].map(state => ({ ...params, state, preparationFailure: [failure] })),
    ...[{ operationId: "1-1-1-1-1" }, { attemptId: "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA" },
      { reasonCode: "arbitrary worker exception" }, { message: "secret exception" }]
      .map(delta => ({ ...params, state: "NOT_READY", preparationFailure: [{ ...failure, ...delta }] })),
    { ...params, scope: "other", state: "NOT_READY", preparationFailure: [failure] },
  ]) expect(() => validateSessionResult("session/workspaceReadiness", params, changed)).toThrow();
});

import { acceptedSessionLookup, readSessionOutputs } from "../src/session-client.js";

test("FOUND lookup adopts only a receipt associated with the original kind and target", () => {
  const original = { method: "turn/cancel", params } as const;
  const lookup = { scope: target.scope, status: "FOUND", commandView: { receipt } };
  expect(acceptedSessionLookup(original, lookup, result)).toEqual(result);
  expect(() => acceptedSessionLookup(original, { ...lookup, scope: "other-scope" }, result)).toThrow();
  expect(() => acceptedSessionLookup(original, { ...lookup, commandView: { receipt: { ...receipt, kind: "SUBMIT" } } }, result)).toThrow();
  expect(acceptedSessionLookup(original, { status: "ABSENT_AT_READ" }, result)).toBeUndefined();
});

test("output pagination reads the complete original cut and rejects gaps, duplicated identities and mixed cuts", async () => {
  const originalTurn = { apiVersion: "1", readCut: cut, turn: { outputs: { count: "2", collectionRef: "outputs-a" } } };
  const first = { outputId: "first", kind: "MESSAGE", contentRef: `sha256:${"a".repeat(64)}`, byteLength: "10", mediaType: "application/json" };
  const last = { ...first, outputId: "last" };
  const page = { apiVersion: "1", readCut: cut, collectionRef: "outputs-a", items: [first], nextPageRef: "next" };
  const calls: unknown[] = [];
  const client = { outputs: async (request: { previousPage: unknown }) => {
    calls.push(request); return { declaration: calls.length === 1 ? page : { ...page, items: [last], nextPageRef: undefined } };
  } } as unknown as LongoSessionClient;
  expect(await readSessionOutputs(client, originalTurn)).toEqual([first, last]);
  expect(calls[1]).toEqual({ originalTurn, previousPage: page, maxItems: 100, maxBytes: 262144 });
  for (const changed of [
    { ...page, nextPageRef: undefined },
    { ...page, items: [first, first], nextPageRef: undefined },
    { ...page, readCut: { ...cut, revision: "11" } },
  ]) await expect(readSessionOutputs({ outputs: async () => ({ declaration: changed }) } as unknown as LongoSessionClient, originalTurn)).rejects.toThrow();
});

test("superseded output observation settles its current page without dispatching the next page or returning a partial collection", async () => {
  const originalTurn = { apiVersion: "1", readCut: cut, turn: { outputs: { count: "2", collectionRef: "outputs-a" } } };
  const first = { outputId: "first", kind: "MESSAGE", contentRef: `sha256:${"a".repeat(64)}`, byteLength: "10", mediaType: "application/json" };
  const page = { apiVersion: "1", readCut: cut, collectionRef: "outputs-a", items: [first], nextPageRef: "next" };
  let current = true;
  let calls = 0;
  let settle!: (value: { declaration: typeof page }) => void;
  const client = { outputs: () => { calls++; return new Promise<typeof response>(resolve => { settle = resolve; }); } } as unknown as LongoSessionClient;
  const response = { declaration: page };
  const pending = readSessionOutputs(client, originalTurn, () => current);
  expect(calls).toBe(1);
  current = false;
  settle(response);
  await expect(pending).rejects.toThrow("Output observation superseded");
  await expect(readSessionOutputs(client, originalTurn, () => false)).rejects.toThrow("Output observation superseded");
  expect(calls).toBe(1);
});

test("public content is bound to kind, exact byte length and digest before display", () => {
  const declaration = { content: [{ text: "Final answer <script>unsafe()</script>", type: "text" }], schema: "compileflow-agent.message-payload/v1" };
  const bytes = Buffer.from(JSON.stringify(declaration));
  const request = { scope: "scope", sessionId: "session", kind: "MESSAGE", contentRef: `sha256:${createHash("sha256").update(bytes).digest("hex")}`,
    byteLength: String(bytes.length), maxBytes: 262144 };
  expect(validateSessionResult("session/content", request, { declaration })).toEqual({ declaration });
  for (const changed of [{ ...request, kind: "ARTIFACT" }, { ...request, contentRef: `sha256:${"e".repeat(64)}` },
    { ...request, byteLength: "1" }, { ...request, maxBytes: 1 }]) {
    expect(() => validateSessionResult("session/content", changed, { declaration })).toThrow();
  }
});

test("lookup is never original-intent acceptance without an earlier accepted reply", () => {
  expect(() => acceptedSessionLookup({ method: "turn/cancel", params }, { scope: target.scope, status: "FOUND", commandView: { receipt } },
    undefined as unknown as typeof result)).toThrow();
  const changed = { ...receipt, commandRef: { ...receipt.commandRef, commandId: "replacement" } };
  expect(() => acceptedSessionLookup({ method: "turn/cancel", params }, { scope: target.scope, status: "FOUND", commandView: { receipt: changed } }, result)).toThrow();
});
