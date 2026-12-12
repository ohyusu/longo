import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { waitFor } from "@testing-library/react";
import {
  AppRequestNotSent, DEFAULT_CLIENT_CAPABILITIES,
  type AppByteTransport, type InitializeResult, type ProductStateReadResult,
  type SessionSummary, type TransportExit,
} from "@ohyusu/longo-app-client/client";
import { createEmptyPromptDraft, promptDraftToProductState, type ComposerIntent, type PromptDraft } from "@ohyusu/longo-app-client/prompt";
import { createDefaultProductState, PRODUCT_PREPARED_ADMISSION_KEY, productSubmissionId } from "@/product/state/product-state";
import { retainedComposerAdmission } from "@/app/bootstrap/prepared-composer-admission";
import { recoverySessionId } from "@/app/bootstrap/recovery-session-identity";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";
import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";

const SESSION = "admission-session";
const WHEN = "2026-11-16T00:00:00Z";
type Runtime = Awaited<ReturnType<typeof createAppRuntime>>;
type Request = { id: string; method: string; params: Record<string, unknown> };
const wires: AdmissionWire[] = [];
beforeEach(() => { vi.stubEnv("DEV", false); window.sessionStorage.clear(); window.history.replaceState(null, "", "/"); });
afterEach(async () => {
  for (const wire of wires.splice(0)) { await wire.close(); await wire.readerExited; }
  vi.restoreAllMocks(); vi.unstubAllEnvs(); window.sessionStorage.clear(); window.history.replaceState(null, "", "/");
});

test("a Windows sandbox admission refusal shows localized guidance without exposing server details", async () => {
  const host = new AdmissionHost();
  const { runtime, wire } = await open(host);
  wire.nextStartError = { code: -32005, message: "private server diagnostic", data: { reasonCode: "protocol.invalid-state" } };
  const result = await bounded(submit(runtime, { type: "send", draft: prompt("Start a task") }, ""));
  expect(result.outcome).toBe("rejected");
  expect(host.executions).toBe(0);
  expect(runtime.notices.getSnapshot()).toContainEqual(expect.objectContaining({
    titleCopy: { key: "notification.operationRejected" },
    detailCopy: { key: "notification.windowsLocalSandboxUnavailable" },
    detail: "",
  }));
  expect(JSON.stringify(runtime.notices.getSnapshot())).not.toContain("private server diagnostic");
  const reopened = await open(host);
  const restored = await reopened.runtime.actions.loadProductState("");
  expect(restored.draft.parts).toEqual(prompt("Start a task").parts);
  expect(await bounded(submit(reopened.runtime, { type: "send", draft: restored.draft }, "")))
    .toMatchObject({ outcome: "accepted" });
  const starts = host.requests.filter((request) => request.method === "run/start");
  expect(starts).toHaveLength(2);
  expect(starts[1]!.params).toEqual(starts[0]!.params);
  expect(host.executions).toBe(1);
});

test("other invalid-state errors keep the original diagnostics and admission outcome", async () => {
  const host = new AdmissionHost();
  const { runtime, wire } = await open(host);
  wire.nextStartError = { code: -32002, message: "Other run state", data: { reasonCode: "protocol.invalid-state" } };
  const result = await bounded(submit(runtime, { type: "send", draft: prompt("Start a task") }, ""));
  expect(result.outcome).toBe("unconfirmed");
  expect(host.executions).toBe(0);
  expect(runtime.notices.getSnapshot()).toContainEqual(expect.objectContaining({
    detailCopy: { key: "notification.operationIncomplete" },
    detail: "Other run state",
  }));
});

for (const type of ["send", "recover"] as const) {
  test(`${type}: an accepted request with a lost reply reopens with identical wire parameters`, async () => {
    const host = new AdmissionHost();
    if (type === "recover") host.sessions.set(SESSION, session(SESSION, "RECOVERY", "original-title"));
    const first = await open(host, type === "recover" ? SESSION : "");
    const slot = first.runtime.projection.getSnapshot().selectedSessionId;
    const body: PromptDraft = { ...createEmptyPromptDraft(),
      parts: [{ type: "text", text: "Keep all details " + "x".repeat(20_000) },
        { type: "reference", reference: { id: "workspace-file", type: "file", label: "A.java", path: "src/A.java" } }],
      attachments: [{ id: `product-artifact:${"a".repeat(32)}`, kind: "report", label: "Report", mediaType: "text/plain", bytes: 3,
        artifactUri: `product-artifact://${"a".repeat(32)}`, preview: "abc" }], metadata: { user: "original" } };
    first.wire.dropNextAdmission = true;
    const result = await bounded(submit(first.runtime, { type, draft: body }, slot));
    expect(result.outcome, JSON.stringify(first.runtime.notices.getSnapshot())).toBe("unconfirmed");
    const original = host.requests.find((request) => request.method === "run/start")!;
    expect(host.executions).toBe(1);
    expect(host.requests.findIndex((request) => request.method === "product/state/update"))
      .toBeLessThan(host.requests.indexOf(original));
    expect(JSON.stringify(original.params.prompt)).toContain(`product-artifact://${"a".repeat(32)}`);
    expect(JSON.stringify(result.state.draft.metadata).length).toBeLessThan(1_024);
    host.sessions.set(SESSION, session(SESSION, "NORMAL", "changed after admission"));
    host.sessions.set("a-newer-task", session("a-newer-task", "NORMAL", "Another task"));
    const reopened = await open(host, slot || undefined);
    expect(reopened.runtime.projection.getSnapshot().selectedSessionId).toBe(slot);
    const restored = await reopened.runtime.actions.loadProductState(slot);
    const retry = await bounded(submit(reopened.runtime, { type: "send", draft: restored.draft }, slot, "a-new-default"));
    expect(retry.outcome).toBe("accepted");
    const starts = host.requests.filter((request) => request.method === "run/start");
    expect(starts).toHaveLength(2);
    expect(starts[1]!.params).toEqual(original.params);
    expect(host.executions).toBe(1);
    expect(retry.state.sessionId).toBe(slot);
  });
}

