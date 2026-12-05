import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";

export function emptyGitDelivery(): ProjectionSnapshot["gitDelivery"] {
  return {
    phase: "idle",
    operationId: "",
    preview: null,
    result: null,
    error: "",
    push: {
      phase: "idle",
      operationId: "",
      preview: null,
      result: null,
      error: "",
    },
    pullRequest: {
      phase: "idle",
      operationId: "",
      preview: null,
      result: null,
      error: "",
    },
  };
}

export function emptyRunArtifacts(): ProjectionSnapshot["runArtifacts"] {
  return {
    runId: "",
    artifacts: [],
  };
}

export function emptyTaskBrief(sessionId = ""): ProjectionSnapshot["taskBrief"] {
  return {
    sessionId,
    revision: 0,
    objective: "",
    successCriteria: [],
    constraints: [],
    updatedAt: "",
  };
}

export function emptyUsage(): ProjectionSnapshot["usage"] {
  return {
    runId: "",
    inputTokens: "0",
    cacheReadInputTokens: "0",
    cacheWriteInputTokens: "0",
    outputTokens: "0",
    reasoningOutputTokens: "0",
    cost: "0",
    estimatedCost: "0",
    estimatedCostCurrency: "",
    estimatedCostComplete: false,
    pricingCatalogRevision: "",
    pricingSource: "",
    pricingRateBand: "",
    pricingRatedAt: "",
    contextWindowTokens: "0",
    contextWindowMode: "UNKNOWN",
    promptCacheMode: "UNKNOWN",
    inputTokensReported: false,
    cacheReadInputTokensReported: false,
    cacheWriteInputTokensReported: false,
    outputTokensReported: false,
    reasoningOutputTokensReported: false,
    latestCallSettled: false,
    latestCallTerminationKind: "UNOBSERVED",
    latestCallFailureCode: "",
    latestCallEmittedEvent: false,
    latestCallProviderResponseObserved: false,
    latestCallCancellationRequested: false,
    latestInputTokens: "0",
    latestCacheReadInputTokens: "0",
    latestCacheWriteInputTokens: "0",
    latestOutputTokens: "0",
    latestReasoningOutputTokens: "0",
    latestInputTokensReported: false,
    latestCacheReadInputTokensReported: false,
    latestCacheWriteInputTokensReported: false,
    latestOutputTokensReported: false,
    latestReasoningOutputTokensReported: false,
    costReported: false,
    complete: false,
    providerCalls: 0,
    unsettledProviderCalls: 0,
    providerRetryAttempts: 0,
    providerRetryScheduledAttempts: 0,
    providerRetryBackoffMillis: "0",
    providerRetryFailureCodes: Object.freeze([]),
    requestTransitions: 0,
    appendOnlyRequestTransitions: 0,
    requestShapeChanges: 0,
    requestShapeChangeReasons: Object.freeze([]),
    providerCallEvidenceLimit: 0,
    providerCallEvidenceOmitted: 0,
    providerCallEvidenceComplete: true,
    providerCallEvidence: Object.freeze([]),
    auxiliaryProviderUsage: Object.freeze([]),
  };
}
