import { afterEach, describe, expect, test, vi } from "vitest";
import {
  LongoAppClient,
  type AppByteTransport,
  type InitializedAppClient,
  type SessionOpenResult,
  type SessionSummary,
  type TaskBriefReadResult,
} from "@ohyusu/longo-app-client/client";
import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
  window.sessionStorage.clear();
});

describe("connected Session open freshness", () => {
  test("keeps the saved Task Brief after switching away and back without a conversation change", async () => {
    vi.stubEnv("DEV", false);
    window.sessionStorage.clear();
    const transport: AppByteTransport = {
      readable: {
        async *[Symbol.asyncIterator]() {
          await new Promise<void>(() => {});
        },
      },
      write: async () => {},
      close: async () => ({ code: 0, signal: null }),
    };
    vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
      onState?.({ status: "ready", epoch: "E".repeat(22), sequence: 0 });
      return transport as AppWebSocketTransport;
    });
    vi.spyOn(LongoAppClient.prototype, "initializeOrAttach").mockResolvedValue(initialization());
    const sessions = [session("session_a"), session("session_b")];
    vi.spyOn(LongoAppClient.prototype, "listSessions").mockResolvedValue({
      sessions, nextCursor: "", totalSessions: sessions.length,
    });
    const briefs = new Map<string, TaskBriefReadResult>(sessions.map(({ sessionId }) => [sessionId, {
      sessionId, revision: 1, objective: "Initial objective",
      successCriteria: [], constraints: [], updatedAt: "2026-10-26T00:00:00Z",
    } satisfies TaskBriefReadResult]));
    vi.spyOn(LongoAppClient.prototype, "openSession").mockImplementation(async ({ sessionId }) =>
      opened(briefs.get(sessionId)!));
    vi.spyOn(LongoAppClient.prototype, "updateTaskBrief").mockImplementation(async (request) => {
      const retained = briefs.get(request.sessionId)!;
      expect(request.expectedRevision).toBe(retained.revision);
      const brief: TaskBriefReadResult = {
        sessionId: request.sessionId,
        revision: retained.revision + 1,
        objective: request.objective,
        successCriteria: request.successCriteria,
        constraints: request.constraints,
        updatedAt: "2026-10-26T00:01:00Z",
      };
      briefs.set(request.sessionId, brief);
      return { applied: true, brief };
    });

    const runtime = await createAppRuntime({ host: "browser", initialSessionId: "session_a" });
    expect(runtime.projection.getSnapshot().taskBrief.revision).toBe(1);
    expect(await runtime.actions.updateTaskBrief({
      ...runtime.projection.getSnapshot().taskBrief,
      objective: "Saved objective",
    })).toBe(true);
    expect(runtime.projection.getSnapshot().taskBrief.revision).toBe(2);
    expect(await runtime.actions.selectSession("session_b")).toBe(true);
    expect(await runtime.actions.selectSession("session_a")).toBe(true);
    expect(runtime.projection.getSnapshot().taskBrief).toMatchObject({
      sessionId: "session_a", revision: 2, objective: "Saved objective",
    });
  });

  test("keeps a confirmed Task Brief when an earlier Session refresh returns last", async () => {
    vi.stubEnv("DEV", false);
    window.sessionStorage.clear();
    const transport: AppByteTransport = {
      readable: {
        async *[Symbol.asyncIterator]() {
          await new Promise<void>(() => {});
        },
      },
      write: async () => {},
      close: async () => ({ code: 0, signal: null }),
    };
    vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
      onState?.({ status: "ready", epoch: "E".repeat(22), sequence: 0 });
      return transport as AppWebSocketTransport;
    });
    vi.spyOn(LongoAppClient.prototype, "initializeOrAttach").mockResolvedValue(initialization());
    vi.spyOn(LongoAppClient.prototype, "listSessions").mockResolvedValue({
      sessions: [session("session_a")], nextCursor: "", totalSessions: 1,
    });
    const initial: TaskBriefReadResult = {
      sessionId: "session_a", revision: 1, objective: "Initial objective",
      successCriteria: [], constraints: [], updatedAt: "2026-10-26T00:00:00Z",
    };
    const openSession = vi.spyOn(LongoAppClient.prototype, "openSession")
      .mockResolvedValue(opened(initial));
    vi.spyOn(LongoAppClient.prototype, "updateTaskBrief").mockImplementation(async (request) => {
      expect(request.sessionId).toBe(initial.sessionId);
      expect(request.expectedRevision).toBe(initial.revision);
      return {
        applied: true,
        brief: { ...initial, revision: 2, objective: request.objective, updatedAt: "2026-10-26T00:01:00Z" },
      };
    });
    const runtime = await createAppRuntime({ host: "browser", initialSessionId: "session_a" });
    expect(runtime.projection.getSnapshot().taskBrief.revision).toBe(1);

    let resolveOpen!: (value: SessionOpenResult) => void;
    const pendingOpen = new Promise<SessionOpenResult>((resolve) => { resolveOpen = resolve; });
    openSession.mockImplementationOnce(() => pendingOpen);
    const refreshing = runtime.actions.selectSession("session_a");
    expect(openSession).toHaveBeenCalledTimes(2);
    expect(await runtime.actions.updateTaskBrief({
      ...runtime.projection.getSnapshot().taskBrief,
      objective: "Confirmed objective",
    })).toBe(true);
    expect(runtime.projection.getSnapshot().taskBrief.revision).toBe(2);

    resolveOpen(opened(initial));
    expect(await refreshing).toBe(true);
    expect(runtime.projection.getSnapshot().taskBrief).toMatchObject({
      sessionId: "session_a", revision: 2, objective: "Confirmed objective",
    });
  });
});