for (const navigation of ["stay", "new-task", "other-task", "back-to-target"] as const) {
  test(`an existing Session replay restores its visible transcript only while its view is owned (${navigation})`, async () => {
    const host = new AdmissionHost();
    const text = "Restore the original accepted user message";
    const first = await open(host);
    first.wire.dropNextAdmission = true;
    expect((await bounded(submit(first.runtime, { type: "send", draft: prompt(text) }, ""))).outcome).toBe("unconfirmed");
    host.transcriptText = text;
    host.sessions.set("another-session", session("another-session", "NORMAL", "Other task"));
    const reopened = await open(host);
    reopened.runtime.actions.newSession();
    expect(reopened.runtime.projection.getSnapshot().selectedSessionId).toBe("");
    const retained = await reopened.runtime.actions.loadProductState("");
    reopened.wire.holdNextAdmission = true;
    const pending = bounded(submit(reopened.runtime, { type: "send", draft: retained.draft }, ""));
    await waitFor(() => expect(reopened.wire.heldAdmission).toBeDefined());
    if (navigation === "new-task") reopened.runtime.actions.newSession();
    if (navigation === "other-task" || navigation === "back-to-target") {
      expect(await reopened.runtime.actions.selectSession("another-session")).toBe(true);
    }
    if (navigation === "back-to-target") expect(await reopened.runtime.actions.selectSession(SESSION)).toBe(true);
    const openedCount = () => host.requests.filter((request) => request.method === "session/open" && request.params.sessionId === SESSION).length;
    const beforeReceipt = openedCount();
    const previousUrl = window.location.href;
    reopened.wire.releaseAdmission();
    expect((await pending).outcome).toBe("accepted");
    if (navigation === "stay" || navigation === "back-to-target") {
      await waitFor(() => {
        expect(reopened.runtime.projection.getSnapshot().selectedSessionId).toBe(SESSION);
        expect(openedCount()).toBe(beforeReceipt + 1);
        expect(reopened.runtime.projection.getSnapshot().committedRows)
          .toContainEqual(expect.objectContaining({ kind: "user-prompt", text }));
        expect(new URL(window.location.href).searchParams.get("session")).toBe(SESSION);
      });
    } else {
      expect(reopened.runtime.projection.getSnapshot().selectedSessionId).toBe(navigation === "new-task" ? "" : "another-session");
      expect(openedCount()).toBe(beforeReceipt);
      expect(window.location.href).toBe(previousUrl);
    }
    const starts = host.requests.filter((request) => request.method === "run/start");
    expect(starts).toHaveLength(2);
    expect(starts[1]!.params).toEqual(starts[0]!.params);
    expect(host.executions).toBe(1);
  });
}

for (const type of ["steer", "queue"] as const) {
  test(`${type}: retry preserves original placement and Run after another Run becomes active`, async () => {
    const host = new AdmissionHost();
    const first = await open(host);
    expect((await submit(first.runtime, { type: "send", draft: prompt("Start") }, "")).outcome).toBe("accepted");
    await waitFor(() => expect(first.runtime.projection.getSnapshot().phase).toBe("running"));
    const originalRun = host.activeRunId;
    first.wire.dropNextAdmission = true;
    const unknown = await bounded(submit(first.runtime, { type, draft: prompt("Retain this exact guidance") }, SESSION));
    expect(unknown.outcome).toBe("unconfirmed");
    const method = type === "steer" ? "run/steer" : "run/followUp";
    const original = host.requests.find((request) => request.method === method)!;
    const reopened = await open(host, SESSION);
    reopened.runtime.actions.newSession();
    expect((await submit(reopened.runtime, { type: "send", draft: prompt("Another actual Run") }, "", "", "another-session")).outcome)
      .toBe("accepted");
    await waitFor(() => expect(reopened.runtime.projection.getSnapshot().phase).toBe("running"));
    expect(host.activeRunId).not.toBe(originalRun);
    const restored = await reopened.runtime.actions.loadProductState(SESSION);
    const retried = await bounded(submit(reopened.runtime,
      { type: type === "steer" ? "queue" : "steer", draft: restored.draft }, SESSION));
    // The old Run is no longer active. Its original receipt remains retained;
    // this must not enqueue a new control against another Run.
    expect(retried.outcome).toBe("unconfirmed");
    const controls = host.requests.filter((request) => ["run/steer", "run/followUp"].includes(request.method));
    expect(controls).toHaveLength(2);
    expect(controls[1]!.method).toBe(method);
    expect(controls[1]!.params).toEqual(original.params);
    expect(controls[1]!.params.runId).toBe(originalRun);
    expect(host.controls.size).toBe(1);
  });
}

