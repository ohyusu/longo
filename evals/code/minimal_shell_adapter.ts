#!/usr/bin/env bun

import { createHash, createHmac, randomBytes } from "node:crypto";
import { open, readFile } from "node:fs/promises";
import process from "node:process";
import { MinimalOciShell } from "./minimal_oci_shell.js";
import { polybenchPrompt } from "./polybench_prompt.js";

const MAX_TURNS = 16;
const MAX_COMMAND_CHARACTERS = 16_384;
const MAX_TOOL_OUTPUT_BYTES = 65_536;
const MAX_RESPONSE_BYTES = 16 * 1_024 * 1_024;
// Match the Product Host's frozen default command ceiling. A shorter baseline
// timeout would turn mechanical policy into an artificial Candidate advantage.
const COMMAND_TIMEOUT_MILLISECONDS = 600_000;
const MODEL_TIMEOUT_MILLISECONDS = 300_000;

type JsonRecord = Record<string, unknown>;

interface Usage {
  inputTokens: number;
  cachedInputTokens: number;
  outputTokens: number;
  reasoningTokens: number;
  inputReported: boolean;
  cachedInputReported: boolean;
  outputReported: boolean;
  reasoningReported: boolean;
}

interface ToolCall {
  readonly id: string;
  readonly type: "function";
  readonly function: {
    readonly name: string;
    readonly arguments: string;
  };
}

interface StreamedToolCall {
  id: string;
  type: string;
  name: string;
  arguments: string;
}

class ProviderHttpError extends Error {
  constructor(readonly status: number) {
    super(`Provider request failed with HTTP ${status}`);
    this.name = "ProviderHttpError";
  }
}

const runId = requiredEnvironment("HARNESSBENCH_RUN_ID");
const taskId = requiredEnvironment("HARNESSBENCH_TASK_ID");
const workspace = requiredEnvironment("HARNESSBENCH_WORKSPACE");
const promptFile = requiredEnvironment("HARNESSBENCH_PROMPT_FILE");
const trajectoryFile = requiredEnvironment("HARNESSBENCH_TRAJECTORY_FILE");
const model = requiredEnvironment("HARNESSBENCH_MODEL_ID");
const apiKey = requiredEnvironment("DEEPSEEK_API_KEY");
const prompt = await readFile(promptFile, "utf8");
if (prompt.trim().length === 0) throw new Error("HarnessBench prompt is empty");

const trajectory = await open(trajectoryFile, "wx", 0o600);
const trajectoryClockStarted = performance.now();
const toolInputFingerprintKey = randomBytes(32);
let sequence = 0;
let writeTail: Promise<void> = Promise.resolve();
let terminalRecorded = false;
const total: Usage = {
  inputTokens: 0,
  cachedInputTokens: 0,
  outputTokens: 0,
  reasoningTokens: 0,
  inputReported: true,
  cachedInputReported: true,
  outputReported: true,
  reasoningReported: true,
};
let requestCount = 0;
let responseCount = 0;
const providerFirstEventDurations: number[] = [];
const providerCompletionDurations: number[] = [];
let ociShell: MinimalOciShell | undefined;

function record(type: string, values: Readonly<JsonRecord> = {}): void {
  const elapsedMs = elapsedMilliseconds();
  const line = JSON.stringify({
    schemaVersion: 1,
    sequence: ++sequence,
    runId,
    type,
    timestamp: new Date().toISOString(),
    elapsedMs,
    ...(type === "run.completed" || type === "run.failed" ? { runtimeTerminalElapsedMs: elapsedMs } : {}),
    ...values,
  });
  writeTail = writeTail.then(async () => trajectory.write(`${line}\n`).then(() => undefined));
}

function elapsedMilliseconds(): number {
  return Math.max(0, Math.round(performance.now() - trajectoryClockStarted));
}

