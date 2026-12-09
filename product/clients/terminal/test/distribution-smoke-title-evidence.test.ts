import { expect, test } from "bun:test";
import { assertTerminal } from "../src/distribution-smoke-provider-evidence.js";
import { FIRST_FINAL, GENERATED_TITLE, MODEL } from "../src/distribution-smoke-scenario.js";

type Terminal = Parameters<typeof assertTerminal>[0];
type AuxiliaryUsage = NonNullable<NonNullable<Terminal["usage"]>["auxiliaryProviderUsage"]>[number];
const expectedTitleUsage = { inputTokens: "17", outputTokens: "5" };

// These are the ProductSessionTitleGenerator/SDK contract shapes. Telemetry
// counts a call when it settles, not when its HTTP request first arrives.
function titleUsage(status: AuxiliaryUsage["status"]): AuxiliaryUsage {
  const settled = status === "SETTLED";
  const unsettled = status === "UNSETTLED";
  return Object.freeze({
    purpose: "session-title",
    status,
    includedInRunTotals: false,
    modelId: status === "NOT_STARTED" || status === "QUEUED" ? "" : MODEL,
    providerCalls: settled || unsettled ? 1 : 0,
    settledProviderCalls: settled ? 1 : 0,
    unsettledProviderCalls: unsettled ? 1 : 0,
    inputTokens: settled ? "17" : unsettled ? "7" : "0",
    cacheReadInputTokens: "0",
    cacheWriteInputTokens: "0",
    outputTokens: settled ? "5" : unsettled ? "3" : "0",
    reasoningOutputTokens: "0",
    inputTokensReported: settled || unsettled,
    cacheReadInputTokensReported: false,
    cacheWriteInputTokensReported: false,
    outputTokensReported: settled || unsettled,
    reasoningOutputTokensReported: false,
    terminationKind: settled ? "COMPLETED" : unsettled ? "MODEL_OUTCOME_UNKNOWN" : "UNOBSERVED",
    failureCode: unsettled ? "TITLE_FAILURE" : "",
  });
}

function terminal(
  auxiliary: readonly AuxiliaryUsage[],
  inputTokens = "36",
  outputTokens = "9",
): Terminal {
  // Only the SDK terminal fields read by the real fixture assertion are
  // needed here. This is a contract-input unit test, not a bundled Java run.
  return Object.freeze({
    event: Object.freeze({
      type: "run/completed",
      data: Object.freeze({ status: "ANSWERED", reasonCode: "code.answered" }),
    }),
    finalText: FIRST_FINAL,
    usage: Object.freeze({
      inputTokens, outputTokens,
      inputTokensReported: true, outputTokensReported: true,
      auxiliaryProviderUsage: Object.freeze([...auxiliary]),
    }),
  }) as unknown as Terminal;
}

function verify(value: Terminal): void {
  assertTerminal(value, FIRST_FINAL, "36", "9", expectedTitleUsage);
}

test("accepts the completed task while its title fixture response remains gated", async () => {
  let releaseTitle!: () => void;
  let persistedTitle: string | undefined;
  const titleCompleted = new Promise<void>((resolve) => { releaseTitle = resolve; })
    .then(() => { persistedTitle = GENERATED_TITLE; });
  const snapshot = await Promise.resolve(terminal([titleUsage("IN_FLIGHT")]));
  try {
    expect(persistedTitle).toBeUndefined();
    expect(() => verify(snapshot)).not.toThrow();
  } finally {
    releaseTitle();
    await titleCompleted;
  }
  expect(persistedTitle).toBe(GENERATED_TITLE);
  expect(snapshot.usage?.auxiliaryProviderUsage?.[0]?.status).toBe("IN_FLIGHT");
  // Waiting for the title cannot retroactively turn the captured final into
  // a SETTLED usage snapshot. Reordering the old assertion is not a fix.
  expect(() => verify(snapshot)).not.toThrow();
});

for (const status of ["NOT_STARTED", "QUEUED", "IN_FLIGHT"] as const) {
  test(`retains a legal ${status} auxiliary snapshot outside the task totals`, () => {
    const snapshot = terminal([titleUsage(status)]);
    expect(() => verify(snapshot)).not.toThrow();
    expect(snapshot.usage?.inputTokens).toBe("36");
    expect(snapshot.usage?.outputTokens).toBe("9");
    expect(snapshot.usage?.auxiliaryProviderUsage?.[0]?.inputTokensReported).toBe(false);
  });
}

test("retains known UNSETTLED auxiliary usage without inventing zero or full usage", () => {
  const snapshot = terminal([titleUsage("UNSETTLED")]);
  expect(() => verify(snapshot)).not.toThrow();
  expect(snapshot.usage?.auxiliaryProviderUsage?.[0]).toMatchObject({
    status: "UNSETTLED", inputTokens: "7", outputTokens: "3",
    inputTokensReported: true, outputTokensReported: true,
  });
  expect(snapshot.usage?.inputTokens).toBe("36");
  expect(snapshot.usage?.outputTokens).toBe("9");
});

test("still verifies exact reported usage when the title has settled", () => {
  expect(() => verify(terminal([titleUsage("SETTLED")]))).not.toThrow();
  for (const fields of [
    { inputTokens: "16" }, { outputTokens: "4" },
    { inputTokensReported: false }, { outputTokensReported: false },
  ]) {
    expect(() => verify(terminal([{ ...titleUsage("SETTLED"), ...fields }]))).toThrow(
      "Session-title usage was not preserved independently",
    );
  }
});

test("requires auxiliary accounting and rejects inclusion in the task totals", () => {
  expect(() => verify(terminal([]))).toThrow("Session-title usage was not preserved independently");
  for (const status of ["QUEUED", "IN_FLIGHT", "UNSETTLED", "SETTLED"] as const) {
    const mixed = { ...titleUsage(status), includedInRunTotals: true } as unknown as AuxiliaryUsage;
    expect(() => verify(terminal([mixed]))).toThrow("Session-title usage was not preserved independently");
  }
  expect(() => verify(terminal([titleUsage("IN_FLIGHT")], "53", "14"))).toThrow(
    "Provider usage was not preserved",
  );
});
