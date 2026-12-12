import { encodeAppRequest } from "./jsonl.js";
import type { LongoAppClient } from "./client.js";
import type {
  AppProtocolMethodMap, AppResult, SessionAuthorityInfo, SessionCommandResult, SessionReadResult,
} from "../../protocol/generated/app-protocol.js";
import { validateSessionResult, sessionObject, sessionText, type SessionDocument } from "./session-protocol-validation.js";

export type SessionCommandMethod = "session/create" | "session/submit" | "turn/cancel" | "turn/pause" | "turn/resume" | "interaction/respond";
export type OriginalSessionCommand = {
  [M in SessionCommandMethod]: { readonly method: M; readonly params: AppProtocolMethodMap[M]["params"] }
}[SessionCommandMethod];
export type { SessionDocument } from "./session-protocol-validation.js";
export { sessionObject, sessionText, sessionOpaque } from "./session-protocol-validation.js";

/** All original command methods use a req_ UUID. No request is queued here. */
export function assertSessionOfferFits(original: OriginalSessionCommand, retryOriginal = false): void {
  encodeAppRequest("req_00000000-0000-4000-8000-000000000000", original.method, { ...original.params, retryOriginal });
}

/** The host remains the original S1 consumer. This facade shares one initialized connection and never opens a runner. */
export class LongoSessionClient {
  constructor(private readonly connection: LongoAppClient) {}
  authority(): Promise<SessionAuthorityInfo> { return this.connection.request("session/authority", {}); }
  creationScope(): Promise<SessionReadResult> { return this.connection.request("session/creationScope", {}); }
  creationCommand(params: AppProtocolMethodMap["session/creationCommand"]["params"]): Promise<SessionReadResult> {
    return this.connection.request("session/creationCommand", params);
  }
  command(params: AppProtocolMethodMap["session/command"]["params"]): Promise<SessionReadResult> { return this.connection.request("session/command", params); }
  /** Re-read this Session’s original creation receipt under current permission. */
  creationReceipt(params: AppProtocolMethodMap["session/creationReceipt"]["params"]): Promise<SessionReadResult> { return this.connection.request("session/creationReceipt", params); }
  workspaceReadiness(params: AppProtocolMethodMap["session/workspaceReadiness"]["params"]): Promise<AppResult<"session/workspaceReadiness">> { return this.connection.request("session/workspaceReadiness", params); }
  workspaceReview(params: AppProtocolMethodMap["session/workspaceReview"]["params"]): Promise<AppResult<"session/workspaceReview">> { return this.connection.request("session/workspaceReview", params); }
  deliveryPreview(params: AppProtocolMethodMap["session/deliveryPreview"]["params"]): Promise<AppResult<"session/deliveryPreview">> { return this.connection.request("session/deliveryPreview", params); }
  deliveryCommit(params: AppProtocolMethodMap["session/deliveryCommit"]["params"]): Promise<AppResult<"session/deliveryCommit">> { return this.connection.request("session/deliveryCommit", params); }
  /** Observe the retained operation. This never starts a replacement delivery. */
  deliveryReconcile(params: AppProtocolMethodMap["session/deliveryReconcile"]["params"]): Promise<AppResult<"session/deliveryReconcile">> { return this.connection.request("session/deliveryReconcile", params); }
  snapshot(params: AppProtocolMethodMap["session/snapshot"]["params"]): Promise<SessionReadResult> { return this.connection.request("session/snapshot", params); }
  turn(params: AppProtocolMethodMap["turn/read"]["params"]): Promise<SessionReadResult> { return this.connection.request("turn/read", params); }
  /** Authoritative gate observation. Command acceptance never substitutes for this read. */
  pauseState(params: AppProtocolMethodMap["turn/pauseState"]["params"]): Promise<SessionReadResult> { return this.connection.request("turn/pauseState", params); }
  /** Transient model text only; consult turn() and outputs() for authoritative task state and final output. */
  modelProgress(params: AppProtocolMethodMap["turn/modelProgress"]["params"]): Promise<SessionReadResult> { return this.connection.request("turn/modelProgress", params); }
  interaction(params: AppProtocolMethodMap["interaction/read"]["params"]): Promise<SessionReadResult> { return this.connection.request("interaction/read", params); }
  preparedView(params: AppProtocolMethodMap["interaction/preparedView"]["params"]): Promise<SessionReadResult> { return this.connection.request("interaction/preparedView", params); }
  content(params: AppProtocolMethodMap["session/content"]["params"]): Promise<SessionReadResult> { return this.connection.request("session/content", params); }
  outputs(params: AppProtocolMethodMap["turn/outputs"]["params"]): Promise<SessionReadResult> { return this.connection.request("turn/outputs", params); }

