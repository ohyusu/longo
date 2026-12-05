import type { RuntimeCapabilities } from "../../protocol/generated/app-protocol.js";

type CompleteKeys<T extends readonly (keyof RuntimeCapabilities)[]> =
  Exclude<keyof RuntimeCapabilities, T[number]> extends never ? T : never;

const RUNTIME_CAPABILITY_KEYS = [
  "assistantDeltas", "approvalRequests", "questionRequests", "planRuns", "artifactRanges", "workspaceDiffPages",
  "projectCatalog", "sessionList", "sessionRename", "sessionArchive", "sessionDelete", "sessionLineage",
  "sessionFork", "sessionModelProfileFork", "sessionHistoricalFork", "sessionRecovery", "deliveryRecovery",
  "sessionTranscript", "sessionInputs", "sessionRunEvidence", "productState", "taskBrief", "gitDelivery",
  "workspaceChangeRevert", "productArtifacts", "workspaceReferences", "workspaceFilePreview", "agentSkills",
  "providerStatus", "managedWorktrees", "interactiveTerminals", "steer", "followUp", "parallelRuns",
  "maxFrameBytes", "maxArtifactPageBytes", "maxDiffEntries", "maxProjectListEntries", "maxProjectSessionEntries",
  "maxSessionListEntries", "maxSessionLineageEntries", "maxSessionTranscriptItems", "maxSessionRunEvidenceItems",
  "maxProductArtifactBytes", "maxProductArtifactChunkBytes", "maxProductArtifactPageBytes",
  "maxProductArtifactContextBytes", "maxWorkspaceReferenceResults", "maxWorkspacePreviewBytes",
  "maxWorkspacePreviewLines", "maxGitDeliveryFiles", "maxSkillResults", "maxActiveSkills", "maxSkillContextBytes",
  "maxActiveRuns", "maxProcessRuns", "maxTerminalSessions", "maxTerminalReadCharacters",
  "maxTerminalWriteCharacters", "maxTerminalRetainedCharacters",
] as const satisfies readonly (keyof RuntimeCapabilities)[];

export const COMPLETE_RUNTIME_CAPABILITY_KEYS:
CompleteKeys<typeof RUNTIME_CAPABILITY_KEYS> = RUNTIME_CAPABILITY_KEYS;
