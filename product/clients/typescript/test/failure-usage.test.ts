import { expect, test } from "bun:test";
import { parseTerminalUsageEvidence } from "../src/delivery-evidence.js";
import type { JsonValue } from "../../protocol/generated/app-protocol.js";

type Fields = Record<string, JsonValue>;

function failureUsage(overrides: Fields = {}, callOverrides: Fields = {}): Fields {
  return {
    inputTokens: "7",
    outputTokens: "3",
    cost: "0",
    inputTokensReported: true,
    outputTokensReported: true,
    costReported: false,
    complete: false,
    cacheReadInputTokens: "0",
    cacheWriteInputTokens: "0",
    reasoningOutputTokens: "0",
    cacheReadInputTokensReported: false,
    cacheWriteInputTokensReported: false,
    reasoningOutputTokensReported: false,
    latestCallSettled: false,
    latestCallTerminationKind: "MODEL_OUTCOME_UNKNOWN",
    latestCallFailureCode: "FIXTURE_FAILURE",
    latestCallEmittedEvent: true,
    latestCallProviderResponseObserved: true,
    latestCallCancellationRequested: false,
    latestInputTokens: "7",
    latestCacheReadInputTokens: "0",
    latestCacheWriteInputTokens: "0",
    latestOutputTokens: "3",
    latestReasoningOutputTokens: "0",
    latestInputTokensReported: true,
    latestCacheReadInputTokensReported: false,
    latestCacheWriteInputTokensReported: false,
    latestOutputTokensReported: true,
    latestReasoningOutputTokensReported: false,
    providerCalls: 1,
    settledProviderCalls: 0,
    unsettledProviderCalls: 1,
    providerNormalizationFailures: 0,
    providerRetryAttempts: 0,
    providerRetryScheduledAttempts: 0,
    providerRetryBackoffMillis: "0",
    providerRetryFailureCodes: [],
    requestTransitions: 0,
    appendOnlyRequestTransitions: 0,
    requestShapeChanges: 0,
    requestShapeChangeReasons: [],
    contextWindowTokens: "0",
    contextWindowMode: "UNKNOWN",
    promptCacheMode: "UNKNOWN",
    estimatedCost: "0.000013",
    estimatedCostCurrency: "USD",
    estimatedCostComplete: true,
    estimatedPricingCatalogRevision: "failure-usage-v1",
    estimatedPricingSource: "https://example.com/pricing",
    latestEstimatedCost: "0.000013",
    latestEstimatedCostCurrency: "USD",
    latestEstimatedCostComplete: true,
    latestEstimatedPricingCatalogRevision: "failure-usage-v1",
    latestEstimatedPricingSource: "https://example.com/pricing",
    providerCallEvidenceLimit: 128,
    providerCallEvidenceOmitted: 0,
    providerCallEvidenceComplete: true,
    providerCallEvidence: [{
      call: 1,
      modelId: "fixture-model",
      runId: "run",
      turnId: "turn",
      purpose: "task",
      outcome: "UNSETTLED",
      terminationKind: "MODEL_OUTCOME_UNKNOWN",
      failureCode: "FIXTURE_FAILURE",
      emittedEvent: true,
      providerResponseObserved: true,
      cancellationRequested: false,
      normalized: false,
      inputTokens: "7",
      cacheReadInputTokens: "0",
      cacheWriteInputTokens: "0",
      outputTokens: "3",
      reasoningOutputTokens: "0",
      inputTokensReported: true,
      cacheReadInputTokensReported: false,
      cacheWriteInputTokensReported: false,
      outputTokensReported: true,
      reasoningOutputTokensReported: false,
      firstEventMillisReported: true,
      firstEventMillis: 1,
      completionMillis: 10,
      requestShape: "INITIAL",
      requestShapeChangeReasons: [],
      commonPrefixMessages: 0,
      requestMessages: 1,
      contextManifestDigest: "c".repeat(64),
      contextManifestSources: ["user-input"],
      contextManifestMessages: 1,
      contextManifestContextMessages: 0,
      contextManifestProjectionTaggedMessages: 0,
      contextManifestToolDefinitions: 0,
      contextProjectionCount: 0,
      contextProjections: [],
      estimatedCost: "0.000013",
      estimatedCostCurrency: "USD",
      estimatedCostComplete: true,
      estimatedPricingCatalogRevision: "failure-usage-v1",
      estimatedPricingSource: "https://example.com/pricing",
      ...callOverrides,
    }],
    ...overrides,
  };
}

