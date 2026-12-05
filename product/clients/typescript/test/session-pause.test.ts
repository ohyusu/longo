import { expect, test } from "bun:test";
import { LongoSessionClient, readSessionPauseSupport } from "../src/session-client.js";
import { validateSessionResult } from "../src/session-protocol-validation.js";
import type { LongoAppClient } from "../src/client.js";

const target = { scope: "scope", sessionId: "session", turnId: "turn" };
const turnRef = { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId };
const causeRef = { turnRef, pauseCommandRef: { scope: target.scope, commandId: "pause-command" } };
const params = { ...target, commandKey: "pause-key", intentVersion: "cfa.command-intent/1", retryOriginal: false, request: { reason: "Review progress" } };
const source = { kind: "CF_RUN", causeRevision: "2", observedAt: "2026-11-18T00:00:00.123456Z",
  stateRef: `sha256:${"a".repeat(64)}`, executionRef: { kind: "CF_DURABLE", runId: "run" } };
const pause = { apiVersion: "1", readCut: { scope: target.scope, revision: "4", viewRef: "view", observedAt: source.observedAt },
  turnRef, gate: "PAUSE_REQUESTED", activeCauses: [causeRef], systemBlocked: false, source };
const receipt = { commandRef: causeRef.pauseCommandRef, kind: "PAUSE_TURN",
  intentFingerprint: { version: "cfa.command-intent/1", digest: `sha256:${"b".repeat(64)}` }, admittedRevision: "4",
  acceptedAt: source.observedAt, effectiveProfile: { value: {}, digest: `sha256:${"c".repeat(64)}` },
  result: { type: "PAUSE_CAUSE_TARGETED", turnRef, causeRef } };
const accepted = { disposition: "ACCEPTED", scope: target.scope, commandKey: params.commandKey,
  declaration: { apiVersion: "1", reply: "accepted", receipt }, unconfirmedReason: "", projectionFailure: "" };

test("pause receipt binds the exact original cause; resume targets that cause using a different command", () => {
  expect(validateSessionResult("turn/pause", params, accepted)).toBe(accepted);
  const resumeParams = { ...params, request: { causeRef } };
  const resumed = { ...accepted, declaration: { ...accepted.declaration,
    receipt: { ...receipt, commandRef: { scope: target.scope, commandId: "resume-command" }, kind: "RESUME_TURN" } } };
  expect(validateSessionResult("turn/resume", resumeParams, resumed)).toBe(resumed);
  for (const changed of [
    { ...receipt, commandRef: { scope: target.scope, commandId: "another-pause" } },
    { ...receipt, result: { ...receipt.result, turnRef: { ...turnRef, turnId: "other-turn" } } },
    { ...receipt, result: { ...receipt.result, causeRef: { ...causeRef, pauseCommandRef: { scope: "other-scope", commandId: "pause-command" } } } },
  ]) expect(() => validateSessionResult("turn/pause", params,
    { ...accepted, declaration: { ...accepted.declaration, receipt: changed } })).toThrow();
  expect(() => validateSessionResult("turn/resume", { ...resumeParams,
    request: { causeRef: { ...causeRef, pauseCommandRef: { scope: target.scope, commandId: "other-cause" } } } }, resumed)).toThrow();
  expect(() => validateSessionResult("turn/resume", resumeParams,
    { ...resumed, declaration: { ...resumed.declaration, receipt: { ...receipt, kind: "RESUME_TURN" } } })).toThrow();
});