record("run.started", {
  taskId,
  harness: requiredEnvironment("HARNESSBENCH_HARNESS_ID"),
  harnessRevision: requiredEnvironment("HARNESSBENCH_HARNESS_REVISION"),
  variant: requiredEnvironment("HARNESSBENCH_VARIANT"),
  executionProfile: requiredEnvironment("HARNESSBENCH_EXECUTION_PROFILE"),
  networkPolicy: requiredEnvironment("HARNESSBENCH_NETWORK_POLICY"),
  promptSha256: createHash("sha256").update(prompt, "utf8").digest("hex"),
  modelProfile: {
    provider: "deepseek",
    model,
    reasoningEffort: reasoningEffort(),
  },
});

try {
  ociShell = await MinimalOciShell.fromEnvironment(workspace);
  const messages: JsonRecord[] = [
    {
      role: "system",
      content: [
        "You are a coding agent operating in the current workspace.",
        "Solve the user's task completely and verify it.",
        "Use the shell tool to inspect and edit files and run tests.",
        "When the task is complete, respond with a concise summary.",
      ].join(" "),
    },
    { role: "user", content: polybenchPrompt(prompt) },
  ];
  let finalText = "";
  for (let turn = 1; turn <= MAX_TURNS; turn++) {
    requestCount++;
    record("model.request", { turn });
    const response = await callModel(messages);
    accumulateUsage(response.usage);
    record("model.response", {
      turn,
      inputTokens: response.usage.inputTokens,
      outputTokens: response.usage.outputTokens,
      inputTokensReported: response.usage.inputReported,
      outputTokensReported: response.usage.outputReported,
      ...(response.firstModelOutputElapsedMs === undefined
        ? {}
        : { firstModelOutputElapsedMs: response.firstModelOutputElapsedMs }),
    });
    messages.push(response.message);
    if (response.toolCalls.length === 0) {
      finalText = typeof response.message.content === "string"
        ? response.message.content
        : "";
      break;
    }
    for (const toolCall of response.toolCalls) {
      const trajectoryToolCallId = boundedToolCallIdentity(toolCall.id);
      const inputSha256 = createHash("sha256")
        .update(toolCall.function.arguments, "utf8")
        .digest("hex");
      record("tool.started", {
        turn,
        toolCallId: trajectoryToolCallId,
        tool: "shell",
        inputKind: "JSON",
        inputCharacters: toolCall.function.arguments.length,
        inputFingerprint: createHmac("sha256", toolInputFingerprintKey)
          .update(inputSha256, "ascii")
          .digest("hex"),
      });
      const result = await executeTool(toolCall);
      record("tool.finished", {
        turn,
        toolCallId: trajectoryToolCallId,
        tool: "shell",
        outcome: result.outcome,
      });
      messages.push({
        role: "tool",
        tool_call_id: toolCall.id,
        content: result.content,
      });
    }
  }
  if (finalText.length === 0) {
    throw new Error(`Minimal baseline exceeded ${MAX_TURNS} model turns`);
  }
  recordUsage();
  terminalRecorded = true;
  record("run.completed", {
    providerPerformance: providerPerformance(),
    finalTextSha256: createHash("sha256").update(finalText, "utf8").digest("hex"),
    usageComplete: false,
    providerUsageComplete: total.inputReported && total.outputReported,
  });
} catch (cause) {
  if (!terminalRecorded) {
    recordUsage();
    terminalRecorded = true;
    record("run.failed", {
      providerPerformance: providerPerformance(),
      reasonCode: "minimal-baseline.failed",
      explanation: boundedMessage(cause),
      ...(cause instanceof ProviderHttpError ? { providerHttpStatus: cause.status } : {}),
      usageComplete: false,
    });
  }
  process.stderr.write(`HarnessBench minimal shell baseline failed: ${boundedMessage(cause)}\n`);
  process.exitCode = 1;
} finally {
  await writeTail;
  await trajectory.close();
}

