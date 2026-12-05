import { afterEach, expect, test, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import {
  LongoAppClient,
  type AppByteTransport,
  type InitializedAppClient,
  type SessionOpenResult,
  type SessionSummary,
} from "@ohyusu/longo-app-client/client";
import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { GitDeliveryDialog } from "@/product/review/git-delivery-dialog";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
  window.sessionStorage.clear();
});

test.each(["NOT_STARTED", "RUNNING", "PASSED", "FAILED", "UNKNOWN"] as const)(
  "retains the original Worktree operation and gates completion when target verification is %s", async (status) => {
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
  const listSessions = vi.spyOn(LongoAppClient.prototype, "listSessions").mockResolvedValue({
    sessions: [session()], nextCursor: "", totalSessions: 1,
  });
  vi.spyOn(LongoAppClient.prototype, "openSession").mockResolvedValue(opened());
  const receipt = {
    operationId: "d34784d8-ae63-4f85-a44a-f6f628f1ba57",
    sessionId: "session-worktree",
    runId: "run-worktree",
    branch: "longo/task-aabbccddeeff",
    commitOid: "4".repeat(40),
    parentOid: "1".repeat(40),
    treeOid: "2".repeat(40),
    message: "Complete the Worktree task",
    committedAt: "2026-10-26T00:00:00Z",
  };
  vi.spyOn(LongoAppClient.prototype, "previewGitDelivery").mockResolvedValue({
    ...managedDeliveryTarget(),
    outcome: "ALREADY_COMMITTED",
    sessionId: receipt.sessionId, runId: receipt.runId,
    branch: "", headOid: "", treeOid: "", previewDigest: "",
    suggestedMessage: "", verificationKind: "", files: [], receipt: [receipt],
    reasonCode: "", explanation: "",
  });
  const verified = {
    ...managedDeliveryTarget(),
    deliveryComplete: status === "PASSED",
    targetHandoff: { kind: "MANAGED", status: "CONFIRMED", targetBranch: "main",
      observedHeadOid: receipt.commitOid, observedTreeOid: receipt.treeOid, reasonCode: "", explanation: "" } as const,
    targetVerification: { ...managedDeliveryTarget().targetVerification, status,
      attemptId: status === "NOT_STARTED" ? "" : "original-attempt", verifierSpecRef: "1".repeat(64),
      originalCommandDigest: "2".repeat(64), targetTreeOid: receipt.treeOid, expectedWorkspaceDigest: "3".repeat(64),
      observedWorkspaceDigest: status === "PASSED" ? "3".repeat(64) : "",
      evidenceRef: status === "PASSED" || status === "FAILED" ? "4".repeat(64) : "",
      reasonCode: status === "UNKNOWN" || status === "FAILED" ? "verify.unconfirmed" : "",
      explanation: status === "UNKNOWN" || status === "FAILED" ? "Verification did not pass" : "" },
  };
  const commit = vi.spyOn(LongoAppClient.prototype, "commitGitDelivery").mockResolvedValue({
    ...verified,
    outcome: "ALREADY_COMMITTED",
    operationId: receipt.operationId, sessionId: receipt.sessionId, runId: receipt.runId,
    currentHeadOid: receipt.commitOid, receipt: [receipt],
    reasonCode: "", explanation: "",
  });
  const reconcile = vi.spyOn(LongoAppClient.prototype, "reconcileGitDelivery").mockResolvedValue({
    ...verified, deliveryComplete: false,
    targetHandoff: { ...verified.targetHandoff, status: "UNKNOWN", observedHeadOid: "e".repeat(40),
      reasonCode: "git.target-drift", explanation: "Target changed after verification" },
    outcome: "ALREADY_COMMITTED", operationId: receipt.operationId,
    sessionId: receipt.sessionId, runId: receipt.runId, currentHeadOid: receipt.commitOid,
    receipt: [receipt], reasonCode: "", explanation: "",
  });
  const previewPush = vi.spyOn(LongoAppClient.prototype, "previewGitPush");


  const runtime = await createAppRuntime({ host: "browser", initialSessionId: receipt.sessionId });
  const delivery = runtime.actions.gitDelivery;
  expect(delivery).toBeDefined();
  expect(await delivery!.preview(receipt.sessionId, receipt.runId)).toBe(true);
  expect(runtime.projection.getSnapshot().gitDelivery.preview?.outcome).toBe("ALREADY_COMMITTED");
  render(
    <GitDeliveryDialog
      open
      onOpenChange={vi.fn()}
      executionEnvironment="worktree"
      delivery={runtime.projection.getSnapshot().gitDelivery}
      onCommit={delivery!.commit}
      onRefresh={() => delivery!.preview(receipt.sessionId, receipt.runId)}
      onReconcile={delivery!.reconcile}
    />,
  );

  const refreshesBefore = listSessions.mock.calls.length;
  await userEvent.click(screen.getByRole("button", { name: "应用到本地" }));

  await waitFor(() => expect(commit).toHaveBeenCalledOnce());
  expect(reconcile).not.toHaveBeenCalled();
  expect(commit).toHaveBeenCalledWith(expect.objectContaining({
    operationId: receipt.operationId,
    sessionId: receipt.sessionId,
    runId: receipt.runId,
    expectedHeadOid: receipt.parentOid,
    expectedTreeOid: receipt.treeOid,
    previewDigest: "",
    message: receipt.message,
  }));
  await waitFor(() => expect(runtime.projection.getSnapshot().gitDelivery.phase).toBe("settled"));
  expect(runtime.projection.getSnapshot().gitDelivery.result?.receipt[0]).toEqual(receipt);
  expect(runtime.projection.getSnapshot().gitDelivery.result?.deliveryComplete).toBe(status === "PASSED");
  expect(listSessions.mock.calls.length).toBe(refreshesBefore + (status === "PASSED" ? 1 : 0));
  if (status !== "PASSED") {
    expect(await delivery!.previewPush!()).toBe(false);
    expect(previewPush).not.toHaveBeenCalled();
  }
  expect(await delivery!.reconcile()).toBe(true);
  expect(reconcile).toHaveBeenCalledWith(expect.objectContaining({ operationId: receipt.operationId,
    expectedHeadOid: receipt.parentOid, expectedTreeOid: receipt.treeOid, previewDigest: "", message: receipt.message }));
  expect(commit).toHaveBeenCalledOnce();
  expect(runtime.projection.getSnapshot().gitDelivery.result?.deliveryComplete).toBe(false);
  expect(await delivery!.previewPush!()).toBe(false);
  expect(previewPush).not.toHaveBeenCalled();
});