test("a fork returns its exact target from a later directory page without taking navigation", async () => {
  const host = new AdmissionHost();
  host.sessions.set(SESSION, session(SESSION, "NORMAL"));
  const { runtime } = await open(host, SESSION);
  expect(runtime.actions.sessionHistoricalFork).toBe(false);
  const target = await runtime.actions.forkSession!(SESSION);
  const fork = host.requests.filter(request => request.method === "session/fork");
  expect(fork).toHaveLength(1);
  expect(target).toBe(fork[0]!.params.targetSessionId);
  expect(runtime.projection.getSnapshot().selectedSessionId).toBe(SESSION);
});

test.each(["RECOVERY", "RECOVERY_REQUIRED"] as const)("sending to an older task preserves its %s continuation after a directory refresh", async (continuation) => {
  const host = new AdmissionHost();
  host.sessions.set("a-newer-task", session("a-newer-task", "NORMAL"));
  host.sessions.set(SESSION, session(SESSION, continuation));
  const { runtime } = await open(host, SESSION);
  expect(await runtime.actions.renameSession!("a-newer-task", "Renamed")).toBe(true);
  const result = await bounded(submit(runtime, { type: "send", draft: prompt("Continue the selected task") }, SESSION));
  const starts = host.requests.filter(request => request.method === "run/start");
  if (continuation === "RECOVERY_REQUIRED") {
    expect(result.outcome).toBe("not-sent");
    expect(starts).toHaveLength(0);
  } else {
    expect(starts.map(request => request.params.intent)).toEqual(["RECOVERY"]);
    expect(result.outcome).toBe("accepted");
  }
});

test("reconcile retains its concrete recovery request before mutation and replays it after the target was consumed", async () => {
  const host = new AdmissionHost();
  host.sessions.set("a-newer-task", session("a-newer-task", "NORMAL"));
  host.sessions.set(SESSION, session(SESSION, "RECOVERY_REQUIRED", "source objective"));
  const first = await open(host, SESSION);
  first.runtime.projection.applyAuthoritative((current) => ({ ...current, phase: "unknown",
    committedRows: [...current.committedRows, { id: "recovery-source", kind: "recovery", sessionId: SESSION,
      runId: "", occurredAt: WHEN, title: "", summary: "", status: "available", prepareAvailable: true }] }));
  first.wire.dropNextAdmission = true;
  const unknown = await bounded(first.runtime.actions.reconcile("recovery-source", retention(first.runtime, SESSION, prompt("Do not repeat confirmed work"))));
  expect(unknown.outcome).toBe("unconfirmed");
  const start = host.requests.find((request) => request.method === "run/start")!;
  expect(start.params.sessionId).toBe(recoverySessionId(SESSION));
  expect(start.params.intent).toBe("RECOVERY");
  const saved = host.requests.findIndex((request) => request.method === "product/state/update");
  expect(saved).toBeLessThan(host.requests.findIndex((request) => request.method === "session/recover"));
  host.sessions.set(SESSION, session(SESSION, "NORMAL", "renamed source"));
  const reopened = await open(host, SESSION);
  const restored = await reopened.runtime.actions.loadProductState(SESSION);
  const retry = await bounded(reopened.runtime.actions.reconcile("a-row-no-longer-displayed", retention(reopened.runtime, SESSION, restored.draft)));
  expect(retry.outcome).toBe("accepted");
  expect(host.requests.filter((request) => request.method === "run/start").at(-1)!.params).toEqual(start.params);
  expect(host.requests.filter((request) => request.method === "session/recover")).toHaveLength(1);
  expect(host.executions).toBe(1);
});