test("retains explicit failure totals and catalog estimates without promoting the outcome or Runtime cost", () => {
  for (const termination of ["MODEL_KNOWN_FAILURE", "MODEL_OUTCOME_UNKNOWN"]) {
    const parsed = parseTerminalUsageEvidence(failureUsage(
      { latestCallTerminationKind: termination }, { terminationKind: termination },
    ));
    expect(parsed).toMatchObject({
      inputTokens: "7", outputTokens: "3", cost: "0", costReported: false, complete: false,
      latestCallSettled: false, latestInputTokens: "7", latestOutputTokens: "3",
      latestInputTokensReported: true, latestOutputTokensReported: true,
      latestCacheReadInputTokensReported: false, latestReasoningOutputTokensReported: false,
      estimatedCost: "0.000013", estimatedCostComplete: true,
    });
    expect(parsed.providerCallEvidence?.[0]).toMatchObject({
      outcome: "UNSETTLED", terminationKind: termination, normalized: false,
      inputTokens: "7", outputTokens: "3", inputTokensReported: true, outputTokensReported: true,
      cacheReadInputTokensReported: false, reasoningOutputTokensReported: false,
      estimatedCost: "0.000013", estimatedCostComplete: true,
    });
  }
});

test("preserves partial failure flags and an unavailable quote", () => {
  const parsed = parseTerminalUsageEvidence(failureUsage({
    outputTokensReported: false, latestOutputTokensReported: false,
    estimatedCost: "0", estimatedCostComplete: false,
    latestEstimatedCost: "0", latestEstimatedCostComplete: false,
  }, { outputTokensReported: false, estimatedCost: "0", estimatedCostComplete: false }));
  expect(parsed.latestOutputTokens).toBe("3");
  expect(parsed.latestOutputTokensReported).toBe(false);
  expect(parsed.providerCallEvidence?.[0]?.outputTokensReported).toBe(false);
  expect(parsed.estimatedCostComplete).toBe(false);
});

test("preserves both legacy unknown-usage failures and the explicit unavailable catalog quote", () => {
  const unknown = failureUsage({
    inputTokens: "0", outputTokens: "0", inputTokensReported: false, outputTokensReported: false,
    latestInputTokens: "0", latestOutputTokens: "0",
    latestInputTokensReported: false, latestOutputTokensReported: false,
    latestCallTerminationKind: "CALLER_CANCELLED", latestCallCancellationRequested: true,
    estimatedCost: "0", estimatedCostComplete: false,
    latestEstimatedCost: "0", latestEstimatedCostComplete: false,
  }, {
    inputTokens: "0", outputTokens: "0", inputTokensReported: false, outputTokensReported: false,
    terminationKind: "CALLER_CANCELLED", cancellationRequested: true,
    estimatedCost: "0", estimatedCostComplete: false,
  });
  const legacy = structuredClone(unknown);
  for (const key of Object.keys(legacy)) {
    if (key.startsWith("latestEstimated")) delete legacy[key];
  }
  const legacyCall = (legacy.providerCallEvidence as Fields[])[0]!;
  for (const key of Object.keys(legacyCall)) {
    if (key.startsWith("estimated")) delete legacyCall[key];
  }
  expect(parseTerminalUsageEvidence(legacy).latestInputTokensReported).toBe(false);
  expect(parseTerminalUsageEvidence(unknown).latestInputTokensReported).toBe(false);
});

