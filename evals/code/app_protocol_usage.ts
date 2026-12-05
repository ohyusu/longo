import type { JsonValue } from "../../product/clients/protocol/generated/app-protocol.js";
import type { TerminalUsageProjection } from "../../product/clients/typescript/src/index.js";

export interface RuntimeUsageFallback {
  inputTokens: number;
  outputTokens: number;
  inputComplete: boolean;
  outputComplete: boolean;
  responses: number;
}

export interface FinalUsage {
  readonly inputTokens: number;
  readonly cachedInputTokens: number;
  readonly outputTokens: number;
  readonly reasoningTokens: number;
  readonly cost: string;
  readonly inputTokensReported: boolean;
  readonly cachedInputTokensReported: boolean;
  readonly outputTokensReported: boolean;
  readonly reasoningTokensReported: boolean;
  readonly costReported: boolean;
  readonly runtimeComplete: boolean;
  readonly logicalModelCalls: number | undefined;
}

export interface ProviderPerformance {
  readonly reported: boolean;
  readonly retryAttempts: number | null;
  readonly retryScheduledAttempts: number | null;
  /** Sum of planned waits, not measured time spent waiting. */
  readonly retryBackoffMs: number | null;
  readonly retryFailureCodes: readonly string[];
  readonly firstEventP95Ms: number | null;
  readonly completionP95Ms: number | null;
}

export function terminalProviderPerformance(
  projected: TerminalUsageProjection | undefined,
): ProviderPerformance {
  if (projected?.providerRetryAttempts === undefined
    || projected.providerRetryScheduledAttempts === undefined
    || projected.providerRetryBackoffMillis === undefined
    || projected.providerRetryFailureCodes === undefined) {
    return Object.freeze({
      reported: false,
      retryAttempts: null,
      retryScheduledAttempts: null,
      retryBackoffMs: null,
      retryFailureCodes: Object.freeze([]),
      firstEventP95Ms: null,
      completionP95Ms: null,
    });
  }
  return Object.freeze({
    reported: true,
    retryAttempts: projected.providerRetryAttempts,
    retryScheduledAttempts: projected.providerRetryScheduledAttempts,
    retryBackoffMs: safeDecimalInteger(
      projected.providerRetryBackoffMillis,
      "terminal Provider retry backoff",
    ),
    retryFailureCodes: Object.freeze([...projected.providerRetryFailureCodes]),
    firstEventP95Ms: projected.firstEventP95Millis ?? null,
    completionP95Ms: projected.completionP95Millis ?? null,
  });
}

/** One immutable original-call usage fact, independent of assistant response text. */
interface ModelCallUsage {
  readonly inputTokens: number;
  readonly outputTokens: number;
  readonly modelCallStarted: boolean;
  readonly inputReported: boolean;
  readonly outputReported: boolean;
  readonly costReported: boolean;
}

/** Accumulates exact original-call observations without counting replay twice. */
export class RuntimeModelUsage {
  private readonly callIds = new Set<string>();
  private input = 0;
  private output = 0;
  private started = 0;
  private inputReported = true;
  private outputReported = true;
  private costReported = true;

  observe(callId: string, data: Readonly<Record<string, JsonValue>>): void {
    if (!callId || this.callIds.has(callId)) {
      throw new Error("Runtime model usage requires one observation per original call");
    }
    const inputTokens = usageInteger(data.inputTokens, "model usage inputTokens");
    const outputTokens = usageInteger(data.outputTokens, "model usage outputTokens");
    const inputReported = usageBoolean(data.inputTokensReported, "inputTokensReported");
    const outputReported = usageBoolean(data.outputTokensReported, "outputTokensReported");
    const costReported = usageBoolean(data.costReported, "costReported");
    const complete = usageBoolean(data.usageComplete, "usageComplete");
    if (complete !== (inputReported && outputReported && costReported)) {
      throw new Error("Runtime model usage completeness is inconsistent");
    }
    const fact: ModelCallUsage = {
      inputTokens,
      outputTokens,
      modelCallStarted: usageBoolean(data.modelCallStarted, "modelCallStarted"),
      inputReported,
      outputReported,
      costReported,
    };
    const nextInput = exactSum(this.input, fact.inputTokens);
    const nextOutput = exactSum(this.output, fact.outputTokens);
    this.callIds.add(callId);
    this.input = nextInput;
    this.output = nextOutput;
    this.started += fact.modelCallStarted ? 1 : 0;
    this.inputReported &&= fact.inputReported;
    this.outputReported &&= fact.outputReported;
    this.costReported &&= fact.costReported;
  }