async function callModel(messages: readonly JsonRecord[]): Promise<{
  readonly message: JsonRecord;
  readonly toolCalls: readonly ToolCall[];
  readonly usage: Usage;
  readonly firstModelOutputElapsedMs?: number;
}> {
  const requestStartedElapsedMs = elapsedMilliseconds();
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), MODEL_TIMEOUT_MILLISECONDS);
  try {
    const response = await fetch(modelEndpoint(), {
      method: "POST",
      headers: {
        authorization: `Bearer ${apiKey}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({
        model,
        messages,
        tools: [shellTool()],
        max_tokens: maximumOutputTokens(),
        reasoning_effort: reasoningEffort(),
        thinking: { type: "enabled" },
        stream: true,
        stream_options: { include_usage: true },
      }),
      signal: controller.signal,
    });
    if (!response.ok) {
      await readBoundedResponseBytes(response, MAX_RESPONSE_BYTES);
      throw new ProviderHttpError(response.status);
    }
    if (response.body === null) throw new Error("Provider returned an empty SSE body");
    const streamed = await readStreamedResponse(response.body, requestStartedElapsedMs);
    if (!Number.isSafeInteger(streamed.providerFirstEventMs)
        || !Number.isSafeInteger(streamed.providerCompletionMs)) {
      throw new Error("Provider stream timing is not a safe integer");
    }
    providerFirstEventDurations.push(streamed.providerFirstEventMs);
    providerCompletionDurations.push(streamed.providerCompletionMs);
    return streamed;
  } catch (cause) {
    if (controller.signal.aborted) throw new Error("Provider request timed out");
    throw cause;
  } finally {
    clearTimeout(timeout);
  }
}

async function readStreamedResponse(
  stream: ReadableStream<Uint8Array>,
  requestStartedElapsedMs: number,
): Promise<{
  readonly message: JsonRecord;
  readonly toolCalls: readonly ToolCall[];
  readonly usage: Usage;
  readonly firstModelOutputElapsedMs?: number;
  readonly providerFirstEventMs: number;
  readonly providerCompletionMs: number;
}> {
  const reader = stream.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  const content: string[] = [];
  const reasoning: string[] = [];
  const toolCalls = new Map<number, StreamedToolCall>();
  let reasoningObserved = false;
  let usage: Usage = parseUsage(undefined);
  let usageObserved = false;
  let firstModelOutputElapsedMs: number | undefined;
  let providerFirstEventMs: number | undefined;
  let finishReason: string | undefined;
  let sawDone = false;
  let buffer = "";
  let totalBytes = 0;
  try {
    for (;;) {
      const item = await reader.read();
      if (item.done) {
        buffer += decoder.decode();
        break;
      }
      totalBytes += item.value.byteLength;
      if (totalBytes > MAX_RESPONSE_BYTES) {
        await reader.cancel("Provider response exceeds 16 MiB").catch(() => undefined);
        throw new Error("Provider response exceeds 16 MiB");
      }
      buffer += decoder.decode(item.value, { stream: true });
      buffer = consumeSseEvents(buffer, observeSseData);
    }
    buffer = consumeSseEvents(buffer, observeSseData);
    if (buffer.trim().length > 0) throw new Error("Provider returned an unterminated SSE event");
  } catch (cause) {
    await reader.cancel().catch(() => undefined);
    throw cause;
  } finally {
    reader.releaseLock();
  }
  if (!sawDone) throw new Error("Provider SSE ended before [DONE]");
  if (providerFirstEventMs === undefined) throw new Error("Provider SSE contained no data event");
  if (finishReason !== "stop" && finishReason !== "tool_calls") {
    throw new Error("Provider SSE did not settle with stop or tool_calls");
  }
  const assembledCalls = [...toolCalls.entries()]
    .sort(([left], [right]) => left - right)
    .map(([index, call], position) => {
      if (index !== position) throw new Error("Provider Tool call indices must be contiguous");
      return {
        id: call.id,
        type: call.type,
        function: { name: call.name, arguments: call.arguments },
      };
    });
  const parsedCalls = parseToolCalls(assembledCalls);
  if (finishReason === "tool_calls" && parsedCalls.length === 0) {
    throw new Error("Provider settled tool_calls without a Tool call");
  }
  if (finishReason === "stop" && parsedCalls.length > 0) {
    throw new Error("Provider returned Tool calls without the tool_calls finish reason");
  }
  const message: JsonRecord = {
    role: "assistant",
    content: content.length === 0 ? null : content.join(""),
    ...(reasoningObserved ? { reasoning_content: reasoning.join("") } : {}),
    ...(parsedCalls.length === 0 ? {} : { tool_calls: parsedCalls }),
  };
  return {
    message,
    toolCalls: parsedCalls,
    usage,
    providerFirstEventMs,
    providerCompletionMs: Math.max(0, elapsedMilliseconds() - requestStartedElapsedMs),
    ...(firstModelOutputElapsedMs === undefined ? {} : { firstModelOutputElapsedMs }),
  };

  function observeSseData(data: string): void {
    providerFirstEventMs ??= Math.max(0, elapsedMilliseconds() - requestStartedElapsedMs);
    if (data === "[DONE]") {
      sawDone = true;
      return;
    }
    if (sawDone) throw new Error("Provider emitted data after [DONE]");
    const chunk = recordValue(strictJson(data), "SSE chunk");
    if (chunk.error !== undefined && chunk.error !== null) {
      throw new Error("Provider returned an SSE error");
    }
    if (chunk.usage !== undefined && chunk.usage !== null) {
      if (usageObserved) throw new Error("Provider emitted usage more than once");
      usageObserved = true;
      usage = parseUsage(chunk.usage);
    }
    const choices = arrayValue(chunk.choices, "choices");
    if (choices.length === 0) return;
    if (choices.length !== 1) throw new Error("Provider must stream exactly one choice");
    const choice = recordValue(choices[0], "choice");
    if (typeof choice.finish_reason === "string") {
      if (finishReason !== undefined && finishReason !== choice.finish_reason) {
        throw new Error("Provider changed its finish reason");
      }
      finishReason = choice.finish_reason;
    } else if (choice.finish_reason !== undefined && choice.finish_reason !== null) {
      throw new Error("Provider finish_reason must be text or null");
    }
    const delta = recordValue(choice.delta, "choice.delta");
    let visibleOutput = false;
    if (typeof delta.content === "string") {
      content.push(delta.content);
      visibleOutput ||= delta.content.length > 0;
    } else if (delta.content !== undefined && delta.content !== null) {
      throw new Error("Provider content delta must be text or null");
    }
    if (typeof delta.reasoning_content === "string") {
      reasoningObserved = true;
      reasoning.push(delta.reasoning_content);
      visibleOutput ||= delta.reasoning_content.length > 0;
    } else if (delta.reasoning_content !== undefined && delta.reasoning_content !== null) {
      throw new Error("Provider reasoning delta must be text or null");
    }
    if (delta.tool_calls !== undefined && delta.tool_calls !== null) {
      const fragments = arrayValue(delta.tool_calls, "delta.tool_calls");
      if (fragments.length > 8) throw new Error("Provider returned more than eight Tool fragments");
      for (const candidate of fragments) {
        const fragment = recordValue(candidate, "Tool call delta");
        const index = nonNegativeInteger(fragment.index);
        if (index === undefined || index >= 8) throw new Error("Tool call delta has an invalid index");
        const call = toolCalls.get(index) ?? { id: "", type: "", name: "", arguments: "" };
        if (typeof fragment.id === "string") call.id += fragment.id;
        else if (fragment.id !== undefined && fragment.id !== null) throw new Error("Tool call id delta must be text");
        if (typeof fragment.type === "string") call.type += fragment.type;
        else if (fragment.type !== undefined && fragment.type !== null) throw new Error("Tool call type delta must be text");
        if (fragment.function !== undefined && fragment.function !== null) {
          const fn = recordValue(fragment.function, "Tool function delta");
          if (typeof fn.name === "string") call.name += fn.name;
          else if (fn.name !== undefined && fn.name !== null) throw new Error("Tool name delta must be text");
          if (typeof fn.arguments === "string") call.arguments += fn.arguments;
          else if (fn.arguments !== undefined && fn.arguments !== null) throw new Error("Tool arguments delta must be text");
        }
        toolCalls.set(index, call);
      }
      visibleOutput ||= fragments.length > 0;
    }
    if (visibleOutput && firstModelOutputElapsedMs === undefined) {
      firstModelOutputElapsedMs = elapsedMilliseconds();
    }
  }
}

function consumeSseEvents(buffer: string, observe: (data: string) => void): string {
  for (;;) {
    // Keep CRLF indivisible while accepting all three SSE line endings.
    const match = /(?:\r\n|\r(?!\n)|\n){2}/u.exec(buffer);
    if (match === null) return buffer;
    const rawEvent = buffer.slice(0, match.index);
    buffer = buffer.slice(match.index + match[0].length);
    const data = rawEvent.split(/\r\n|\r|\n/u)
      .filter((line) => line === "data" || line.startsWith("data:"))
      .map((line) => line === "data" ? "" : line.slice(5).replace(/^ /u, ""));
    if (data.length > 0) observe(data.join("\n"));
  }
}

async function readBoundedResponseBytes(response: Response, maximumBytes: number): Promise<Uint8Array> {
  if (response.body === null) return new Uint8Array();
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      totalBytes += value.byteLength;
      if (totalBytes > maximumBytes) {
        await reader.cancel("Provider response exceeds 16 MiB").catch(() => undefined);
        throw new Error("Provider response exceeds 16 MiB");
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const bytes = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return bytes;
}

function shellTool(): JsonRecord {
  return {
    type: "function",
    function: {
      name: "shell",
      description: "Run one shell command in the current workspace and return bounded output.",
      parameters: {
        type: "object",
        properties: {
          command: { type: "string", description: "Shell command to execute." },
        },
        required: ["command"],
        additionalProperties: false,
      },
    },
  };
}

function boundedToolCallIdentity(providerIdentity: string): string {
  return `call_${createHash("sha256").update(providerIdentity, "utf8").digest("hex")}`;
}

function providerPerformance(): Readonly<Record<string, unknown>> {
  const firstEventP95Ms = nearestRank(providerFirstEventDurations, 95);
  const completionP95Ms = nearestRank(providerCompletionDurations, 95);
  if ((firstEventP95Ms !== null && typeof firstEventP95Ms !== "number")
      || (completionP95Ms !== null && typeof completionP95Ms !== "number")) {
    throw new Error("Provider performance aggregation produced an invalid value");
  }
  return Object.freeze({
    reported: true,
    retryAttempts: 0,
    retryScheduledAttempts: 0,
    retryBackoffMs: 0,
    retryFailureCodes: Object.freeze([]),
    firstEventP95Ms,
    completionP95Ms,
  });
}

function nearestRank(values: readonly number[], percentile: number): number | null {
  if (values.length === 0) return null;
  const ordered = [...values].sort((left, right) => left - right);
  const index = Math.max(0, Math.ceil(percentile * ordered.length / 100) - 1);
  return ordered[index] ?? null;
}

async function executeTool(toolCall: ToolCall): Promise<{
  readonly outcome: "SUCCEEDED" | "KNOWN_FAILURE";
  readonly content: string;
}> {
  if (toolCall.function.name !== "shell") {
    return { outcome: "KNOWN_FAILURE", content: "Unknown tool." };
  }
  let parsed: unknown;
  try {
    parsed = strictJson(toolCall.function.arguments);
  } catch {
    return { outcome: "KNOWN_FAILURE", content: "Tool arguments are not valid JSON." };
  }
  const argumentsValue = recordValue(parsed, "shell arguments");
  if (Object.keys(argumentsValue).some((key) => key !== "command")
      || typeof argumentsValue.command !== "string"
      || argumentsValue.command.length === 0
      || argumentsValue.command.length > MAX_COMMAND_CHARACTERS
      || /[\0]/u.test(argumentsValue.command)) {
    return { outcome: "KNOWN_FAILURE", content: "Shell command is invalid or exceeds its bound." };
  }
  if (ociShell !== undefined) {
    const result = await ociShell.run(
      argumentsValue.command,
      COMMAND_TIMEOUT_MILLISECONDS,
      MAX_TOOL_OUTPUT_BYTES,
    );
    return {
      outcome: result.exitCode === 0 && !result.timedOut ? "SUCCEEDED" : "KNOWN_FAILURE",
      content: JSON.stringify(result),
    };
  }
  const child = Bun.spawn(["/bin/sh", "-lc", argumentsValue.command], {
        cwd: workspace,
        env: toolEnvironment(),
        stdin: "ignore",
        stdout: "pipe",
        stderr: "pipe",
      });
  let timedOut = false;
  const timeout = setTimeout(() => {
      timedOut = true;
      child.kill("SIGKILL");
    }, COMMAND_TIMEOUT_MILLISECONDS);
  try {
    const [exitCode, stdout, stderr] = await Promise.all([
      child.exited,
      readBounded(child.stdout, MAX_TOOL_OUTPUT_BYTES),
      readBounded(child.stderr, MAX_TOOL_OUTPUT_BYTES),
    ]);
    const content = JSON.stringify({
      exitCode,
      timedOut,
      stdout: stdout.text,
      stderr: stderr.text,
      stdoutTruncated: stdout.truncated,
      stderrTruncated: stderr.truncated,
    });
    return {
      outcome: exitCode === 0 && !timedOut ? "SUCCEEDED" : "KNOWN_FAILURE",
      content,
    };
  } catch (cause) {
    try { child.kill("SIGKILL"); } catch { /* It may already have exited. */ }
    // Keep the original read/wait failure primary and retain the deadline until exit.
    await child.exited.catch(() => undefined);
    throw cause;
  } finally {
    clearTimeout(timeout);
  }
}

async function readBounded(
  stream: ReadableStream<Uint8Array>,
  maximumBytes: number,
): Promise<{ readonly text: string; readonly truncated: boolean }> {
  const reader = stream.getReader();
  const retained: Uint8Array[] = [];
  let retainedBytes = 0;
  let totalBytes = 0;
  try {
    for (;;) {
      const item = await reader.read();
      if (item.done) break;
      totalBytes += item.value.byteLength;
      if (retainedBytes < maximumBytes) {
        const keep = item.value.subarray(0, maximumBytes - retainedBytes);
        retained.push(keep);
        retainedBytes += keep.byteLength;
      }
    }
  } finally {
    reader.releaseLock();
  }
  const combined = new Uint8Array(retainedBytes);
  let offset = 0;
  for (const chunk of retained) {
    combined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return {
    text: new TextDecoder("utf-8").decode(combined),
    truncated: totalBytes > maximumBytes,
  };
}

function parseToolCalls(value: unknown): readonly ToolCall[] {
  if (value === undefined || value === null) return [];
  const raw = arrayValue(value, "tool_calls");
  if (raw.length > 8) throw new Error("Provider returned more than eight tool calls");
  return raw.map((candidate, index) => {
    const call = recordValue(candidate, `tool_calls[${index}]`);
    const fn = recordValue(call.function, `tool_calls[${index}].function`);
    if (typeof call.id !== "string" || call.id.length === 0 || call.id.length > 256
        || call.type !== "function" || typeof fn.name !== "string"
        || typeof fn.arguments !== "string") {
      throw new Error(`tool_calls[${index}] is malformed`);
    }
    return {
      id: call.id,
      type: "function" as const,
      function: { name: fn.name, arguments: fn.arguments },
    };
  });
}

function parseUsage(value: unknown): Usage {
  if (value === undefined || value === null) {
    return {
      inputTokens: 0,
      cachedInputTokens: 0,
      outputTokens: 0,
      reasoningTokens: 0,
      inputReported: false,
      cachedInputReported: false,
      outputReported: false,
      reasoningReported: false,
    };
  }
  const usage = recordValue(value, "usage");
  const input = nonNegativeInteger(usage.prompt_tokens);
  const cacheHit = nonNegativeInteger(usage.prompt_cache_hit_tokens);
  const cacheMiss = nonNegativeInteger(usage.prompt_cache_miss_tokens);
  const cacheReported = input !== undefined && cacheHit !== undefined && cacheMiss !== undefined
    && Number.isSafeInteger(cacheHit + cacheMiss) && cacheHit + cacheMiss === input;
  const output = nonNegativeInteger(usage.completion_tokens);
  const details = usage.completion_tokens_details === undefined
    ? undefined
    : recordValue(usage.completion_tokens_details, "completion_tokens_details");
  const reasoning = details === undefined
    ? undefined
    : nonNegativeInteger(details.reasoning_tokens);
  return {
    inputTokens: input ?? 0,
    cachedInputTokens: cacheReported ? cacheHit : 0,
    outputTokens: output ?? 0,
    reasoningTokens: reasoning ?? 0,
    inputReported: input !== undefined,
    cachedInputReported: cacheReported,
    outputReported: output !== undefined,
    reasoningReported: reasoning !== undefined,
  };
}

function accumulateUsage(value: Usage): void {
  responseCount++;
  total.inputTokens += value.inputTokens;
  total.cachedInputTokens += value.cachedInputTokens;
  total.outputTokens += value.outputTokens;
  total.reasoningTokens += value.reasoningTokens;
  total.inputReported &&= value.inputReported;
  total.cachedInputReported &&= value.cachedInputReported;
  total.outputReported &&= value.outputReported;
  total.reasoningReported &&= value.reasoningReported;
}

function recordUsage(): void {
  const everyRequestReportedUsage = requestCount === responseCount;
  record("usage", {
    inputTokens: total.inputTokens,
    cachedInputTokens: total.cachedInputTokens,
    outputTokens: total.outputTokens,
    reasoningTokens: total.reasoningTokens,
    cost: "0",
    inputTokensReported: responseCount > 0 && everyRequestReportedUsage && total.inputReported,
    cachedInputTokensReported: responseCount > 0 && everyRequestReportedUsage && total.cachedInputReported,
    outputTokensReported: responseCount > 0 && everyRequestReportedUsage && total.outputReported,
    reasoningTokensReported: responseCount > 0 && everyRequestReportedUsage && total.reasoningReported,
    costReported: false,
  });
}

function toolEnvironment(): Readonly<Record<string, string>> {
  const environment: Record<string, string> = {};
  for (const [name, value] of Object.entries(process.env)) {
    if (value !== undefined && !name.endsWith("_API_KEY")
        && name !== "ANTHROPIC_AUTH_TOKEN") {
      environment[name] = value;
    }
  }
  return environment;
}

function modelEndpoint(): string {
  const configured = process.env.LONGO_BASE_URL?.trim()
    || "https://api.deepseek.com";
  const url = new URL(configured);
  if (url.protocol !== "https:"
      && !(url.protocol === "http:" && ["127.0.0.1", "localhost", "[::1]"].includes(url.hostname))) {
    throw new Error("Provider base URL must use HTTPS or loopback HTTP");
  }
  if (url.username.length > 0 || url.password.length > 0
      || url.search.length > 0 || url.hash.length > 0) {
    throw new Error("Provider base URL must not contain credentials, query, or fragment");
  }
  const base = url.toString().replace(/\/$/u, "");
  return base.endsWith("/chat/completions") ? base : `${base}/chat/completions`;
}

function maximumOutputTokens(): number {
  const text = process.env.LONGO_MAX_OUTPUT_TOKENS?.trim() || "8192";
  const value = Number(text);
  if (!Number.isSafeInteger(value) || value < 1 || value > 384_000) {
    throw new Error("LONGO_MAX_OUTPUT_TOKENS must be in [1, 384000]");
  }
  return value;
}

function reasoningEffort(): "high" | "max" {
  const value = process.env.LONGO_DEEPSEEK_REASONING_EFFORT?.trim() || "max";
  if (value !== "high" && value !== "max") {
    throw new Error("DeepSeek reasoning effort must be high or max");
  }
  return value;
}

function strictJson(text: string): unknown {
  try {
    return JSON.parse(text) as unknown;
  } catch {
    throw new Error("Provider returned invalid JSON");
  }
}

function recordValue(value: unknown, name: string): JsonRecord {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new Error(`${name} must be an object`);
  }
  return value as JsonRecord;
}

function arrayValue(value: unknown, name: string): unknown[] {
  if (!Array.isArray(value)) throw new Error(`${name} must be an array`);
  return value;
}

function nonNegativeInteger(value: unknown): number | undefined {
  return Number.isSafeInteger(value) && (value as number) >= 0
    ? value as number
    : undefined;
}

function requiredEnvironment(name: string): string {
  const value = process.env[name];
  if (value === undefined || value.length === 0) throw new Error(`${name} is required`);
  return value;
}

function boundedMessage(cause: unknown): string {
  const value = cause instanceof Error ? cause.message : String(cause);
  return value.slice(0, 8_192);
}