function session(): SessionSummary {
  return {
    sessionId: "session-worktree", title: "Prepared Worktree",
    updatedAt: "2026-10-26T00:00:00Z", messageCount: 2,
    provider: "test", model: "test", reasoningEffort: "", maxOutputTokens: 1_024,
    completion: "COMPLETED", continuation: "NORMAL",
    forkedFromSessionId: "", forkedFromVersion: 0, taskOutcome: "CHANGES_READY",
    executionEnvironment: "WORKTREE",
  };
}

function opened(): SessionOpenResult {
  const sessionId = "session-worktree";
  return {
    sessionId,
    transcript: {
      sessionId, found: true, snapshotVersion: 1, beforeSequence: 0,
      items: [], hasMore: false, nextBeforeSequence: 0,
    },
    inputs: { sessionId, items: [] },
    brief: {
      sessionId, revision: 0, objective: "", successCriteria: [], constraints: [], updatedAt: "",
    },
    criterionEvidence: { sessionId, briefRevision: 0, runId: "", criteria: [] },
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
      protocolVersion: "1", runtimeVersion: "test", lifecycle: "multi-task-process",
      retainedRunIds: [], negotiated,
      capabilities: {
        ...negotiated,
        planRuns: false, projectCatalog: false, sessionList: true,
        sessionRename: false, sessionArchive: false, sessionDelete: false,
        sessionLineage: false, sessionFork: false, sessionModelProfileFork: false,
        sessionHistoricalFork: false, sessionRecovery: false, deliveryRecovery: false,
        sessionTranscript: true, sessionInputs: true, sessionRunEvidence: true,
        productState: false, taskBrief: true, gitDelivery: true,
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

function localDeliveryTarget(deliveryComplete: boolean) {
  return {
    targetHandoff: { kind: "LOCAL", status: "NOT_REQUIRED", targetBranch: "", observedHeadOid: "",
      observedTreeOid: "", reasonCode: "", explanation: "" },
    targetVerification: { status: "NOT_REQUIRED", attemptId: "", verifierSpecRef: "", originalCommandDigest: "",
      targetTreeOid: "", expectedWorkspaceDigest: "", observedWorkspaceDigest: "", evidenceRef: "",
      reasonCode: "", explanation: "" },
    deliveryComplete,
  } as const;
}

function managedDeliveryTarget() {
  return {
    ...localDeliveryTarget(false),
    targetHandoff: { kind: "MANAGED", status: "NOT_STARTED", targetBranch: "main", observedHeadOid: "",
      observedTreeOid: "", reasonCode: "", explanation: "" },
    targetVerification: { ...localDeliveryTarget(false).targetVerification, status: "NOT_STARTED" },
  } as const;
}
