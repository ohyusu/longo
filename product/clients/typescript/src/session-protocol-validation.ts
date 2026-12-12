import { exactTextSha256 } from "./crypto.js";
import type { AppProtocolMethod, SessionJsonValue } from "../../protocol/generated/app-protocol.js";
import { hasExactKeys, isRecord, isIsoInstant, compareIsoInstants, violation } from "./protocol-value-validation.js";

/** Original declarations stay intact; these checks establish transport and target association, not business success. */
export type SessionDocument = Readonly<Record<string, SessionJsonValue>>;
export type SessionMethod = Extract<AppProtocolMethod,
  "session/authority" | "session/creationScope" | "session/create" | "session/submit" |
  "session/creationCommand" | "session/creationReceipt" | "session/command" | "session/content" | "session/snapshot" | "session/workspaceReadiness" | "turn/read" | "turn/modelProgress" |
  "turn/cancel" | "turn/pause" | "turn/resume" | "turn/pauseState" | "turn/outputs" | "interaction/read" | "interaction/respond" | "interaction/preparedView">;

export function sessionObject(value: unknown): SessionDocument {
  if (!isRecord(value)) throw invalid();
  return value as SessionDocument;
}
export function sessionText(value: unknown): string {
  if (typeof value !== "string") throw invalid();
  return value;
}
export function sessionOpaque(value: unknown): string {
  const text = sessionText(value);
  if (!/^[A-Za-z0-9._~-]{1,256}$/u.test(text)) throw invalid();
  return text;
}
function invalid(): Error { return violation("client.session-result-invalid", "Original Session declaration failed association checks"); }
function exact(value: unknown, fields: readonly string[]): SessionDocument {
  const object = sessionObject(value);
  if (!hasExactKeys(object, fields)) throw invalid();
  return object;
}
function uint(value: unknown): string {
  const text = sessionText(value);
  if (!/^(0|[1-9][0-9]{0,18})$/u.test(text) || BigInt(text) > 9223372036854775807n) throw invalid();
  return text;
}
function digest(value: unknown): string {
  const text = sessionText(value);
  if (!/^sha256:[a-f0-9]{64}$/u.test(text)) throw invalid();
  return text;
}
function same(a: unknown, b: unknown): void { if (a !== b) throw invalid(); }
function sessionRef(value: unknown, p?: SessionDocument): void {
  const ref = exact(value, ["scope", "sessionId"]);
  sessionOpaque(ref.scope); sessionOpaque(ref.sessionId);
  if (p !== undefined) { same(ref.scope, p.scope); same(ref.sessionId, p.sessionId); }
}
function turnRef(value: unknown, p?: SessionDocument, requireTurn = true): void {
  const ref = exact(value, ["sessionRef", "turnId"]);
  sessionRef(ref.sessionRef, p); sessionOpaque(ref.turnId);
  if (p !== undefined && requireTurn) same(ref.turnId, p.turnId);
}
function pauseCauseRef(value: unknown, p: SessionDocument): SessionDocument {
  const cause = exact(value, ["turnRef", "pauseCommandRef"]);
  turnRef(cause.turnRef, p);
  const command = exact(cause.pauseCommandRef, ["scope", "commandId"]);
  same(command.scope, p.scope); sessionOpaque(command.commandId);
  return command;
}
function interactionRef(value: unknown, p: SessionDocument): void {
  const ref = exact(value, ["turnRef", "interactionId"]);
  turnRef(ref.turnRef, p); same(ref.interactionId, p.interactionId); sessionOpaque(ref.interactionId);
}
function cut(value: unknown, scope?: unknown): SessionDocument {
  const result = exact(value, ["scope", "revision", "viewRef", "observedAt"]);
  sessionOpaque(result.scope); uint(result.revision); sessionOpaque(result.viewRef); sessionText(result.observedAt);
  if (scope !== undefined) same(result.scope, scope);
  return result;
}
function error(value: SessionDocument): void {
  if (value.apiVersion !== "1" || value.reply !== "error") throw invalid();
  const e = sessionObject(value.error);
  sessionOpaque(e.code); sessionOpaque(e.phase);
  if (!["NOT_ACCEPTED_THIS_ATTEMPT", "NOT_ACCEPTED_AT_READ", "KEY_OCCUPIED_BY_OTHER_INTENT", "UNDISCLOSED", "UNDETERMINED", "COVERAGE_UNAVAILABLE"].includes(sessionText(e.admissionKnowledge))) throw invalid();
  if (!Array.isArray(e.recovery)) throw invalid();
}
function receipt(value: unknown, scope: unknown, method?: SessionMethod, params?: SessionDocument): void {
  const r = exact(value, ["commandRef", "kind", "intentFingerprint", "admittedRevision", "acceptedAt", "effectiveProfile", "result"]);
  const command = exact(r.commandRef, ["scope", "commandId"]);
  same(command.scope, scope); sessionOpaque(command.commandId);
  const fingerprint = exact(r.intentFingerprint, ["version", "digest"]);
  same(fingerprint.version, "cfa.command-intent/1"); digest(fingerprint.digest);
  uint(r.admittedRevision); sessionText(r.acceptedAt);
  const profile = exact(r.effectiveProfile, ["value", "digest"]); sessionObject(profile.value); digest(profile.digest);
  const result = sessionObject(r.result);
  if (method === undefined || params === undefined) return;
  switch (method) {
    case "session/create": same(r.kind, "CREATE_SESSION"); same(result.type, "SESSION_CREATED"); sessionRef(result.sessionRef); break;
    case "session/submit": same(r.kind, "SUBMIT"); same(result.type, "TURN_ACCEPTED"); turnRef(result.turnRef, params, false); break;
    case "turn/cancel": same(r.kind, "CANCEL_TURN"); same(result.type, "TURN_TARGETED"); turnRef(result.turnRef, params); break;
    case "turn/pause":
    case "turn/resume": {
      same(r.kind, method === "turn/pause" ? "PAUSE_TURN" : "RESUME_TURN");
      exact(result, ["type", "turnRef", "causeRef"]); same(result.type, "PAUSE_CAUSE_TARGETED"); turnRef(result.turnRef, params);
      const cause = pauseCauseRef(result.causeRef, params);
      if (method === "turn/pause") same(cause.commandId, command.commandId);
      else {
        const requested = pauseCauseRef(exact(params.request, ["causeRef"]).causeRef, params);
        same(cause.commandId, requested.commandId);
        if (cause.commandId === command.commandId) throw invalid();
      }
      break;
    }
    case "interaction/respond": same(r.kind, "RESPOND"); same(result.type, "INTERACTION_TARGETED"); interactionRef(result.interactionRef, params); break;
    default: throw invalid();
  }
}