test("pause observation keeps source state changes even at the same session and cause revisions", () => {
  expect(validateSessionResult("turn/pauseState", target, { declaration: pause })).toEqual({ declaration: pause });
  const settled = { ...pause, gate: "PAUSED", source: { ...source, stateRef: `sha256:${"d".repeat(64)}` } };
  expect(validateSessionResult("turn/pauseState", target, { declaration: settled })).toEqual({ declaration: settled });
  for (const changed of [
    { ...pause, gate: "OPEN" }, { ...pause, gate: "PAUSED", activeCauses: [] },
    { ...pause, activeCauses: [causeRef, causeRef] },
    { ...pause, turnRef: { ...turnRef, turnId: "other-turn" } },
    { ...pause, activeCauses: [{ ...causeRef, turnRef: { ...turnRef, turnId: "other-turn" } }] },
    { ...pause, source: { ...source, kind: "SESSION_AUTHORITY" } },
    { ...pause, source: { ...source, executionRef: { kind: "LOCAL", executionId: "local" } } },
    { ...pause, source: { ...source, observedAt: "browser-now" } },
    { ...pause, source: { ...source, observedAt: "2026-11-18T00:00:00.123456789Z" } },
    { ...pause, source: { ...source, stateRef: "browser-synthesized" } },
    { ...pause, readCut: { ...pause.readCut, scope: "other-scope" } },
  ]) expect(() => validateSessionResult("turn/pauseState", target, { declaration: changed })).toThrow();
  for (const gate of ["STOPPING", "TERMINAL"]) {
    expect(validateSessionResult("turn/pauseState", target, { declaration: { ...pause, gate, activeCauses: [] } })).toBeDefined();
  }
});

test("facade reads pause state and retries only the original exact pause or resume command", async () => {
  const calls: unknown[] = [];
  const connection = { request: async (...args: unknown[]) => { calls.push(args); return accepted; } } as unknown as LongoAppClient;
  const client = new LongoSessionClient(connection);
  const original = { method: "turn/pause", params } as const;
  const resume = { method: "turn/resume", params: { ...params, request: { causeRef } } } as const;
  await client.offer(original); await client.offer(original, true); await client.offer(resume, true); await client.pauseState(target);
  expect(calls).toEqual([["turn/pause", params], ["turn/pause", { ...params, retryOriginal: true }],
    ["turn/resume", { ...resume.params, retryOriginal: true }], ["turn/pauseState", target]]);
  expect(original.params.retryOriginal).toBe(false);
});
test("pause capability comes from this Session's original creation receipt, never a parent offer", () => {
  const profile = { capabilities: ["TURN_PAUSE"], execution: { actions: ["PAUSE_TURN", "RESUME_TURN"] },
    limits: { session: { maxSessionPauseCauses: "8" } } };
  const created = { ...receipt, commandRef: { scope: "parent-scope", commandId: "create" }, kind: "CREATE_SESSION",
    result: { type: "SESSION_CREATED", sessionRef: turnRef.sessionRef }, effectiveProfile: { ...receipt.effectiveProfile, value: profile } };
  const lookup = { apiVersion: "1", scope: "parent-scope", status: "FOUND", readCut: { ...pause.readCut, scope: "parent-scope" },
    commandView: { receipt: created } };
  expect(readSessionPauseSupport(target, { declaration: lookup })).toBe("SUPPORTED");
  for (const value of [
    { ...profile, capabilities: [] }, { ...profile, execution: { actions: ["PAUSE_TURN"] } },
    { ...profile, limits: { session: { maxSessionPauseCauses: "0" } } },
  ]) expect(readSessionPauseSupport(target, { declaration: { ...lookup, commandView: {
    receipt: { ...created, effectiveProfile: { ...created.effectiveProfile, value } } } } })).toBe("UNSUPPORTED");
  expect(readSessionPauseSupport(target, { declaration: { apiVersion: "1", scope: "parent-scope",
    status: "ABSENT_AT_READ", readCut: lookup.readCut } })).toBe("UNKNOWN");
  for (const changed of [
    { ...created, kind: "SUBMIT" },
    { ...created, result: { ...created.result, sessionRef: { ...turnRef.sessionRef, sessionId: "other-session" } } },
    { ...created, result: { ...created.result, sessionRef: { ...turnRef.sessionRef, scope: "other-scope" } } },
  ]) expect(() => readSessionPauseSupport(target, { declaration: { ...lookup, commandView: { receipt: changed } } })).toThrow();
});
