import { describe, expect, test } from "bun:test";
import type { TerminalUsageProjection } from "../../product/clients/typescript/src/index.js";
import { RuntimeModelUsage, terminalProviderPerformance, terminalUsage } from "./app_protocol_usage.js";

const fallback = {
  inputTokens: 120,
  outputTokens: 30,
  inputComplete: true,
  outputComplete: true,
  responses: 2,
};

function callUsage(input: string, output: string, started = true) {
  return {
    inputTokens: input, outputTokens: output,
    inputTokensReported: "true", outputTokensReported: "true", costReported: "true",
    usageComplete: "true", modelCallStarted: String(started),
  };
}

function originalCalls(): RuntimeModelUsage {
  const calls = new RuntimeModelUsage();
  calls.observe("call-one", callUsage("100", "20"));
  calls.observe("call-two", callUsage("20", "10"));
  return calls;
}

function terminal(input = "22", output = "5", cost = "0.05"): TerminalUsageProjection {
  return { inputTokens: input, outputTokens: output, cost, inputTokensReported: true,
    outputTokensReported: true, costReported: true, complete: true };
}

describe("App Protocol terminal usage evidence", () => {
  test("preserves Provider-neutral cache and reasoning facts", () => {
    const projected: TerminalUsageProjection = {
      inputTokens: "120",
      outputTokens: "30",
      cost: "0.0042",
      inputTokensReported: true,
      outputTokensReported: true,
      costReported: true,
      complete: true,
      cacheReadInputTokens: "90",
      cacheWriteInputTokens: "0",
      reasoningOutputTokens: "18",
      contextWindowTokens: "1000000",
      contextWindowMode: "SHARED",
      promptCacheMode: "AUTOMATIC_PREFIX",
      cacheReadInputTokensReported: true,
      cacheWriteInputTokensReported: false,
      reasoningOutputTokensReported: true,
      latestCallSettled: true,
      latestInputTokens: "80",
      latestCacheReadInputTokens: "70",
      latestCacheWriteInputTokens: "0",
      latestOutputTokens: "20",
      latestReasoningOutputTokens: "12",
      latestInputTokensReported: true,
      latestCacheReadInputTokensReported: true,
      latestCacheWriteInputTokensReported: false,
      latestOutputTokensReported: true,
      latestReasoningOutputTokensReported: true,
      providerCalls: 2,
      unsettledProviderCalls: 0,
      requestTransitions: 1,
      appendOnlyRequestTransitions: 1,
      requestShapeChanges: 0,
      requestShapeChangeReasons: [],
    };

    expect(terminalUsage(projected, { eventProjectionComplete: true, logicalModelCalls: 2 }, originalCalls())).toEqual({
      inputTokens: 120,
      cachedInputTokens: 90,
      outputTokens: 30,
      reasoningTokens: 18,
      cost: "0.0042",
      inputTokensReported: true,
      cachedInputTokensReported: true,
      outputTokensReported: true,
      reasoningTokensReported: true,
      costReported: true,
      runtimeComplete: true,
      logicalModelCalls: 2,
    });
  });

  test("keeps missing Provider dimensions explicitly unreported", () => {
    expect(terminalUsage(undefined, {}, new RuntimeModelUsage(), fallback)).toEqual({
      inputTokens: 120,
      cachedInputTokens: 0,
      outputTokens: 30,
      reasoningTokens: 0,
      cost: "0",
      inputTokensReported: false,
      cachedInputTokensReported: false,
      outputTokensReported: false,
      reasoningTokensReported: false,
      costReported: false,
      runtimeComplete: false,
      logicalModelCalls: undefined,
    });
  });

  test("preserves authoritative Provider retry and latency evidence", () => {
    const projected = {
      inputTokens: "1",
      outputTokens: "1",
      cost: "0",
      inputTokensReported: true,
      outputTokensReported: true,
      costReported: false,
      complete: false,
      providerRetryAttempts: 2,
      providerRetryScheduledAttempts: 2,
      providerRetryBackoffMillis: "750",
      providerRetryFailureCodes: ["DEEPSEEK_HTTP_429"],
      firstEventP95Millis: 180,
      completionP95Millis: 940,
    } satisfies TerminalUsageProjection;

    expect(terminalProviderPerformance(projected)).toEqual({
      reported: true,
      retryAttempts: 2,
      retryScheduledAttempts: 2,
      retryBackoffMs: 750,
      retryFailureCodes: ["DEEPSEEK_HTTP_429"],
      firstEventP95Ms: 180,
      completionP95Ms: 940,
    });
    expect(terminalProviderPerformance(undefined)).toEqual({
      reported: false,
      retryAttempts: null,
      retryScheduledAttempts: null,
      retryBackoffMs: null,
      retryFailureCodes: [],
      firstEventP95Ms: null,
      completionP95Ms: null,
    });
  });

  test("rejects disagreement with a complete per-turn projection", () => {
    const projected = {
      inputTokens: "121",
      outputTokens: "30",
      cost: "0",
      inputTokensReported: true,
      outputTokensReported: true,
      costReported: false,
      complete: false,
    } satisfies TerminalUsageProjection;
    expect(() => terminalUsage(projected, { eventProjectionComplete: true, logicalModelCalls: 2 }, originalCalls()))
      .toThrow("disagrees with the complete model-call usage projection");
  });

  test("counts summary and main once without adding assistant response observations", () => {
    const calls = new RuntimeModelUsage();
    calls.observe("summary", callUsage("17", "3"));
    calls.observe("main", callUsage("5", "2"));
    const result = terminalUsage(terminal(),
      { eventProjectionComplete: true, logicalModelCalls: 2 }, calls, fallback);
    expect(result.inputTokens).toBe(22);
    expect(result.outputTokens).toBe(5);
    expect(result.cost).toBe("0.05");
    expect(result.logicalModelCalls).toBe(2);
  });

  test("counts one started logical call across physical retries and excludes refused entry", () => {
    const calls = new RuntimeModelUsage();
    calls.observe("retried-original", callUsage("22", "5"));
    calls.observe("source-refused", callUsage("0", "0", false));
    const result = terminalUsage(terminal(),
      { eventProjectionComplete: true, logicalModelCalls: 1 }, calls);
    expect(result.logicalModelCalls).toBe(1);
    expect(calls.snapshot().observedCalls).toBe(2);
  });

  test("rejects missing and duplicate original-call identities", () => {
    const calls = new RuntimeModelUsage();
    const fact = callUsage("17", "3");
    expect(() => calls.observe("", fact)).toThrow("one observation per original call");
    calls.observe("summary", fact);
    expect(() => calls.observe("summary", fact)).toThrow("one observation per original call");
    expect(calls.snapshot().inputTokens).toBe(17);
  });

  test("rejects malformed usage and inconsistent completeness before changing the projection", () => {
    const calls = new RuntimeModelUsage();
    for (const changed of [
      { inputTokens: "01" }, { outputTokens: 2 },
      { modelCallStarted: true }, { inputTokensReported: "false" },
    ]) {
      expect(() => calls.observe("invalid", { ...callUsage("5", "2"), ...changed }))
        .toThrow();
    }
    expect(calls.snapshot().observedCalls).toBe(0);
  });

  test("rejects an unsafe cross-call token sum without retaining half an observation", () => {
    const calls = new RuntimeModelUsage();
    calls.observe("large", callUsage(String(Number.MAX_SAFE_INTEGER), "0"));
    expect(() => calls.observe("overflow", callUsage("1", "0")))
      .toThrow("sum exceeds the exact JavaScript integer range");
    expect(calls.snapshot().observedCalls).toBe(1);
    expect(calls.snapshot().inputTokens).toBe(Number.MAX_SAFE_INTEGER);
  });

  test("rejects promotion of unreported zero-call usage and allows conservative terminal flags", () => {
    const unknown = new RuntimeModelUsage();
    unknown.observe("unreported", {
      ...callUsage("0", "0"), inputTokensReported: "false", outputTokensReported: "false",
      costReported: "false", usageComplete: "false",
    });
    expect(() => terminalUsage(terminal("0", "0", "0"),
      { eventProjectionComplete: true, logicalModelCalls: 1 }, unknown)).toThrow("promotes an unreported");
    const known = new RuntimeModelUsage();
    known.observe("known", callUsage("0", "0"));
    const conservative = { ...terminal("0", "0", "0"), inputTokensReported: false,
      outputTokensReported: false, costReported: false, complete: false };
    expect(terminalUsage(conservative,
      { eventProjectionComplete: true, logicalModelCalls: 1 }, known).runtimeComplete).toBe(false);
  });

  test("rejects missing complete usage and wrong logical-call counts", () => {
    expect(() => terminalUsage(terminal(),
      { eventProjectionComplete: true, logicalModelCalls: 2 }, new RuntimeModelUsage()))
      .toThrow("cumulative usage disagrees");
    const calls = new RuntimeModelUsage();
    calls.observe("call", callUsage("22", "5"));
    expect(() => terminalUsage(terminal(),
      { eventProjectionComplete: true, logicalModelCalls: 2 }, calls)).toThrow("logicalModelCalls disagrees");
    for (const count of [-1, "1", 1.5, Number.MAX_SAFE_INTEGER + 1]) {
      expect(() => terminalUsage(terminal(),
        { eventProjectionComplete: false, logicalModelCalls: count }, calls)).toThrow("exact non-negative integer");
    }
  });

  test("retains authoritative totals and count when event retention is incomplete", () => {
    const calls = new RuntimeModelUsage();
    calls.observe("main", callUsage("5", "2"));
    const result = terminalUsage(terminal(),
      { eventProjectionComplete: false, logicalModelCalls: 2 }, calls);
    expect(result.inputTokens).toBe(22);
    expect(result.outputTokens).toBe(5);
    expect(result.cost).toBe("0.05");
    expect(result.logicalModelCalls).toBe(2);
  });

  test("keeps a cold terminal without an original-call count explicitly unreported", () => {
    const result = terminalUsage(terminal(), { eventProjectionComplete: false }, new RuntimeModelUsage());
    expect(result.inputTokens).toBe(22);
    expect(result.cost).toBe("0.05");
    expect(result.logicalModelCalls).toBeUndefined();
  });

  test("accepts an authoritative zero-call terminal without inventing an observation", () => {
    const result = terminalUsage(terminal("0", "0", "0"),
      { eventProjectionComplete: true, logicalModelCalls: 0 }, new RuntimeModelUsage());
    expect(result.logicalModelCalls).toBe(0);
  });

  test("preserves known call subtotals without promoting an absent terminal to a complete bill", () => {
    const calls = new RuntimeModelUsage();
    calls.observe("summary", callUsage("17", "3"));
    const result = terminalUsage(undefined, {}, calls, fallback);
    expect(result.inputTokens).toBe(17);
    expect(result.cost).toBe("0");
    expect(result.inputTokensReported).toBe(false);
    expect(result.costReported).toBe(false);
    expect(result.logicalModelCalls).toBeUndefined();
  });

});