export function validateSessionResult(method: SessionMethod, params: unknown, value: unknown): unknown {
  const p = sessionObject(params);
  const result = sessionObject(value);
  if (method === "session/workspaceReadiness") {
    exact(result, ["scope", "sessionId", "state", "preparationFailure"]); same(result.scope, p.scope); same(result.sessionId, p.sessionId);
    if (!["READY", "NOT_READY", "WAITING_FOR_CAPACITY", "UNKNOWN"].includes(sessionText(result.state))) throw invalid();
    if (!Array.isArray(result.preparationFailure) || result.preparationFailure.length > 1
      || result.preparationFailure.length !== 0 && result.state !== "NOT_READY") throw invalid();
    for (const entry of result.preparationFailure) {
      const failure = sessionObject(entry); exact(failure, ["operationId", "attemptId", "reasonCode"]);
      const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/u;
      if (!uuid.test(sessionText(failure.operationId)) || !uuid.test(sessionText(failure.attemptId))
        || !["VOLUME_SPACE_BUDGET_EXCEEDED", "PREPARATION_FAILED"].includes(sessionText(failure.reasonCode))) throw invalid();
    }
    return value;
  }
  if (method === "session/authority") {
    exact(result, ["available", "mode", "intentVersion", "defaultCreateRequest"]);
    const request = sessionObject(result.defaultCreateRequest);
    if (result.available === false) {
      if (result.mode !== "UNAVAILABLE" || result.intentVersion !== "" || Object.keys(request).length !== 0) throw invalid();
    } else if (result.available !== true || !["MANAGED", "EPHEMERAL_DEVELOPMENT"].includes(sessionText(result.mode))
      || result.intentVersion !== "cfa.command-intent/1") throw invalid();
    return value;
  }
  if (["session/create", "session/submit", "turn/cancel", "turn/pause", "turn/resume", "interaction/respond"].includes(method)) {
    exact(result, ["disposition", "scope", "commandKey", "declaration", "unconfirmedReason", "projectionFailure"]);
    const scope = method === "session/create" ? p.parentScope : p.scope;
    same(result.scope, scope); same(result.commandKey, p.commandKey);
    sessionText(result.projectionFailure);
    const d = sessionObject(result.declaration);
    switch (result.disposition) {
      case "ACCEPTED":
        same(result.unconfirmedReason, ""); exact(d, ["apiVersion", "reply", "receipt"]);
        same(d.apiVersion, "1"); same(d.reply, "accepted"); receipt(d.receipt, scope, method, p); break;
      case "REJECTED": {
        same(result.unconfirmedReason, ""); error(d);
        const knowledge = sessionObject(d.error).admissionKnowledge;
        if (knowledge !== "NOT_ACCEPTED_THIS_ATTEMPT" && knowledge !== "KEY_OCCUPIED_BY_OTHER_INTENT") throw invalid();
        break;
      }
      case "ACCEPTANCE_UNCONFIRMED":
        if (!["TRANSPORT", "INVALID_REPLY", "AUTHORITY_UNDISCLOSED", "AUTHORITY_UNDETERMINED", "CLIENT_CLOSED"].includes(sessionText(result.unconfirmedReason))) throw invalid();
        if (Object.keys(d).length !== 0) error(d); break;
      default: throw invalid();
    }
    return value;
  }
  exact(result, ["declaration"]);
  const d = sessionObject(result.declaration);
  if (d.reply === "error") { error(d); return value; }
  if (method === "session/content") {
    sessionOpaque(p.scope); sessionOpaque(p.sessionId); digest(p.contentRef); uint(p.byteLength);
    const schemas: Readonly<Record<string, string>> = { MESSAGE: "compileflow-agent.message-payload/v1", TOOL_RESULT: "compileflow-agent.tool-result-payload/v1",
      ARTIFACT: "compileflow-agent.output-artifact/v1" };
    const schema = schemas[sessionText(p.kind)];
    if (schema === undefined || d.schema !== schema) throw invalid();
    const canonical = canonicalPrepared(d);
    const bytes = new TextEncoder().encode(canonical).byteLength;
    if (String(bytes) !== p.byteLength || bytes > Number(p.maxBytes) || `sha256:${exactTextSha256(canonical)}` !== p.contentRef) throw invalid();
    if (p.kind === "MESSAGE" && !Array.isArray(d.content) || p.kind === "TOOL_RESULT" && !Array.isArray(d.parts)) throw invalid();
    if (p.kind === "ARTIFACT") { sessionText(d.artifactId); sessionText(d.mediaType); uint(d.byteLength); digest(d.contentDigest); sessionText(sessionObject(d.locator).uri); }
    const parts = p.kind === "MESSAGE" ? d.content : p.kind === "TOOL_RESULT" ? d.parts : [];
    for (const raw of parts as readonly unknown[]) {
      const part = sessionObject(raw);
      if (part.type === "text") sessionText(part.text);
      else if (part.type === "resource") sessionText(sessionObject(part.descriptor).mediaType);
      else throw invalid();
    }
    if (d.structuredJson !== undefined) sessionText(d.structuredJson);
    return value;
  }
  if (method === "interaction/preparedView") {
    interactionRef(d.interactionRef, p); same(d.interactionRevision, p.expectedRevision); uint(d.interactionRevision);
    same(d.preparedCallRef, p.preparedCallRef); digest(d.preparedCallRef);
    if (d.schema === "cfa.prepared-business-view/1" && d.kind === "BUSINESS_QUERYABLE_WRITE") businessPreparedView(d);
    else if (!(d.schema === "compileflow-agent.prepared-call-view/v1" && d.kind === "PG_REFUND_EXACT")
      && !(d.schema === "cfa.prepared-workspace-view/1" && (d.kind === "WORKSPACE_MUTATION" || d.kind === "WORKSPACE_COMMAND"))) throw invalid();
    if (`sha256:${exactTextSha256(canonicalPrepared(d))}` !== p.preparedCallViewRef) throw invalid();
    sessionText(d.callExpiresAt); sessionText(d.approvalDeadline);
    return value;
  }
  same(d.apiVersion, "1");
  switch (method) {
    case "session/creationScope": sessionOpaque(d.scope); cut(d.readCut, d.scope); break;
    case "session/creationReceipt": {
      sessionOpaque(d.scope); cut(d.readCut, d.scope);
      if (d.status === "FOUND") {
        const original = sessionObject(sessionObject(d.commandView).receipt); receipt(original, d.scope);
        const result = sessionObject(original.result);
        if (original.kind === "CREATE_SESSION") same(result.type, "SESSION_CREATED");
        else if (original.kind === "FORK_SESSION") same(result.type, "SESSION_FORKED");
        else throw invalid();
        sessionRef(result.sessionRef, p);
        const profile = sessionObject(sessionObject(original.effectiveProfile).value);
        const actions = sessionObject(profile.execution).actions;
        if (!Array.isArray(profile.capabilities) || !profile.capabilities.every(item => typeof item === "string")
          || !Array.isArray(actions) || !actions.every(item => typeof item === "string")) throw invalid();
        uint(sessionObject(sessionObject(profile.limits).session).maxSessionPauseCauses);
      } else if (d.status !== "ABSENT_AT_READ") throw invalid();
      break;
    }
    case "session/creationCommand":
    case "session/command": {
      const scope = method === "session/creationCommand" ? p.parentScope : p.scope;
      same(d.scope, scope); cut(d.readCut, scope);
      if (d.status === "FOUND") receipt(sessionObject(d.commandView).receipt, scope);
      else if (d.status !== "ABSENT_AT_READ") throw invalid();
      break;
    }
    case "session/snapshot":
      sessionRef(d.sessionRef, p); cut(d.readCut, p.scope);
      if (!["OPEN", "NEW_WORK_CLOSED", "SEALED"].includes(sessionText(d.lifecycle))) throw invalid();
      break;
    case "turn/modelProgress": {
      exact(d, d.preview === undefined ? ["apiVersion", "turnRef"] : ["apiVersion", "turnRef", "preview"]);
      turnRef(d.turnRef, p);
      if (d.preview !== undefined) {
        const preview = exact(d.preview, ["observationId", "throughSequence", "text", "truncated", "observationClosed"]);
        sessionOpaque(preview.observationId); uint(preview.throughSequence);
        if (sessionText(preview.text).length > 65_536
          || typeof preview.truncated !== "boolean" || typeof preview.observationClosed !== "boolean") throw invalid();
      }
      break;
    }
    case "turn/pauseState": {
      exact(d, ["apiVersion", "readCut", "turnRef", "gate", "activeCauses", "systemBlocked", "source"]);
      const readCut = cut(d.readCut, p.scope); turnRef(d.turnRef, p);
      if (!isIsoInstant(readCut.observedAt) || typeof d.systemBlocked !== "boolean"
        || !Array.isArray(d.activeCauses) || d.activeCauses.length > 1024
        || !["OPEN", "PAUSE_REQUESTED", "PAUSED", "STOPPING", "TERMINAL"].includes(sessionText(d.gate))) throw invalid();
      const causes = new Set<string>();
      for (const raw of d.activeCauses) {
        const id = sessionText(pauseCauseRef(raw, p).commandId);
        if (causes.has(id)) throw invalid(); causes.add(id);
      }
      if (d.gate === "OPEN" && (causes.size !== 0 || d.systemBlocked)
        || (d.gate === "PAUSED" || d.gate === "PAUSE_REQUESTED") && causes.size === 0 && !d.systemBlocked) throw invalid();
      const source = sessionObject(d.source);
      exact(source, source.executionRef === undefined ? ["kind", "causeRevision", "observedAt", "stateRef"]
        : ["kind", "causeRevision", "observedAt", "stateRef", "executionRef"]);
      uint(source.causeRevision); digest(source.stateRef);
      microInstant(source.observedAt);
      if (source.kind === "SESSION_AUTHORITY") {
        if (source.executionRef !== undefined) throw invalid();
      } else if (source.kind === "LOCAL_RUN") {
        const execution = exact(source.executionRef, ["kind", "executionId"]);
        same(execution.kind, "LOCAL"); sessionOpaque(execution.executionId);
      } else if (source.kind === "CF_RUN") {
        const execution = exact(source.executionRef, ["kind", "runId"]);
        same(execution.kind, "CF_DURABLE"); sessionOpaque(execution.runId);
      } else throw invalid();
      break;
    }
    case "turn/read": {
      const turn = sessionObject(d.turn); turnRef(turn.turnRef, p); cut(d.readCut, p.scope); uint(turn.revision);
      const progress = sessionObject(turn.progress);
      if (!["QUEUED", "RUNNING", "WAITING", "BLOCKED", "TERMINAL"].includes(sessionText(progress.state))) throw invalid();
      if (progress.state === "WAITING") {
        if (!Array.isArray(progress.interactionRefs) || progress.interactionRefs.length === 0) throw invalid();
        for (const value of progress.interactionRefs) {
          const ref = sessionObject(value); interactionRef(ref, { ...p, interactionId: sessionOpaque(ref.interactionId) });
        }
      }
      if (progress.state === "TERMINAL") { const termination = sessionObject(progress.termination); sessionOpaque(termination.reason); sessionText(termination.at); }
      break;
    }
    case "interaction/read": {
      const interaction = sessionObject(d.interaction); interactionRef(interaction.interactionRef, p); cut(d.readCut, p.scope);
      uint(interaction.revision); digest(interaction.preparedCallRef); digest(interaction.preparedCallViewRef); sessionText(interaction.deadline);
      if (!["PENDING", "APPROVED", "REJECTED", "EXPIRED", "SUPERSEDED"].includes(sessionText(interaction.state))) throw invalid();
      break;
    }
    case "turn/outputs": {
      const original = sessionObject(p.originalTurn); const turn = sessionObject(original.turn);
      const expected = cut(original.readCut); const actual = cut(d.readCut, expected.scope);
      same(actual.revision, expected.revision); same(actual.viewRef, expected.viewRef);
      same(d.collectionRef, sessionObject(turn.outputs).collectionRef);
      if (!Array.isArray(d.items) || d.items.length > Number(p.maxItems)) throw invalid();
      for (const raw of d.items) {
        const item = exact(raw, ["outputId", "kind", "contentRef", "byteLength", "mediaType"]);
        sessionText(item.outputId); digest(item.contentRef); uint(item.byteLength); sessionText(item.mediaType);
        if (!["MESSAGE", "TOOL_RESULT", "ARTIFACT"].includes(sessionText(item.kind))) throw invalid();
      }
      if (d.nextPageRef !== undefined) sessionText(d.nextPageRef);
      break;
    }
    default: throw invalid();
  }
  return value;
}