test("does not compare a latest failure measurement against an incomplete aggregate subtotal", () => {
  const overflowing = failureUsage({
    inputTokens: "9223372036854775806", outputTokens: "1",
    inputTokensReported: false, outputTokensReported: false,
    latestInputTokens: "9", providerCalls: 2, settledProviderCalls: 1,
    providerCallEvidenceOmitted: 1, providerCallEvidenceComplete: false,
  }, { call: 2, inputTokens: "9" });
  const parsed = parseTerminalUsageEvidence(overflowing);
  expect(parsed.outputTokens).toBe("1");
  expect(parsed.outputTokensReported).toBe(false);
  expect(parsed.latestOutputTokens).toBe("3");
  expect(parsed.latestOutputTokensReported).toBe(true);
  expect(() => parseTerminalUsageEvidence({ ...overflowing, outputTokensReported: true }))
    .toThrow("Provider token usage evidence is internally inconsistent");

  const otherDimension = { ...overflowing, inputTokens: "1", outputTokens: "9223372036854775806" };
  expect(parseTerminalUsageEvidence(otherDimension).latestInputTokens).toBe("9");
  expect(() => parseTerminalUsageEvidence({ ...otherDimension, inputTokensReported: true }))
    .toThrow("Provider token usage evidence is internally inconsistent");
});

test("rejects invented failure details, non-model usage, and missing-usage complete prices", () => {
  const invalid: readonly [Fields, Fields][] = [
    [{}, { normalized: true }],
    [{}, { failureCode: "" }],
    [{}, { terminationKind: "UNOBSERVED" }],
    [{}, { terminationKind: "COMPLETED", failureCode: "" }],
    [{}, { outcome: "SETTLED" }],
    [{}, { terminationKind: "UNCLASSIFIED_FAILURE" }],
    [{ latestCallTerminationKind: "STAGE_CANCELLED" }, {}],
    [{}, { cacheReadInputTokens: "1", cacheReadInputTokensReported: true }],
    [{}, { reasoningOutputTokens: "1", reasoningOutputTokensReported: true }],
    [{ latestCacheReadInputTokensReported: true }, {}],
    [{ latestOutputTokensReported: false }, {}],
    [{}, { outputTokensReported: false }],
    [{ latestEstimatedCostComplete: false }, {}],
    [{}, { estimatedCostComplete: false }],
    [{}, { inputTokensReported: "true" }],
    [{ latestInputTokens: "8" }, {}],
  ];
  for (const [usage, call] of invalid) {
    expect(() => parseTerminalUsageEvidence(failureUsage(usage, call))).toThrow();
  }
});

test("a zero-call snapshot cannot manufacture latest usage or even an unavailable latest quote", () => {
  const empty = failureUsage({
    inputTokens: "0", outputTokens: "0", inputTokensReported: false, outputTokensReported: false,
    latestInputTokens: "0", latestOutputTokens: "0",
    latestInputTokensReported: false, latestOutputTokensReported: false,
    latestCallTerminationKind: "UNOBSERVED", latestCallFailureCode: "",
    latestCallEmittedEvent: false, latestCallProviderResponseObserved: false,
    providerCalls: 0, unsettledProviderCalls: 0, providerCallEvidence: [],
  });
  for (const key of Object.keys(empty)) {
    if (key.startsWith("estimated") || key.startsWith("latestEstimated")) delete empty[key];
  }
  expect(parseTerminalUsageEvidence(empty).providerCalls).toBe(0);
  expect(() => parseTerminalUsageEvidence({
    ...empty, latestInputTokens: "1", latestInputTokensReported: true,
  })).toThrow();
  expect(() => parseTerminalUsageEvidence({
    ...empty, latestEstimatedCost: "0", latestEstimatedCostComplete: false,
    latestEstimatedCostCurrency: "USD", latestEstimatedPricingCatalogRevision: "failure-usage-v1",
    latestEstimatedPricingSource: "https://example.com/pricing",
  })).toThrow();
});