test("interrupt retains the original Run, then the exact replacement before dispatch, and retries without another cancel", async () => {
  const host = new AdmissionHost();
  const first = await open(host);
  expect((await submit(first.runtime, { type: "send", draft: prompt("Initial request") }, "")).outcome).toBe("accepted");
  await waitFor(() => expect(first.runtime.projection.getSnapshot().phase).toBe("running"));
  host.sessions.set("a-newer-task", session("a-newer-task", "NORMAL"));
  first.wire.dropNextAdmission = true;
  const unknown = await bounded(submit(first.runtime, { type: "interrupt-and-send", draft: prompt("Use the corrected goal") }, SESSION));
  expect(unknown.outcome).toBe("unconfirmed");
  const cancellation = host.requests.findIndex((request) => request.method === "run/cancel");
  const starts = host.requests.filter((request) => request.method === "run/start");
  expect(starts).toHaveLength(2);
  const replacement = starts[1]!;
  const writes = host.requests.map((request, index) => ({ request, index }))
    .filter(({ request }) => request.method === "product/state/update" && request.params.sessionId === SESSION);
  expect(writes).toHaveLength(2);
  expect(writes[0]!.index).toBeLessThan(cancellation);
  expect(writes[1]!.index).toBeGreaterThan(cancellation);
  expect(writes[1]!.index).toBeLessThan(host.requests.indexOf(replacement));
  expect(retainedComposerAdmission(unknown.state.draft)?.method).toBe("run/start");
  const reopened = await open(host, SESSION);
  const restored = await reopened.runtime.actions.loadProductState(SESSION);
  expect((await bounded(submit(reopened.runtime, { type: "send", draft: restored.draft }, SESSION))).outcome).toBe("accepted");
  expect(host.requests.filter((request) => request.method === "run/start").at(-1)!.params).toEqual(replacement.params);
  expect(host.requests.filter((request) => request.method === "run/cancel")).toHaveLength(1);
  expect(host.executions).toBe(2);
});

for (const terminalProof of [true, false]) {
  test(`lost cancellation receipt resumes only with exact original Run terminal evidence (${terminalProof})`, async () => {
    const host = new AdmissionHost();
    const first = await open(host);
    expect((await submit(first.runtime, { type: "send", draft: prompt("Initial request") }, "")).outcome).toBe("accepted");
    await waitFor(() => expect(first.runtime.projection.getSnapshot().phase).toBe("running"));
    const originalRun = host.activeRunId;
    first.wire.dropNextCancellation = true;
    const unknown = await bounded(submit(first.runtime, { type: "interrupt-and-send", draft: prompt("Continue my original guidance") }, SESSION));
    expect(unknown.outcome).toBe("unconfirmed");
    expect(retainedComposerAdmission(unknown.state.draft)).toMatchObject({ method: "run/cancel", runId: originalRun });
    if (!terminalProof) host.terminals.clear();
    const reopened = await open(host, SESSION);
    const restored = await reopened.runtime.actions.loadProductState(SESSION);
    const retry = await bounded(submit(reopened.runtime, { type: "send", draft: restored.draft }, SESSION));
    expect(retry.outcome).toBe(terminalProof ? "accepted" : "unconfirmed");
    expect(host.executions).toBe(terminalProof ? 2 : 1);
    expect(host.requests.filter((request) => request.method === "session/run/evidence")).toHaveLength(1);
    if (terminalProof) expect(host.requests.filter((request) => request.method === "run/cancel")).toHaveLength(1);
  });
}

test("replacement admission cannot race past a mismatched second Product State acknowledgement", async () => {
  const host = new AdmissionHost();
  const first = await open(host);
  expect((await submit(first.runtime, { type: "send", draft: prompt("Initial request") }, "")).outcome).toBe("accepted");
  await waitFor(() => expect(first.runtime.projection.getSnapshot().phase).toBe("running"));
  first.wire.mismatchedReplacementReceipt = true;
  const result = await bounded(submit(first.runtime, { type: "interrupt-and-send", draft: prompt("Keep the replacement") }, SESSION));
  expect(result.outcome).toBe("unconfirmed");
  expect(host.requests.filter((request) => request.method === "run/cancel")).toHaveLength(1);
  expect(host.requests.filter((request) => request.method === "run/start")).toHaveLength(1);
  expect(retainedComposerAdmission(result.state.draft)?.method).toBe("run/start");
});

test("a proven not-sent request retains its exact identity for a later first dispatch", async () => {
  const host = new AdmissionHost();
  const opened = await open(host);
  opened.wire.rejectNextStartBeforeSend = true;
  const refused = await bounded(submit(opened.runtime, { type: "send", draft: prompt("One exact dispatch") }, ""));
  expect(refused.outcome).toBe("not-sent");
  expect(host.executions).toBe(0);
  host.sessions.set("another-session", session("another-session", "NORMAL"));
  const explicit = await open(host, "another-session");
  expect(explicit.runtime.projection.getSnapshot().selectedSessionId).toBe("another-session");
  const reopened = await open(host);
  expect(reopened.runtime.projection.getSnapshot().selectedSessionId).toBe("");
  expect(host.executions).toBe(0);
  const restored = await reopened.runtime.actions.loadProductState("");
  expect((await bounded(submit(reopened.runtime, { type: "recover", draft: restored.draft }, ""))).outcome).toBe("accepted");
  expect(host.requests.find((request) => request.method === "run/start")!.params).toEqual(opened.wire.notSentStart);
  expect(host.executions).toBe(1);
});