function session(sessionId: string): SessionSummary {
  return {
    sessionId, title: sessionId, updatedAt: "2026-10-26T00:00:00Z",
    messageCount: 2, provider: "test", model: "test", reasoningEffort: "",
    maxOutputTokens: 1_024, completion: "COMPLETED", continuation: "NORMAL",
    forkedFromSessionId: "", forkedFromVersion: 0, taskOutcome: "ANSWERED",
    executionEnvironment: "LOCAL",
  };
}

function opened(brief: TaskBriefReadResult): SessionOpenResult {
  const { sessionId } = brief;
  return {
    sessionId,
    transcript: {
      sessionId, found: true, snapshotVersion: 1, beforeSequence: 0,
      items: [], hasMore: false, nextBeforeSequence: 0,
    },
    inputs: { sessionId, items: [] },
    brief,
    criterionEvidence: { sessionId, briefRevision: brief.revision, runId: "", criteria: [] },
    evidence: {
      sessionId, found: false, snapshotVersion: 0, beforeVersion: 0,
      items: [], hasMore: false, nextBeforeVersion: 0,
    },
  };
}

function initialization(): InitializedAppClient {
  const negotiated = {
    assistantDeltas: false, approvalRequests: false, questionRequests: false,
    artifactRanges: false, workspaceDiffPages: false,
  };
  return {
    event: {
      schemaVersion: 1, eventId: "initialized", sessionId: "", runId: "",
      turnId: "", toolCallId: "", sequence: 1, occurredAt: "2026-10-26T00:00:00Z",
      type: "initialized", authoritative: true, data: {},
    },
    snapshots: [],
    result: {
      protocolVersion: "2", runtimeVersion: "test", lifecycle: "multi-task-process",
      retainedRunIds: [], negotiated,
      capabilities: {
        ...negotiated,
        planRuns: false, projectCatalog: false, sessionList: true,
        sessionRename: false, sessionArchive: false, sessionDelete: false,
        sessionLineage: false, sessionFork: false, sessionModelProfileFork: false,
        sessionHistoricalFork: false, sessionRecovery: false, deliveryRecovery: false,
        sessionTranscript: true, sessionInputs: true, sessionRunEvidence: true,
        productState: false, taskBrief: true, gitDelivery: false,
        workspaceChangeRevert: false, productArtifacts: false, workspaceReferences: false,
        workspaceFilePreview: false, agentSkills: false, providerStatus: false,
        managedWorktrees: false, interactiveTerminals: false,
        steer: false, followUp: false, parallelRuns: false,
        maxFrameBytes: 1_048_576, maxArtifactPageBytes: 65_536, maxDiffEntries: 256,
        maxProjectListEntries: 32, maxProjectSessionEntries: 12, maxSessionListEntries: 100,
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
    },
  };
}
