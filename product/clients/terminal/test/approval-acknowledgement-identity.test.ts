import { expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { PassThrough } from "node:stream";
import { LongoAppClient } from "@ohyusu/longo-app-client";
import type { AppEvent, InitializeResult } from "@ohyusu/longo-app-client";
import { TerminalController } from "../src/controller.js";

test("an older approval acknowledgement does not submit a newer exact-call approval", async () => {
  const fixture = await readyFixture();
  try {
    const submitted = fixture.controller.respondApproval("APPROVED");
    const request = await fixture.approvalRequest;
    expect(request.params.approvalId).toBe("approval-first");
    await fixture.deliver(approvalEvent(3, "approval-second", "call-second"));
    fixture.respond(request.id, { accepted: true, reason: "accepted" });
    await submitted;
    expect(fixture.controller.getSnapshot().phase).toBe("running");
    expect(fixture.controller.getSnapshot().approval?.approvalId).toBe("approval-second");
    expect(fixture.controller.getSnapshot().approval?.submittedOutcome).toBeUndefined();
  } finally {
    await fixture.client.close();
  }
});

test("approval response followed by resolution in one byte chunk keeps Runtime settlement authoritative", async () => {
  const fixture = await readyFixture();
  try {
    const submitted = fixture.controller.respondApproval("APPROVED");
    const request = await fixture.approvalRequest;
    const resolved = appEvent(3, "approval/resolved", {
      approvalId: "approval-first", outcome: "APPROVED",
    }, true);
    const observed = fixture.waitForEvent(resolved.eventId);
    fixture.send([
      { jsonrpc: "2.0", id: request.id, result: { accepted: true, reason: "accepted" } },
      { jsonrpc: "2.0", method: "run/event", params: resolved },
    ]);
    await submitted;
    await observed;
    expect(fixture.controller.getSnapshot().phase).toBe("running");
    expect(fixture.controller.getSnapshot().approval).toBeUndefined();
  } finally {
    await fixture.client.close();
  }
});

test("an acknowledgement for the still-current approval marks only that pending call", async () => {
  const fixture = await readyFixture();
  try {
    const submitted = fixture.controller.respondApproval("DENIED");
    const request = await fixture.approvalRequest;
    expect(request.params.approvalId).toBe("approval-first");
    await fixture.controller.respondApproval("APPROVED");
    expect(fixture.approvals).toHaveLength(1);
    expect(request.params.outcome).toBe("DENIED");
    fixture.respond(request.id, { accepted: true, reason: "accepted" });
    await submitted;
    expect(fixture.controller.getSnapshot().phase).toBe("running");
    expect(fixture.controller.getSnapshot().approval?.approvalId).toBe("approval-first");
    expect(fixture.controller.getSnapshot().approval?.submittedOutcome).toBe("DENIED");
  } finally {
    await fixture.client.close();
  }
});

interface Request {
  readonly id: number;
  readonly method: string;
  readonly params: Record<string, unknown>;
}

async function readyFixture() {
  const responses = new PassThrough();
  const approvals: Request[] = [];
  let resolveApproval!: (request: Request) => void;
  const approvalRequest = new Promise<Request>((resolve) => { resolveApproval = resolve; });
  const send = (frames: readonly unknown[]): void => {
    responses.write(Buffer.from(frames.map((frame) => JSON.stringify(frame)).join("\n") + "\n"));
  };
  const respond = (id: number, result: unknown): void => {
    send([{ jsonrpc: "2.0", id, result }]);
  };
  const client = new LongoAppClient({
    readable: responses,
    async write(bytes) {
      const request = JSON.parse(new TextDecoder().decode(bytes)) as Request;
      if (request.method === "initialize") {
        respond(request.id, INITIALIZE_RESULT);
        send([{ jsonrpc: "2.0", method: "run/event", params: {
          ...appEvent(1, "initialized", {}, true), eventId: "runtime-initialized", sessionId: "", runId: "",
        } }]);
      } else if (request.method === "session/authority") {
        respond(request.id, { available: false, mode: "UNAVAILABLE", intentVersion: "", defaultCreateRequest: {} });
      } else if (request.method === "session/transcript") {
        respond(request.id, {
          sessionId: request.params.sessionId, found: false, snapshotVersion: 0,
          beforeSequence: 0, items: [], hasMore: false, nextBeforeSequence: 0,
        });
      } else if (request.method === "run/start") {
        respond(request.id, {
          runId: "run-approval", inputId: request.params.inputId, outcome: "STARTED",
        });
      } else if (request.method === "approval/respond") {
        approvals.push(request);
        resolveApproval(request);
      } else {
        throw new Error("Unexpected local approval fixture method: " + request.method);
      }
    },
    async close() {
      responses.end();
      return { code: 0, signal: null };
    },
  }, { clientVersion: "terminal-approval-order-test" });
  const controller = new TerminalController(client, {
    actor: "terminal-test", sessionId: "session-approval",
  });
  const waitForEvent = (eventId: string): Promise<void> => new Promise((resolve) => {
    const dispose = client.onEvent((event) => {
      if (event.eventId === eventId) {
        dispose();
        resolve();
      }
    });
  });
  const deliver = async (event: AppEvent): Promise<void> => {
    const observed = waitForEvent(event.eventId);
    send([{ jsonrpc: "2.0", method: "run/event", params: event }]);
    await observed;
  };
  try {
    await controller.initialize();
    expect(await controller.start("Review both exact tool calls")).toBeTrue();
    await deliver(appEvent(1, "run/started", { state: "RUNNING" }, false));
    await deliver(approvalEvent(2, "approval-first", "call-first"));
    expect(controller.getSnapshot().approval?.approvalId).toBe("approval-first");
    return { client, controller, approvals, approvalRequest, send, respond, deliver, waitForEvent };
  } catch (failure) {
    await client.close();
    throw failure;
  }
}

function approvalEvent(sequence: number, approvalId: string, callId: string): AppEvent {
  const argumentsJson = JSON.stringify({ path: callId + ".txt" });
  return {
    ...appEvent(sequence, "approval/requested", {
      approvalId, policy: "human-exact-call",
      expiresAt: "2026-10-29T12:00:00Z", representable: true,
      call: {
        callId, toolName: "write_file", argumentsJson,
        argumentsSha256: createHash("sha256").update(argumentsJson, "utf8").digest("hex"),
      },
      tool: {
        name: "write_file", description: "Writes an exact file",
        effect: { kind: "FILESYSTEM", risk: "HIGH", idempotency: "CONDITIONAL", recovery: "RECONCILE" },
      },
    }, false),
    toolCallId: callId,
  };
}

function appEvent(
  sequence: number, type: string, data: AppEvent["data"], authoritative: boolean,
): AppEvent {
  return {
    schemaVersion: 1, eventId: "approval-event-" + sequence,
    sessionId: "session-approval", runId: "run-approval", turnId: "", toolCallId: "",
    sequence, occurredAt: "2026-10-28T12:00:00Z", type, authoritative, data,
  };
}

const INITIALIZE_RESULT: InitializeResult = {
        protocolVersion: "2",
        runtimeVersion: "test-runtime",
        lifecycle: "multi-task-process",
        retainedRunIds: [],
        negotiated: {
          assistantDeltas: true,
          approvalRequests: true,
          questionRequests: false,
          artifactRanges: true,
          workspaceDiffPages: true,
        },
      capabilities: {
        assistantDeltas: true,
        approvalRequests: true,
        questionRequests: false,
          planRuns: true,
          artifactRanges: true,
          workspaceDiffPages: true,
          projectCatalog: true,
          sessionList: true,
          sessionRename: true,
          sessionArchive: true,
          sessionDelete: true,
          sessionLineage: true,
          sessionFork: true,
          sessionModelProfileFork: true,
          sessionHistoricalFork: true,
          sessionRecovery: true,
          deliveryRecovery: true,
          sessionTranscript: true,
          sessionInputs: true,
          sessionRunEvidence: true,
          productState: false,
          taskBrief: false,
          gitDelivery: false,
          workspaceChangeRevert: false,
          productArtifacts: false,
          workspaceReferences: false,
          workspaceFilePreview: false,
          agentSkills: false,
          providerStatus: false,
          managedWorktrees: false,
          interactiveTerminals: false,
          steer: true,
          followUp: true,
          parallelRuns: true,
          maxFrameBytes: 1_048_576,
          maxArtifactPageBytes: 65_536,
          maxDiffEntries: 256,
          maxProjectListEntries: 32,
          maxProjectSessionEntries: 12,
          maxSessionListEntries: 100,
          maxSessionLineageEntries: 512,
          maxSessionTranscriptItems: 512,
          maxSessionRunEvidenceItems: 128,
          maxProductArtifactBytes: 16_777_216,
          maxProductArtifactChunkBytes: 262_144,
          maxProductArtifactPageBytes: 65_536,
          maxProductArtifactContextBytes: 2_097_152,
          maxWorkspaceReferenceResults: 100,
          maxWorkspacePreviewBytes: 262_144,
          maxWorkspacePreviewLines: 1_000,
          maxGitDeliveryFiles: 256,
          maxSkillResults: 100,
          maxActiveSkills: 8,
          maxSkillContextBytes: 2_097_152,
          maxActiveRuns: 8,
          maxProcessRuns: 256,
          maxTerminalSessions: 4,
          maxTerminalReadCharacters: 65_536,
          maxTerminalWriteCharacters: 65_536,
          maxTerminalRetainedCharacters: 1_048_576,
        },
        productHost: {
          available: false,
          workspaceName: "",
          workspacePath: "",
          repository: false,
          repositoryRoot: "",
          branch: "",
          dirtyKnown: false,
          dirty: false,
          provider: "",
          model: "",
          reasoningEffort: "",
          defaultModelProfileId: "",
          modelProfiles: [],
        },
      };