  /** The caller durably retains this exact method/params before offering it; this method invents no command key. */
  offer(original: OriginalSessionCommand, retryOriginal = false): Promise<SessionCommandResult> {
    // Closed discrimination retains the relation between each method and its exact generated parameter type.
    switch (original.method) {
      case "session/create": return this.connection.request(original.method, { ...original.params, retryOriginal });
      case "session/submit": return this.connection.request(original.method, { ...original.params, retryOriginal });
      case "turn/cancel": return this.connection.request(original.method, { ...original.params, retryOriginal });
      case "turn/pause": return this.connection.request(original.method, { ...original.params, retryOriginal });
      case "turn/resume": return this.connection.request(original.method, { ...original.params, retryOriginal });
      case "interaction/respond": return this.connection.request(original.method, { ...original.params, retryOriginal });
    }
  }
  close(): ReturnType<LongoAppClient["close"]> { return this.connection.close(); }
}

export type SessionPauseSupport = "UNKNOWN" | "SUPPORTED" | "UNSUPPORTED";
/** Capability display consumes the original effective profile; it never grants command permission. */
export function readSessionPauseSupport(target: AppProtocolMethodMap["session/creationReceipt"]["params"], result: SessionReadResult): SessionPauseSupport {
  validateSessionResult("session/creationReceipt", target, result);
  const lookup = requireSessionObservation(result);
  if (lookup.status !== "FOUND") return "UNKNOWN";
  const profile = sessionObject(sessionObject(sessionObject(sessionObject(lookup.commandView).receipt).effectiveProfile).value);
  const actions = sessionObject(profile.execution).actions as readonly string[];
  const capabilities = profile.capabilities as readonly string[];
  const allowance = sessionText(sessionObject(sessionObject(profile.limits).session).maxSessionPauseCauses);
  return capabilities.includes("TURN_PAUSE") && actions.includes("PAUSE_TURN") && actions.includes("RESUME_TURN") && BigInt(allowance) > 0n
    ? "SUPPORTED" : "UNSUPPORTED";
}

/** The original USER cause, including the complete Turn and its original pause command. */
export type SessionPauseCauseRef = Readonly<{
  turnRef: Readonly<{ sessionRef: Readonly<{ scope: string; sessionId: string }>; turnId: string }>;
  pauseCommandRef: Readonly<{ scope: string; commandId: string }>;
}>;
export type SessionPauseGate = "OPEN" | "PAUSE_REQUESTED" | "PAUSED" | "STOPPING" | "TERMINAL";
export type SessionPauseState = Readonly<{
  apiVersion: "1";
  readCut: Readonly<{ scope: string; revision: string; viewRef: string; observedAt: string }>;
  turnRef: SessionPauseCauseRef["turnRef"];
  gate: SessionPauseGate;
  activeCauses: readonly SessionPauseCauseRef[];
  systemBlocked: boolean;
  source: Readonly<{
    kind: "SESSION_AUTHORITY" | "LOCAL_RUN" | "CF_RUN"; causeRevision: string; observedAt: string; stateRef: string;
    executionRef?: Readonly<{ kind: "LOCAL"; executionId: string }> | Readonly<{ kind: "CF_DURABLE"; runId: string }>;
  }>;
}>;

/** Preserve the source fingerprint: source settlement need not advance the Session or cause revision. */
export function readSessionPauseState(target: AppProtocolMethodMap["turn/pauseState"]["params"], result: SessionReadResult): SessionPauseState {
  validateSessionResult("turn/pauseState", target, result);
  return requireSessionObservation(result) as unknown as SessionPauseState;
}

/** A bounded, replaceable observation of one model call; never a durable output or completion signal. */
export interface SessionModelProgressPreview {
  readonly observationId: string;
  /** Decimal sequence within this observation, not a durable cursor. */
  readonly throughSequence: string;
  readonly text: string;
  readonly truncated: boolean;
  /** The observation ended; this does not establish the Turn's outcome. */
  readonly observationClosed: boolean;
}