test("a retained unknown request remains unconfirmed when a later save acknowledgement is unusable", async () => {
  const host = new AdmissionHost();
  const first = await open(host);
  first.wire.dropNextAdmission = true;
  expect((await bounded(submit(first.runtime, { type: "send", draft: prompt("Preserve uncertainty") }, ""))).outcome).toBe("unconfirmed");
  const reopened = await open(host);
  reopened.runtime.actions.newSession();
  reopened.wire.mismatchedStateReceipt = true;
  const retained = await reopened.runtime.actions.loadProductState("");
  const retry = await bounded(submit(reopened.runtime, { type: "send", draft: retained.draft }, ""));
  expect(retry.outcome).toBe("unconfirmed");
  expect(host.executions).toBe(1);
  expect(host.requests.filter((request) => request.method === "run/start")).toHaveLength(1);
});

test("a confirmed revision with a different actual draft cannot authorize dispatch", async () => {
  const host = new AdmissionHost();
  const opened = await open(host);
  opened.wire.mismatchedStateReceipt = true;
  const result = await bounded(submit(opened.runtime, { type: "send", draft: prompt("Keep exact payload") }, ""));
  expect(result.outcome).toBe("not-sent");
  expect(host.requests.some((request) => request.method === "run/start")).toBe(false);
  expect(productSubmissionId(result.state.draft)).not.toBe("");
});

test("an explicit cancellation rejection remains rejected and does not start a replacement", async () => {
  const host = new AdmissionHost();
  const opened = await open(host);
  expect((await submit(opened.runtime, { type: "send", draft: prompt("Initial request") }, "")).outcome).toBe("accepted");
  await waitFor(() => expect(opened.runtime.projection.getSnapshot().phase).toBe("running"));
  opened.wire.rejectNextCancellation = true;
  const result = await bounded(submit(opened.runtime, { type: "interrupt-and-send", draft: prompt("Keep this guidance") }, SESSION));
  expect(result.outcome).toBe("rejected");
  expect(host.executions).toBe(1);
  expect(retainedComposerAdmission(result.state.draft)?.method).toBe("run/cancel");
});

test("reconcile contains malformed retained controls without dispatch or an unhandled rejection", async () => {
  const host = new AdmissionHost();
  const opened = await open(host);
  opened.wire.rejectNextStartBeforeSend = true;
  const retained = await bounded(submit(opened.runtime, { type: "send", draft: prompt("Keep my original request") }, ""));
  const malformed: PromptDraft = { ...retained.state.draft,
    metadata: { ...retained.state.draft.metadata, [PRODUCT_PREPARED_ADMISSION_KEY]: "{" } };
  const result = await bounded(opened.runtime.actions.reconcile("invalid-row", retention(opened.runtime, "", malformed)));
  expect(result.outcome).toBe("not-sent");
  expect(host.executions).toBe(0);
});

test("a direct action without retained-state capability cannot dispatch", async () => {
  const host = new AdmissionHost();
  const opened = await open(host, "", false);
  const result = await bounded(submit(opened.runtime, { type: "send", draft: prompt("No unretained write") }, ""));
  expect(result.outcome).toBe("not-sent");
  expect(host.requests.some((request) => request.method === "run/start" || request.method === "product/state/update")).toBe(false);
});

