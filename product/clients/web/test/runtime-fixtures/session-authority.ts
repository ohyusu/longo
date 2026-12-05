import { vi } from "vitest";
import type { LongoSessionClient, OriginalSessionCommand, SessionAuthorityInfo, SessionCommandResult, SessionDocument, TurnTargetParams } from "@ohyusu/longo-app-client/client";
import type { SessionIntentStorage } from "@/product/session/session-control-store";
export const sessionAuthority: SessionAuthorityInfo = { available: true, mode: "MANAGED", intentVersion: "cfa.command-intent/1", defaultCreateRequest: { releaseRef: `sha256:${"a".repeat(64)}` } };
export const turnTarget = { scope: "scope", sessionId: "session", turnId: "turn" };
export const readCut = { scope: "scope", revision: "1", viewRef: "view-1", observedAt: "2026-11-05T00:00:00Z" };
export function intentStorage(): SessionIntentStorage {
  const data = new Map<string, string>(); return { getItem: key => data.get(key) ?? null, setItem: (key, value) => { data.set(key, value); } };
}
export function submitOriginal(key = "original-key"): Extract<OriginalSessionCommand, { method: "session/submit" }> {
  return { method: "session/submit", params: { scope: "scope", sessionId: "session", commandKey: key, intentVersion: "cfa.command-intent/1", retryOriginal: false,
    request: { input: { content: [{ type: "text", text: key }] } } } };
}
export function admission(original: OriginalSessionCommand): SessionCommandResult {
  const scope = original.method === "session/create" ? original.params.parentScope : original.params.scope;
  const sessionRef = original.method === "session/create" ? { scope: "scope", sessionId: "session" } : { scope, sessionId: original.params.sessionId };
  const turnRef = { sessionRef, turnId: original.method === "session/submit" ? `turn-${original.params.commandKey}` : "turnId" in original.params ? original.params.turnId : "turn" };
  const kind = { "session/create": "CREATE_SESSION", "session/submit": "SUBMIT", "turn/cancel": "CANCEL_TURN", "turn/pause": "PAUSE_TURN", "turn/resume": "RESUME_TURN", "interaction/respond": "RESPOND" }[original.method];
  const result = original.method === "session/create" ? { type: "SESSION_CREATED", sessionRef }
    : original.method === "session/submit" ? { type: "TURN_ACCEPTED", turnRef }
      : original.method === "turn/cancel" ? { type: "TURN_TARGETED", turnRef }
        : original.method === "turn/pause" ? { type: "PAUSE_CAUSE_TARGETED", turnRef,
          causeRef: { turnRef, pauseCommandRef: { scope, commandId: `id-${original.params.commandKey}` } } }
          : original.method === "turn/resume" ? { type: "PAUSE_CAUSE_TARGETED", turnRef, causeRef: original.params.request.causeRef! }
            : { type: "INTERACTION_TARGETED", interactionRef: { turnRef, interactionId: original.params.interactionId } };
  return { disposition: "ACCEPTED", scope, commandKey: original.params.commandKey, unconfirmedReason: "", projectionFailure: "",
    declaration: { apiVersion: "1", reply: "accepted", receipt: { commandRef: { scope, commandId: `id-${original.params.commandKey}` },
      kind, intentFingerprint: { version: "cfa.command-intent/1", digest: `sha256:${"b".repeat(64)}` }, admittedRevision: "1", acceptedAt: readCut.observedAt,
      effectiveProfile: { value: {}, digest: `sha256:${"c".repeat(64)}` }, result } } };
}
export function found(original: OriginalSessionCommand) {
  const accepted = admission(original);
  return { declaration: { apiVersion: "1", scope: accepted.scope, status: "FOUND", readCut: { ...readCut, scope: accepted.scope },
    commandView: { receipt: accepted.declaration.receipt! } } };
}
export function turnObservation(target = turnTarget, state = "RUNNING", count = 0): SessionDocument {
  return { apiVersion: "1", readCut, turn: { turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId }, revision: "1",
    progress: state === "TERMINAL" ? { state, termination: { reason: "COMPLETED", at: readCut.observedAt } } : { state },
    outputs: { count: String(count), collectionRef: "outputs-1" }, verification: { state: "NOT_REQUESTED" }, delivery: { state: "NOT_REQUESTED" } } };
}
export function sessionClient(overrides: Record<string, unknown> = {}) {
  const methods = {
    offer: vi.fn(async (original: OriginalSessionCommand) => admission(original)),
    snapshot: vi.fn(async () => ({ declaration: { lifecycle: "OPEN" } })),
    workspaceReadiness: vi.fn(async () => ({ ...turnTarget, state: "READY", preparationFailure: [] })),
    turn: vi.fn(async (target: TurnTargetParams) => ({ declaration: turnObservation(target) })),
    creationReceipt: vi.fn(async (target: TurnTargetParams) => {
      const original = { method: "session/create", params: { parentScope: "parent", commandKey: "creation", intentVersion: "cfa.command-intent/1",
        request: {}, retryOriginal: false } } as const;
      const receipt = admission(original).declaration.receipt as Record<string, unknown>;
      return { declaration: { apiVersion: "1", scope: "parent", status: "FOUND", readCut: { ...readCut, scope: "parent" },
        commandView: { receipt: { ...receipt, result: { type: "SESSION_CREATED", sessionRef: { scope: target.scope, sessionId: target.sessionId } },
          effectiveProfile: { value: { capabilities: ["TURN_PAUSE"], execution: { actions: ["PAUSE_TURN", "RESUME_TURN"] },
            limits: { session: { maxSessionPauseCauses: "8" } } }, digest: `sha256:${"c".repeat(64)}` } } } } };
    }),
    pauseState: vi.fn(async (target: TurnTargetParams) => ({ declaration: { apiVersion: "1", readCut: { ...readCut, scope: target.scope },
      turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId },
      gate: "OPEN", activeCauses: [], systemBlocked: false,
      source: { kind: "SESSION_AUTHORITY", causeRevision: "0", observedAt: readCut.observedAt, stateRef: `sha256:${"d".repeat(64)}` } } })),
    modelProgress: vi.fn(async (target: TurnTargetParams) => ({ declaration: { apiVersion: "1",
      turnRef: { sessionRef: { scope: target.scope, sessionId: target.sessionId }, turnId: target.turnId } } })),
    outputs: vi.fn(async () => ({ declaration: { apiVersion: "1", readCut, collectionRef: "outputs-1", items: [] } })),
    command: vi.fn(async () => ({ declaration: { apiVersion: "1", scope: "scope", status: "ABSENT_AT_READ", readCut } })),
    creationCommand: vi.fn(async () => ({ declaration: { apiVersion: "1", scope: "parent", status: "ABSENT_AT_READ", readCut: { ...readCut, scope: "parent" } } })),
    ...overrides,
  };
  return { client: methods as unknown as LongoSessionClient, methods };
}
