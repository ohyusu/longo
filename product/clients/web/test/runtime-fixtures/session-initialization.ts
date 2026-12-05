import type { InitializedAppClient } from "@ohyusu/longo-app-client/client";

export function initialization(): InitializedAppClient {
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