/** Business approval preserves the public original text; it never reconstructs the private prepared operation. */
function businessPreparedView(view: SessionDocument): void {
  exact(view, ["schema", "kind", "interactionRef", "interactionRevision", "preparedCallRef", "releaseRef", "toolBindingId",
    "implementationArtifactRef", "implementationEntrypoint", "implementationAbi", "target", "businessScope", "businessKey",
    "intentDigest", "finalInput", "effectKind", "recoveryKind", "callExpiresAt", "approvalDeadline"]);
  if (view.interactionRevision === "0") throw invalid();
  digest(view.releaseRef); digest(view.implementationArtifactRef); digest(view.intentDigest);
  sessionOpaque(view.toolBindingId); sessionOpaque(view.implementationAbi);
  const entrypoint = sessionText(view.implementationEntrypoint);
  if (entrypoint.length === 0 || entrypoint.length > 512 || /^[\u0000-\u0020]|[\u0000-\u0020]$/u.test(entrypoint)) throw invalid();
  const targetFields = ["authorityId", "tenantId", "applicationId", "accountId", "namespace", "kind", "resourceId"];
  const target = exact(view.target, targetFields); targetFields.forEach(key => sessionOpaque(target[key]));
  for (const key of ["businessScope", "businessKey"]) {
    const text = exactUnicode(view[key]);
    // Java String.isBlank semantics; preserve all original characters, including leading and trailing spaces.
    if (text.length === 0 || text.length > 256 || text.includes("\0")
      || /^[\u0009-\u000d\u001c-\u0020\u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]+$/u.test(text)) throw invalid();
  }
  if (new TextEncoder().encode(exactUnicode(view.finalInput)).byteLength > 32_768) throw invalid();
  same(view.effectKind, "WRITE"); same(view.recoveryKind, "QUERY_ORIGINAL_PERMANENT_RECEIPT");
  const expires = microInstant(view.callExpiresAt), deadline = microInstant(view.approvalDeadline);
  if (compareIsoInstants(deadline, expires) > 0) throw invalid();
}
function exactUnicode(value: unknown): string {
  const text = sessionText(value);
  for (const scalar of text) {
    const code = scalar.codePointAt(0)!;
    if (code >= 0xd800 && code <= 0xdfff) throw invalid();
  }
  return text;
}
function microInstant(value: unknown): string {
  // isIsoInstant bounds and validates the fractional digits. Digits beyond
  // microseconds may be present only if they are zero.
  if (!isIsoInstant(value) || /[1-9]/u.test(value.slice(26, -1))) throw invalid();
  return value;
}

/** Matches the original restricted JCS no-number/no-null public material domain. */
function canonicalPrepared(value: unknown, depth = 0): string {
  if (depth > 32) throw invalid();
  if (typeof value === "string" || typeof value === "boolean") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(item => canonicalPrepared(item, depth + 1)).join(",")}]`;
  if (!isRecord(value)) throw invalid();
  return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${canonicalPrepared(value[key], depth + 1)}`).join(",")}}`;
}