/** Re-read after reconnect. Absence clears the old preview; each returned text replaces the previous prefix. */
export function readSessionModelProgressPreview(
  target: AppProtocolMethodMap["turn/modelProgress"]["params"], result: SessionReadResult,
): SessionModelProgressPreview | undefined {
  validateSessionResult("turn/modelProgress", target, result);
  const declaration = requireSessionObservation(result);
  if (declaration.preview === undefined) return undefined;
  const preview = sessionObject(declaration.preview);
  return { observationId: sessionText(preview.observationId), throughSequence: sessionText(preview.throughSequence),
    text: sessionText(preview.text), truncated: preview.truncated === true, observationClosed: preview.observationClosed === true };
}

/** A read error remains a read error; it does not erase an earlier verified command receipt. */
export function requireSessionObservation(result: SessionReadResult): SessionDocument {
  if (result.declaration.reply === "error") {
    const error = sessionObject(result.declaration.error);
    throw new SessionObservationError(sessionText(error.code), result.declaration);
  }
  return result.declaration;
}
export class SessionObservationError extends Error {
  constructor(readonly code: string, readonly declaration: SessionDocument) {
    super(`Session observation unavailable: ${code}`); this.name = "SessionObservationError";
  }
}

export type SessionResponse<M extends SessionCommandMethod> = AppResult<M>;

/** A lookup can refresh an already accepted receipt; an unknown intent requires an explicit authority-validated retry. */
export function acceptedSessionLookup(original: OriginalSessionCommand, lookup: SessionDocument,
  priorAcceptance: SessionCommandResult): SessionCommandResult | undefined {
  if (lookup.status !== "FOUND") return undefined;
  // Lookup carries a caller key, not the actor-bound canonical intent. It cannot prove acceptance of an unknown body.
  validateSessionResult(original.method, original.params, priorAcceptance);
  if (priorAcceptance.disposition !== "ACCEPTED") throw new Error("An original accepted receipt is required");
  const scope = original.method === "session/create" ? original.params.parentScope : original.params.scope;
  if (lookup.scope !== scope) throw new Error("Original command lookup scope differs");
  const result: SessionCommandResult = { disposition: "ACCEPTED", scope, commandKey: original.params.commandKey,
    declaration: { apiVersion: "1", reply: "accepted", receipt: sessionObject(lookup.commandView).receipt! },
    unconfirmedReason: "", projectionFailure: "" };
  validateSessionResult(original.method, original.params, result);
  if (receiptIdentity(result.declaration.receipt) !== receiptIdentity(priorAcceptance.declaration.receipt))
    throw new Error("The original immutable command receipt changed");
  return { ...result, projectionFailure: priorAcceptance.projectionFailure };
}

/** Pages are pinned to the original Turn cut. An obsolete observer stops before dispatching another page, never returning a partial collection. */
export async function readSessionOutputs(client: LongoSessionClient, originalTurn: SessionDocument,
  current: () => boolean = () => true): Promise<readonly SessionDocument[]> {
  const outputs = sessionObject(sessionObject(originalTurn.turn).outputs);
  const count = sessionText(outputs.count);
  if (!/^(0|[1-9][0-9]*)$/u.test(count) || BigInt(count) > 4096n) throw new Error("Output collection exceeds the display bound");
  const items: SessionDocument[] = [];
  const ids = new Set<string>(); const cursors = new Set<string>();
  let previousPage: SessionDocument = {};
  for (let pageNumber = 0; pageNumber < 256; pageNumber++) {
    if (!current()) throw new Error("Output observation superseded");
    const request = { originalTurn, previousPage, maxItems: 100, maxBytes: 262144 };
    const response = await client.outputs(request);
    if (!current()) throw new Error("Output observation superseded");
    validateSessionResult("turn/outputs", request, response);
    const page = requireSessionObservation(response);
    for (const raw of page.items as readonly unknown[]) {
      const item = sessionObject(raw); const id = sessionText(item.outputId);
      if (ids.has(id)) throw new Error("Repeated output identity in the original collection");
      ids.add(id); items.push(item);
    }
    if (items.length > Number(count)) throw new Error("Output collection count differs from the original Turn");
    if (page.nextPageRef === undefined) {
      if (items.length !== Number(count)) throw new Error("Output collection is incomplete");
      return items;
    }
    const cursor = sessionText(page.nextPageRef);
    if (cursors.has(cursor)) throw new Error("Output page cursor did not advance");
    cursors.add(cursor); previousPage = page;
  }
  throw new Error("Output collection exceeds the page bound");
}

function receiptIdentity(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(receiptIdentity).join(",")}]`;
  if (value !== null && typeof value === "object") return `{${Object.entries(value).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)
    .map(([key, item]) => `${JSON.stringify(key)}:${receiptIdentity(item)}`).join(",")}}`;
  return JSON.stringify(value);
}