function prompt(text: string): PromptDraft { return { ...createEmptyPromptDraft(), parts: [{ type: "text", text }] }; }
function retention(runtime: Runtime, sessionId: string, draft: PromptDraft) {
  return { sourceState: { ...createDefaultProductState(sessionId), draft },
    retain: (state: ReturnType<typeof createDefaultProductState>, expected?: PromptDraft) => runtime.actions.saveProductState(state, expected) };
}
function submit(runtime: Runtime, intent: ComposerIntent, slot: string, modelProfileId = "", sessionId = SESSION) {
  return runtime.actions.submitComposerIntent(intent, { ...retention(runtime, slot, intent.draft), sessionId, modelProfileId });
}
async function open(host: AdmissionHost, initialSessionId?: string, productState = true) {
  window.sessionStorage.clear();
  const wire = new AdmissionWire(host, productState); wires.push(wire);
  vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
    onState?.({ status: "ready", epoch: "R".repeat(22), sequence: 0 }); return wire as unknown as AppWebSocketTransport;
  });
  const runtime = await bounded(createAppRuntime({ host: "browser", ...(initialSessionId === undefined ? {} : { initialSessionId }) }));
  return { runtime, wire };
}
function session(id: string, continuation: SessionSummary["continuation"], title = "Task", parent = ""): SessionSummary {
  return { sessionId: id, title, updatedAt: WHEN, messageCount: 2, provider: "fixture", model: "fixture",
    reasoningEffort: "", maxOutputTokens: 1_024, completion: continuation === "NORMAL" ? "COMPLETED" : "INCOMPLETE", continuation,
    forkedFromSessionId: parent, forkedFromVersion: parent ? 2 : 0, taskOutcome: "UNAVAILABLE", executionEnvironment: "LOCAL" };
}
class AdmissionHost {
  readonly requests: Request[] = [];
  readonly states = new Map<string, ProductStateReadResult>();
  readonly sessions = new Map<string, SessionSummary>();
  readonly starts = new Map<string, { readonly params: Record<string, unknown>; readonly runId: string }>();
  readonly controls = new Map<string, Record<string, unknown>>();
  readonly terminals = new Map<string, string>();
  transcriptText: string | undefined;
  executions = 0;
  activeRunId = "";
  activeSessionId = SESSION;
}
class AdmissionWire implements AppByteTransport {
  readonly readable = this.read();
  readonly readerExited: Promise<void>;
  private finish!: () => void;
  private closed = false;
  private sequence = 0;
  private readonly runSequences = new Map<string, number>();
  private frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;
  dropNextAdmission = false;
  holdNextAdmission = false;
  heldAdmission: { request: Request; result: Record<string, unknown> } | undefined;
  mismatchedStateReceipt = false;
  mismatchedReplacementReceipt = false;
  dropNextCancellation = false;
  rejectNextCancellation = false;
  nextStartError?: { code: number; message: string; data: { reasonCode: string } };
  rejectNextStartBeforeSend = false;
  notSentStart: Record<string, unknown> | undefined;
  constructor(private readonly host: AdmissionHost, private readonly productState: boolean) {
    this.readerExited = new Promise<void>((resolve) => { this.finish = resolve; });
  }
  async write(bytes: Uint8Array): Promise<void> {
    if (this.closed) throw new Error("Owned transport closed");
    const request = JSON.parse(new TextDecoder().decode(bytes)) as Request;
    if (request.method === "run/start" && this.rejectNextStartBeforeSend) {
      this.rejectNextStartBeforeSend = false; this.notSentStart = request.params;
      throw new AppRequestNotSent("Owned transport refused before writing any bytes");
    }
    this.host.requests.push(request);
    const p = request.params, id = p.sessionId as string;
    if (request.method === "runtime/attach") {
      this.send({ jsonrpc: "2.0", id: request.id, error: { code: -32001,
        message: "Fresh fixture Host is not initialized", data: { reasonCode: "protocol.not-initialized" } } });
    } else if (request.method === "initialize") {
      const result = initializationResult();
      this.reply(request, { ...result, capabilities: { ...result.capabilities, productState: this.productState,
        taskBrief: true, sessionRecovery: true, sessionLineage: true } });
      this.event("initialized", "", "", {});
    } else if (request.method === "session/list") {
      const catalog = [...this.host.sessions.values()].sort((a, b) => a.sessionId.localeCompare(b.sessionId));
      const offset = Number(p.cursor);
      const page = catalog.slice(offset, offset + Number(p.limit));
      const end = offset + page.length;
      this.reply(request, { sessions: page, totalSessions: catalog.length, nextCursor: end < catalog.length ? String(end) : "" });
    } else if (request.method === "session/rename") {
      const summary = this.host.sessions.get(id)!;
      this.host.sessions.set(id, { ...summary, title: String(p.title) });
      this.reply(request, { renamed: true, sessionId: id, title: p.title });
    } else if (request.method === "product/state/read") {
      const state = createDefaultProductState(id);
      this.reply(request, this.host.states.get(id) ?? { ...state, draft: promptDraftToProductState(state.draft) });
    } else if (request.method === "product/state/update") {
      const previous = this.host.states.get(id);
      if (Number(p.expectedRevision) !== (previous?.revision ?? 0)) {
        this.reply(request, { applied: false, state: previous }); return;
      }
      const state = { sessionId: id, revision: Number(p.expectedRevision) + 1, preferences: p.preferences, draft: p.draft } as ProductStateReadResult;
      this.host.states.set(id, state);
      const mismatch = this.mismatchedStateReceipt || this.mismatchedReplacementReceipt
        && id === SESSION && String((p.draft as { metadata: Record<string, string> }).metadata[PRODUCT_PREPARED_ADMISSION_KEY]).includes('"method":"run/start"');
      this.reply(request, { applied: true, state: mismatch
        ? { ...state, draft: promptDraftToProductState(createEmptyPromptDraft()) } : state });
    } else if (request.method === "session/open") {
      const original = [...this.host.starts.values()].find((entry) => entry.params.sessionId === id);
      const items = this.host.transcriptText === undefined || original === undefined ? [] : [{
        sequence: 1, runId: original.runId, messageId: original.params.inputId, role: "USER",
        content: this.host.transcriptText, contentTruncated: false, unsafeCharactersReplaced: false,
        promptReferences: [], promptAttachments: [], structuredInputTruncated: false, toolCalls: [],
        toolCallsTruncated: false, inResponseTo: "", toolName: "", toolOutcome: "", toolErrorCode: "", createdAt: WHEN,
      }];
      this.reply(request, { sessionId: id,
        transcript: { sessionId: id, found: items.length > 0, snapshotVersion: items.length,
          beforeSequence: items.length > 0 ? items.length + 1 : 0, items, hasMore: false, nextBeforeSequence: 0 },
        inputs: { sessionId: id, items: [] }, brief: brief(id),
        criterionEvidence: { sessionId: id, briefRevision: 0, runId: "", criteria: [] },
        evidence: { sessionId: id, found: items.length > 0, snapshotVersion: items.length,
          beforeVersion: items.length > 0 ? items.length + 1 : 0, items: [], hasMore: false, nextBeforeVersion: 0 } });
    } else if (request.method === "session/run/evidence") {
      const items = [...this.host.terminals].filter(([, sessionId]) => sessionId === id).map(([runId], index) => ({
        sessionVersion: index + 1, runId, occurredAt: WHEN, terminalType: "COMPLETED", data: completedEvidence(),
      }));
      this.reply(request, { sessionId: id, found: items.length > 0, snapshotVersion: items.length,
        beforeVersion: items.length > 0 ? items.length + 1 : 0, items, hasMore: false, nextBeforeVersion: 0 });
    } else if (request.method === "task/brief/read") this.reply(request, brief(id));
    else if (request.method === "session/input/list") this.reply(request, { sessionId: id, items: [] });
    else if (request.method === "session/recover" || request.method === "session/fork") {
      const target = p.targetSessionId as string, source = p.sourceSessionId as string;
      const summary = request.method === "session/recover" ? session(target, "RECOVERY", "Recovered task", source)
        : session(target, "NORMAL", "Forked task", source);
      this.host.sessions.set(target, summary);
      this.reply(request, { sourceSessionId: source, targetSessionId: target, sourceVersion: 2,
        provider: "fixture", model: "fixture", reasoningEffort: "", maxOutputTokens: 1_024, createdAt: WHEN });
    } else if (request.method === "run/start") {
      if (this.nextStartError !== undefined) {
        this.send({ jsonrpc: "2.0", id: request.id, error: this.nextStartError });
        delete this.nextStartError;
        return;
      }
      const key = JSON.stringify([id, p.inputId]);
      const previous = this.host.starts.get(key);
      if (previous !== undefined && JSON.stringify(previous.params) !== JSON.stringify(p)) {
        this.error(request, "protocol.task-input-id-reused"); return;
      }
      if (previous === undefined) {
        const runId = `wire-run-${++this.host.executions}`;
        this.host.starts.set(key, { params: p, runId }); this.host.activeRunId = runId; this.host.activeSessionId = id;
        const summary = this.host.sessions.get(id) ?? session(id, "NORMAL");
        this.host.sessions.set(id, { ...summary, continuation: "NORMAL", completion: "COMPLETED" });
      }
      const stored = this.host.starts.get(key)!;
      if (this.dropNextAdmission) { this.dropNextAdmission = false; await this.close(); return; }
      const result = { runId: stored.runId, inputId: p.inputId, outcome: previous === undefined ? "STARTED" : "ALREADY_COMMITTED" };
      if (this.holdNextAdmission && previous !== undefined) {
        this.holdNextAdmission = false; this.heldAdmission = { request, result }; return;
      }
      this.reply(request, result);
      if (previous === undefined) this.event("run/started", id, stored.runId, { messageId: p.inputId });
    } else if (request.method === "run/steer" || request.method === "run/followUp") {
      if (p.runId !== this.host.activeRunId) { this.error(request, "protocol.run-not-found"); return; }
      this.host.controls.set(p.inputId as string, p);
      if (this.dropNextAdmission) { this.dropNextAdmission = false; await this.close(); return; }
      this.reply(request, { accepted: true, reason: "Input was already accepted", inputId: p.inputId,
        placement: request.method === "run/steer" ? "STEERING" : "FOLLOW_UP" });
    } else if (request.method === "run/cancel") {
      if (this.rejectNextCancellation) {
        this.rejectNextCancellation = false; this.reply(request, { accepted: false, reason: "Cancellation denied" }); return;
      }
      if (p.runId !== this.host.activeRunId) { this.error(request, "protocol.run-not-found"); return; }
      this.host.terminals.set(p.runId as string, this.host.activeSessionId);
      this.host.activeRunId = "";
      if (this.dropNextCancellation) { this.dropNextCancellation = false; await this.close(); return; }
      this.reply(request, { accepted: true, reason: "Original Run settled" });
      this.event("run/completed", this.host.activeSessionId, p.runId as string, {});
    } else throw new Error(`Unexpected owned wire method: ${request.method}`);
  }
  releaseAdmission() {
    const held = this.heldAdmission;
    if (held === undefined) throw new Error("No original admission receipt is held");
    this.heldAdmission = undefined; this.reply(held.request, held.result);
  }
  event(type: string, sessionId: string, runId: string, data: Record<string, unknown>) {
    const sequence = (this.runSequences.get(runId) ?? 0) + 1;
    this.runSequences.set(runId, sequence);
    this.send({ jsonrpc: "2.0", method: "run/event", params: { schemaVersion: 1, eventId: `wire:${++this.sequence}`,
      sessionId, runId, turnId: "", toolCallId: "", sequence, occurredAt: WHEN, type, authoritative: true, data } });
  }
  private reply(request: Request, result: unknown) { this.send({ jsonrpc: "2.0", id: request.id, result }); }
  private error(request: Request, reasonCode: string) { this.send({ jsonrpc: "2.0", id: request.id,
    error: { code: -32602, message: reasonCode, data: { reasonCode } } }); }
  private send(value: unknown) { this.frames.push(Uint8Array.from(new TextEncoder().encode(JSON.stringify(value) + "\n"))); this.wake?.(); }
  async close(): Promise<TransportExit> { this.closed = true; this.wake?.(); return { code: 0, signal: null }; }
  private async *read() {
    try { while (true) { const frame = this.frames.shift();
      if (frame !== undefined) yield frame; else if (this.closed) return;
      else await new Promise<void>((resolve) => { this.wake = resolve; });
    } } finally { this.finish(); }
  }
}
function completedEvidence() {
  return { taskBriefRevision: 0, status: "ANSWERED", reasonCode: "task.answered", explanation: "Original Run settled", runtimeTermination: "COMPLETED",
    runtimeReasonCode: "", runtimeReason: "", eventProjectionComplete: true,
    usage: { inputTokens: "0", outputTokens: "0", cost: "0", inputTokensReported: false,
      outputTokensReported: false, costReported: false, complete: false },
    finalTextSha256: "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", finalTextCharacters: 0, finalTextChunks: 0,
    changeCount: 0, changeEvidenceTruncated: false,
    verification: { required: false, relation: "NONE", kind: "NONE", commandDigest: "", workspaceDigest: "",
      currentWorkspaceDigest: "b".repeat(64), scopeComplete: true, evidenceComplete: true, admitted: false, attempts: [] },
    execution: { workspaceAuthority: "WORKSPACE_WRITE", commandOccurrences: [], complete: true }, artifacts: [], approvalReceipts: [] };
}
function brief(sessionId: string) { return { sessionId, revision: 0, objective: "", successCriteria: [], constraints: [], updatedAt: "" }; }
async function bounded<T>(promise: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try { return await Promise.race([promise, new Promise<never>((_, reject) => {
    timer = setTimeout(() => reject(new Error("Owned admission wire exceeded 3 seconds")), 3_000);
  })]); } finally { if (timer !== undefined) clearTimeout(timer); }
}