  snapshot(): Readonly<{
    inputTokens: number; outputTokens: number;
    logicalModelCalls: number; observedCalls: number;
    inputReported: boolean; outputReported: boolean; costReported: boolean;
  }> {
    return Object.freeze({
      inputTokens: this.input,
      outputTokens: this.output,
      logicalModelCalls: this.started,
      observedCalls: this.callIds.size,
      inputReported: this.inputReported,
      outputReported: this.outputReported,
      costReported: this.costReported,
    });
  }
}

/** Maps authoritative terminal facts and checks the independent original-call projection. */
export function terminalUsage(
  projected: TerminalUsageProjection | undefined,
  terminalData: Readonly<Record<string, JsonValue>>,
  observed: RuntimeModelUsage,
  fallback?: RuntimeUsageFallback,
): FinalUsage {
  const calls = observed.snapshot();
  if (projected === undefined) return fallbackUsage(calls, fallback);

  const inputTokens = safeDecimalInteger(projected.inputTokens, "terminal inputTokens");
  const cachedInputTokens = projected.cacheReadInputTokens === undefined
    ? 0
    : safeDecimalInteger(projected.cacheReadInputTokens, "terminal cached inputTokens");
  const outputTokens = safeDecimalInteger(projected.outputTokens, "terminal outputTokens");
  const reasoningTokens = projected.reasoningOutputTokens === undefined
    ? 0
    : safeDecimalInteger(projected.reasoningOutputTokens, "terminal reasoning tokens");
  const logicalModelCalls = terminalData.logicalModelCalls;
  if (logicalModelCalls !== undefined
    && (typeof logicalModelCalls !== "number" || !Number.isSafeInteger(logicalModelCalls)
      || logicalModelCalls < 0)) {
    throw new Error("Terminal logicalModelCalls must be an exact non-negative integer");
  }
  if (terminalData.eventProjectionComplete === true) {
    if (projected.inputTokensReported && !calls.inputReported
      || projected.outputTokensReported && !calls.outputReported
      || projected.costReported && !calls.costReported) {
      throw new Error("Terminal usage promotes an unreported model-call dimension");
    }
    if (inputTokens !== calls.inputTokens || outputTokens !== calls.outputTokens) {
      throw new Error("Terminal cumulative usage disagrees with the complete model-call usage projection");
    }
    if (logicalModelCalls !== undefined && logicalModelCalls !== calls.logicalModelCalls) {
      throw new Error("Terminal logicalModelCalls disagrees with the complete model-call usage projection");
    }
  }
  return {
    inputTokens,
    cachedInputTokens,
    outputTokens,
    reasoningTokens,
    cost: projected.cost,
    inputTokensReported: projected.inputTokensReported,
    cachedInputTokensReported: projected.cacheReadInputTokensReported ?? false,
    outputTokensReported: projected.outputTokensReported,
    reasoningTokensReported: projected.reasoningOutputTokensReported ?? false,
    costReported: projected.costReported,
    runtimeComplete: projected.complete,
    logicalModelCalls,
  };
}

function fallbackUsage(
  calls: ReturnType<RuntimeModelUsage["snapshot"]>, fallback?: RuntimeUsageFallback,
): FinalUsage {
  // Without a terminal receipt these numbers are known subtotals, never a complete Run bill.
  // Response observations overlap original-call facts and must not be added to them.
  return {
    inputTokens: calls.observedCalls > 0 ? calls.inputTokens : fallback?.inputTokens ?? 0,
    cachedInputTokens: 0,
    outputTokens: calls.observedCalls > 0 ? calls.outputTokens : fallback?.outputTokens ?? 0,
    reasoningTokens: 0,
    cost: "0",
    inputTokensReported: false,
    cachedInputTokensReported: false,
    outputTokensReported: false,
    reasoningTokensReported: false,
    costReported: false,
    runtimeComplete: false,
    logicalModelCalls: undefined,
  };
}

function usageInteger(value: JsonValue | undefined, name: string): number {
  if (typeof value !== "string") throw new Error(`${name} must be an exact decimal string`);
  return safeDecimalInteger(value, name);
}

function usageBoolean(value: JsonValue | undefined, name: string): boolean {
  if (value !== "true" && value !== "false") throw new Error(`Invalid model usage ${name}`);
  return value === "true";
}

function exactSum(left: number, right: number): number {
  const sum = left + right;
  if (!Number.isSafeInteger(sum)) throw new Error("Model usage sum exceeds the exact JavaScript integer range");
  return sum;
}

function safeDecimalInteger(value: string, name: string): number {
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed < 0 || String(parsed) !== value) {
    throw new Error(`${name} exceeds the exact JavaScript integer range`);
  }
  return parsed;
}