function auxiliaryUsage(overrides: Fields = {}): Fields {
  return {
    purpose: "session-title", status: "UNSETTLED", includedInRunTotals: false,
    modelId: "fixture-title", providerCalls: 1, settledProviderCalls: 0, unsettledProviderCalls: 1,
    inputTokens: "7", cacheReadInputTokens: "0", cacheWriteInputTokens: "0",
    outputTokens: "3", reasoningOutputTokens: "0",
    inputTokensReported: true, cacheReadInputTokensReported: false,
    cacheWriteInputTokensReported: false, outputTokensReported: true, reasoningOutputTokensReported: false,
    terminationKind: "MODEL_OUTCOME_UNKNOWN", failureCode: "TITLE_FAILURE",
    ...overrides,
  };
}

test("preserves the Java ordinal order of case-sensitive retry failure codes", () => {
  const parsed = parseTerminalUsageEvidence(failureUsage({
    providerRetryAttempts: 2, providerRetryScheduledAttempts: 2,
    providerRetryBackoffMillis: "2", providerRetryFailureCodes: ["B", "a"],
  }));
  expect(parsed.providerRetryFailureCodes).toEqual(["B", "a"]);
});

test("rejects retry failure codes reordered by locale rather than Java identity", () => {
  expect(() => parseTerminalUsageEvidence(failureUsage({
    providerRetryAttempts: 2, providerRetryScheduledAttempts: 2,
    providerRetryBackoffMillis: "2", providerRetryFailureCodes: ["a", "B"],
  }))).toThrow("Provider retry evidence is internally inconsistent");
});

test("retains ordinary retry ordering and rejects duplicate failure-code identities", () => {
  const fields = {
    providerRetryAttempts: 2, providerRetryScheduledAttempts: 2,
    providerRetryBackoffMillis: "2",
  };
  expect(parseTerminalUsageEvidence(failureUsage({
    ...fields, providerRetryFailureCodes: ["B", "C"],
  })).providerRetryFailureCodes).toEqual(["B", "C"]);
  expect(() => parseTerminalUsageEvidence(failureUsage({
    ...fields, providerRetryFailureCodes: ["B", "B"],
  }))).toThrow("Provider retry evidence is internally inconsistent");
});

test("rejects an unknown auxiliary Provider termination instead of casting it into the public union", () => {
  expect(() => parseTerminalUsageEvidence(failureUsage({
    auxiliaryProviderUsage: [auxiliaryUsage({ terminationKind: "INVENTED_FAILURE" })],
  }))).toThrow();
});

test("retains known auxiliary failure and no-call states without adding them to run totals", () => {
  const failed = parseTerminalUsageEvidence(failureUsage({
    auxiliaryProviderUsage: [auxiliaryUsage()],
  }));
  expect(failed.auxiliaryProviderUsage?.[0]).toMatchObject({
    status: "UNSETTLED", terminationKind: "MODEL_OUTCOME_UNKNOWN",
    inputTokens: "7", outputTokens: "3", includedInRunTotals: false,
  });
  expect(failed.inputTokens).toBe("7");
  const queued = parseTerminalUsageEvidence(failureUsage({
    auxiliaryProviderUsage: [auxiliaryUsage({
      status: "QUEUED", providerCalls: 0, unsettledProviderCalls: 0,
      inputTokens: "0", outputTokens: "0", inputTokensReported: false, outputTokensReported: false,
      terminationKind: "UNOBSERVED", failureCode: "",
    })],
  }));
  expect(queued.auxiliaryProviderUsage?.[0]).toMatchObject({
    status: "QUEUED", providerCalls: 0, terminationKind: "UNOBSERVED", includedInRunTotals: false,
  });
});