function initializationResult(): InitializeResult {
  return {
    protocolVersion: "2", runtimeVersion: "input-fixture", lifecycle: "multi-task-process",
    retainedRunIds: [], negotiated: { ...DEFAULT_CLIENT_CAPABILITIES },
    capabilities: {
      ...DEFAULT_CLIENT_CAPABILITIES,
      planRuns: false, projectCatalog: false, sessionList: true,
      sessionRename: true, sessionArchive: false, sessionDelete: false,
      sessionLineage: false, sessionFork: true, sessionModelProfileFork: false,
      sessionHistoricalFork: false, sessionRecovery: false, deliveryRecovery: false,
      sessionTranscript: true, sessionInputs: true, sessionRunEvidence: true,
      productState: true, taskBrief: false, gitDelivery: false,
      workspaceChangeRevert: false, productArtifacts: false, workspaceReferences: false,
      workspaceFilePreview: false, agentSkills: false, providerStatus: false,
      managedWorktrees: false, interactiveTerminals: false,
      steer: true, followUp: true, parallelRuns: false,
      maxFrameBytes: 1_048_576, maxArtifactPageBytes: 65_536, maxDiffEntries: 256,
      maxProjectListEntries: 32, maxProjectSessionEntries: 12, maxSessionListEntries: 1,
      maxSessionLineageEntries: 512, maxSessionTranscriptItems: 512, maxSessionRunEvidenceItems: 128,
      maxProductArtifactBytes: 16_777_216, maxProductArtifactChunkBytes: 262_144,
      maxProductArtifactPageBytes: 65_536, maxProductArtifactContextBytes: 2_097_152,
      maxWorkspaceReferenceResults: 100, maxWorkspacePreviewBytes: 262_144,
      maxWorkspacePreviewLines: 1_000, maxGitDeliveryFiles: 256, maxSkillResults: 100,
      maxActiveSkills: 8, maxSkillContextBytes: 2_097_152, maxActiveRuns: 1,
      maxProcessRuns: 256, maxTerminalSessions: 4, maxTerminalReadCharacters: 65_536,
      maxTerminalWriteCharacters: 65_536, maxTerminalRetainedCharacters: 1_048_576,
    },
    productHost: {
      available: false, workspaceName: "", workspacePath: "", repository: false,
      repositoryRoot: "", branch: "", dirtyKnown: false, dirty: false,
      provider: "", model: "", reasoningEffort: "", defaultModelProfileId: "", modelProfiles: [],
    },
  };
}
