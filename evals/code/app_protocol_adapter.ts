#!/usr/bin/env bun

import { createHash, createHmac, randomBytes } from "node:crypto";
import { open, readFile } from "node:fs/promises";
import type { FileHandle } from "node:fs/promises";
import process from "node:process";
import type { AppEvent, JsonValue } from "../../product/clients/protocol/generated/app-protocol.js";
import {
  LongoAppClient,
  parseTerminalDeliveryEvidence,
  plainPromptSubmission,
  spawnAppServer,
} from "../../product/clients/typescript/src/index.js";
import { polybenchPrompt } from "./polybench_prompt.js";
import { probeTranscript } from "./app_protocol_resume.js";
import { parseRunLimits, sameRunLimits, type RunLimitsEvidence } from "../../product/clients/typescript/src/run-limits.js";
import {
  terminalProviderPerformance,
  RuntimeModelUsage,
  terminalUsage,
  type FinalUsage,
  type RuntimeUsageFallback,
} from "./app_protocol_usage.js";
import {
  providerReasoningEnvironment,
  type HarnessReasoningEffort,
} from "./app_protocol_provider_profile.js";

const MAX_ARGUMENTS = 256;
const MAX_ARGUMENT_CHARACTERS = 16_384;
const MAX_DIAGNOSTIC_CHARACTERS = 16_384;

interface AdapterArguments {
  readonly requireWorkspaceChange: boolean;
  readonly runtimeCommand: string;
  readonly runtimeArgs: readonly string[];
  readonly runtimeCwd?: string;
  readonly autoApproveProfile?: string;
  readonly expectedProvider?: string;
  readonly expectedReasoningEffort?: HarnessReasoningEffort;
  readonly contextProjectionArm?: "capacity-v1" | "budget-aware-v1";
  readonly requestShapeArm?: "canonical-v1" | "stable-task-prefix-v1";
  readonly readBatchArm?: "serial-v1" | "parallel-read-batch-v1";
  readonly verificationGuidanceArm?:
    | "accepted-evidence-v1"
    | "product-scope-v2"
    | "evidence-convergence-v3"
    | "evidence-convergence-v4";
}

interface ApprovalTrace {
  readonly approvalId: string;
  readonly argumentsSha256: string;
  readonly effectKind: string;
  readonly policy: string;
  readonly requestedAs: "AUTOMATIC" | "MANUAL";
  readonly outcome?: string;
  readonly scope?: string;
}

interface ToolInputTrace {
  readonly tool: string;
  readonly inputKind: "JSON" | "FREE_FORM";
  readonly inputCharacters: number;
  readonly inputFingerprint: string;
}

interface ContextManifestTrace {
  readonly digest: string;
  readonly sources: readonly string[];
  readonly messages: number;
  readonly contextMessages: number;
  readonly projectionTaggedMessages: number;
  readonly toolDefinitions: number;
}

const argumentsValue = parseArguments(process.argv.slice(2));
const runId = requiredEnvironment("HARNESSBENCH_RUN_ID");
const taskId = requiredEnvironment("HARNESSBENCH_TASK_ID");
const workspace = requiredEnvironment("HARNESSBENCH_WORKSPACE");
const promptFile = requiredEnvironment("HARNESSBENCH_PROMPT_FILE");
const trajectoryFile = requiredEnvironment("HARNESSBENCH_TRAJECTORY_FILE");
const executionProfile = requiredEnvironment("HARNESSBENCH_EXECUTION_PROFILE");
const prompt = await readFile(promptFile, "utf8");
if (prompt.trim().length === 0) throw new Error("HarnessBench prompt is empty");
const promptSha256 = createHash("sha256").update(prompt, "utf8").digest("hex");
const inputId = `input_${createHash("sha256")
  .update(runId, "utf8")
  .update("\0", "utf8")
  .update(taskId, "utf8")
  .update("\0", "utf8")
  .update(promptSha256, "utf8")
  .digest("hex")}`;
const productSessionId = `session_${createHash("sha256")
  .update(runId, "utf8")
  .update("\0", "utf8")
  .update(taskId, "utf8")
  .digest("hex")}`;
if (argumentsValue.autoApproveProfile !== undefined
  && argumentsValue.autoApproveProfile !== executionProfile) {
  throw new Error(
    "--auto-approve-profile must exactly match HARNESSBENCH_EXECUTION_PROFILE",
  );
}

const trajectory = await open(trajectoryFile, "wx", 0o600);
const trajectoryClockStarted = performance.now();
let sequence = 0;
let writeTail: Promise<void> = Promise.resolve();
let terminalRecorded = false;
let usageRecorded = false;
let runtimeRunId = "";
let admittedRuntimeRunId: string | undefined;
let admittedRunLimits: RunLimitsEvidence | undefined;
let observedRuntimeTerminalElapsedMs: number | undefined;
let diagnostics = "";
let asynchronousFailure: unknown;
let approvalCount = 0;
const approvalTasks = new Set<Promise<void>>();
const approvalByToolCall = new Map<string, ApprovalTrace>();
const toolInputByToolCall = new Map<string, ToolInputTrace>();
// Equality is useful inside one trajectory, but raw argument hashes can leak
// low-entropy paths or commands through dictionary guesses. Keep the HMAC key
// process-local and persist only unlinkable, run-local fingerprints.
const toolInputFingerprintKey = randomBytes(32);
const contextManifestByTurn = new Map<string, ContextManifestTrace>();
const firstModelOutputByTurn = new Map<string, number>();
const modelUsage = new RuntimeModelUsage();
const usage: RuntimeUsageFallback = {
  inputTokens: 0,
  outputTokens: 0,
  inputComplete: true,
  outputComplete: true,
  responses: 0,
};

function record(type: string, values: Readonly<Record<string, unknown>> = {}): void {
  const event = JSON.stringify({
    schemaVersion: 1,
    sequence: ++sequence,
    runId,
    type,
    timestamp: new Date().toISOString(),
    elapsedMs: elapsedMilliseconds(),
    ...values,
  });
  writeTail = writeTail.then(async () => {
    await trajectory.write(`${event}\n`);
  });
}

function elapsedMilliseconds(): number {
  return Math.max(0, Math.round(performance.now() - trajectoryClockStarted));
}

record("run.started", {
  taskId,
  harness: requiredEnvironment("HARNESSBENCH_HARNESS_ID"),
  harnessRevision: requiredEnvironment("HARNESSBENCH_HARNESS_REVISION"),
  variant: requiredEnvironment("HARNESSBENCH_VARIANT"),
  executionProfile,
  networkPolicy: requiredEnvironment("HARNESSBENCH_NETWORK_POLICY"),
  promptSha256,
  ...(argumentsValue.requireWorkspaceChange ? { requestedDelivery: "workspace-change" } : {}),
  inputId,
  productSessionId,
  ...(argumentsValue.expectedProvider === undefined ? {} : {
    modelProfile: {
      provider: argumentsValue.expectedProvider,
      model: requiredEnvironment("HARNESSBENCH_MODEL_ID"),
      reasoningEffort: argumentsValue.expectedReasoningEffort,
    },
  }),
});

const transport = spawnAppServer({
  command: argumentsValue.runtimeCommand,
  args: argumentsValue.runtimeArgs,
  cwd: argumentsValue.runtimeCwd ?? workspace,
  env: runtimeEnvironment(workspace),
  gracefulExitMilliseconds: 10_000,
  onDiagnostic: (chunk) => {
    diagnostics = boundedTail(diagnostics + chunk, MAX_DIAGNOSTIC_CHARACTERS);
  },
});
const client = new LongoAppClient(transport, {
  clientVersion: "longo-harnessbench-adapter/1",
});
const removeListener = client.onEvent((event) => observe(event));

try {
  const initialized = await client.initialize();
  assertExpectedModelProfile(initialized.result.productHost);
  const started = await client.startRun({
    prompt: plainPromptSubmission(polybenchPrompt(prompt), {
      client: "longo-harnessbench-adapter",
      taskId,
    }),
    inputId,
    sessionId: productSessionId,
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: {
      client: "longo-harnessbench-adapter",
      taskId,
      ...(argumentsValue.requireWorkspaceChange ? { "code.delivery": "workspace-change" } : {}),
    },
  });
  runtimeRunId = started.runId;
  if (admittedRuntimeRunId !== undefined && admittedRuntimeRunId !== runtimeRunId) {
    throw new Error("Runtime Run start evidence identifies a different admitted Run");
  }
  const terminal = await client.waitForTerminal(started.runId);
  observedRuntimeTerminalElapsedMs = elapsedMilliseconds();
  await Promise.all(approvalTasks);
  if (asynchronousFailure !== undefined) throw asynchronousFailure;
  const terminalRunLimits = parseRunLimits(terminal.event.data.runLimits);
  if ((admittedRuntimeRunId !== undefined && admittedRuntimeRunId !== runtimeRunId)
    || !sameRunLimits(admittedRunLimits, terminalRunLimits)) {
    throw new Error("Runtime terminal limits differ from the original admitted request");
  }
  const delivery = parseTerminalDeliveryEvidence(terminal.event);
  const admittedVerificationAttempts = delivery?.verification.admitted === true
      && delivery.verification.relation === "CURRENT"
      && delivery.verification.scopeComplete
      && delivery.verification.evidenceComplete
    ? delivery.verification.attempts.filter((attempt) =>
      attempt.commandDigest === delivery.verification.commandDigest
        && attempt.kind === delivery.verification.kind)
    : [];
  const admittedVerificationAttempt = admittedVerificationAttempts[
    admittedVerificationAttempts.length - 1
  ];
  const authoritativeVerification = delivery === undefined
    ? undefined
    : Object.freeze({
      admitted: delivery.verification.admitted,
      relation: delivery.verification.relation,
      scopeComplete: delivery.verification.scopeComplete,
      evidenceComplete: delivery.verification.evidenceComplete,
      attemptToolCallIds: Object.freeze(
        delivery.verification.attempts.map((attempt) => attempt.toolCallId),
      ),
      admittedToolCallId: admittedVerificationAttempt?.toolCallId ?? null,
    });
  const finalUsage = terminalUsage(terminal.usage, terminal.event.data, modelUsage, usage);
  const providerPerformance = terminalProviderPerformance(terminal.usage);
  recordUsage(finalUsage);
  const shutdown = await client.shutdown();
  if (shutdown.exit.code !== 0 || shutdown.exit.signal !== null) {
    throw new Error(
      `Runtime exited abnormally after shutdown: code=${shutdown.exit.code} signal=${shutdown.exit.signal}`,
    );
  }
  const resumeProbe = await probeRestartSafeSession(
    initialized.result.capabilities.sessionTranscript === true
      && initialized.result.capabilities.sessionRunEvidence === true,
    nonNegativeInteger(terminal.event.data.changeCount) ?? 0,
    approvalCount,
  );
  const runtimeReasonCode = stringValue(terminal.event.data.runtimeReasonCode);
  const providerHttpStatus = providerHttpStatusFromRuntimeReasonCode(runtimeReasonCode);
  terminalRecorded = true;
  record(terminal.event.type === "run/completed" ? "run.completed" : "run.failed", {
    usageComplete: harnessUsageComplete(finalUsage),
    runtimeUsageComplete: finalUsage.runtimeComplete,
    ...(typeof terminal.event.data.eventProjectionComplete === "boolean"
      ? { runtimeEventProjectionComplete: terminal.event.data.eventProjectionComplete } : {}),
    logicalModelCallsReported: finalUsage.logicalModelCalls !== undefined,
    ...(finalUsage.logicalModelCalls === undefined ? {} : { logicalModelCalls: finalUsage.logicalModelCalls }),
    runtimeRunId,
    runtimeType: terminal.event.type,
    ...(terminalRunLimits === undefined ? {} : { runLimits: terminalRunLimits }),
    runtimeTerminalElapsedMs: observedRuntimeTerminalElapsedMs,
    providerPerformance,
    reasonCode: stringValue(terminal.event.data.reasonCode),
    runtimeReasonCode,
    runtimeReason: stringValue(terminal.event.data.runtimeReason),
    ...(providerHttpStatus === undefined ? {} : { providerHttpStatus }),
    finalTextSha256: stringValue(terminal.event.data.finalTextSha256),
    ...(authoritativeVerification === undefined ? {} : { authoritativeVerification }),
    resumeProbe,
  });
} catch (cause) {
  if (!terminalRecorded) {
    if (!usageRecorded) {
      recordUsage(terminalUsage(undefined, {}, modelUsage, usage));
    }
    terminalRecorded = true;
    record("run.failed", {
      runtimeTerminalElapsedMs: observedRuntimeTerminalElapsedMs ?? elapsedMilliseconds(),
      usageComplete: false,
      logicalModelCallsReported: false,
      runtimeRunId,
      reasonCode: "adapter.failed",
      explanation: boundedMessage(cause),
    });
  }
  await writeTail;
  const diagnosticSuffix = diagnostics.length === 0
    ? ""
    : `\nRuntime diagnostics (bounded tail):\n${diagnostics}`;
  process.stderr.write(`HarnessBench App Protocol adapter failed: ${boundedMessage(cause)}${diagnosticSuffix}\n`);
  process.exitCode = 1;
} finally {
  removeListener();
  await client.close().catch(() => undefined);
  await writeTail;
  await trajectory.close();
}

function recordUsage(value: FinalUsage): void {
  if (usageRecorded) {
    throw new Error("HarnessBench usage may be recorded exactly once");
  }
  usageRecorded = true;
  record("usage", {
    inputTokens: value.inputTokens,
    cachedInputTokens: value.cachedInputTokens,
    outputTokens: value.outputTokens,
    reasoningTokens: value.reasoningTokens,
    cost: value.cost,
    inputTokensReported: value.inputTokensReported,
    cachedInputTokensReported: value.cachedInputTokensReported,
    outputTokensReported: value.outputTokensReported,
    reasoningTokensReported: value.reasoningTokensReported,
    costReported: value.costReported,
  });
}

async function probeRestartSafeSession(
  advertised: boolean,
  expectedChangeCount: number,
  expectedApprovalCount: number,
): Promise<Readonly<Record<string, unknown>>> {
  if (!advertised) return Object.freeze({ supported: false });
  const resumeTransport = spawnAppServer({
    command: argumentsValue.runtimeCommand,
    args: argumentsValue.runtimeArgs,
    cwd: argumentsValue.runtimeCwd ?? workspace,
    env: runtimeEnvironment(workspace),
    gracefulExitMilliseconds: 10_000,
    onDiagnostic: (chunk) => {
      diagnostics = boundedTail(diagnostics + chunk, MAX_DIAGNOSTIC_CHARACTERS);
    },
  });
  const resumeClient = new LongoAppClient(resumeTransport, {
    clientVersion: "longo-harnessbench-resume-probe/1",
  });
  try {
    const initialized = await resumeClient.initialize();
    const capabilities = initialized.result.capabilities;
    if (!capabilities.sessionTranscript
      || !capabilities.sessionRunEvidence
      || capabilities.maxSessionTranscriptItems < 1
      || capabilities.maxSessionRunEvidenceItems < 1) {
      throw new Error("Restarted Runtime withdrew advertised Session resume capabilities");
    }
    const sessions = await resumeClient.listSessions({ limit: 100, archived: false, cursor: "" });
    const listed = sessions.sessions.some((session) =>
      session.sessionId === productSessionId);
    const transcript = await probeTranscript(resumeClient, productSessionId, inputId, runtimeRunId,
      capabilities.maxSessionTranscriptItems);
    const { inputRestored, runRestored } = transcript;
    const evidence = await resumeClient.readSessionRunEvidence({
      sessionId: productSessionId,
      snapshotVersion: -1,
      beforeVersion: 0,
      maxItems: capabilities.maxSessionRunEvidenceItems,
    });
    const terminalRestored = evidence.items.some((item) =>
      item.runId === runtimeRunId);
    const terminalEvidence = evidence.items.find((item) =>
      item.runId === runtimeRunId);
    if (terminalEvidence !== undefined
      && !sameRunLimits(admittedRunLimits, parseRunLimits(terminalEvidence.data.runLimits))) {
      throw new Error("Restarted Runtime lost the exact original Run limits");
    }
    const restoredApprovals = terminalEvidence === undefined
      ? undefined
      : terminalEvidence.data.approvalReceipts;
    const approvalReceipts = Array.isArray(restoredApprovals)
      ? restoredApprovals.length
      : -1;
    const approvalsRestored = approvalReceipts === expectedApprovalCount;
    let diffRestored = expectedChangeCount === 0;
    let diffEntries = 0;
    if (expectedChangeCount > 0) {
      if (!capabilities.sessionRunEvidence
        || !initialized.result.negotiated.workspaceDiffPages
        || capabilities.maxDiffEntries < 1) {
        throw new Error("Restarted Runtime cannot restore advertised changed-file evidence");
      }
      const diff = await resumeClient.readSessionRunDiff({
        sessionId: productSessionId,
        sessionVersion: evidence.snapshotVersion,
        runId: runtimeRunId,
        cursor: 0,
        maxEntries: capabilities.maxDiffEntries,
      });
      diffEntries = diff.entries.length;
      diffRestored = diff.found && diff.totalEntries === expectedChangeCount
        && diff.entries.length > 0;
    }
    if (!listed || !transcript.found || !inputRestored || !runRestored
      || !evidence.found || !terminalRestored || !approvalsRestored
      || !diffRestored) {
      throw new Error("Restarted Runtime did not restore the exact completed Product Session");
    }
    const shutdown = await resumeClient.shutdown();
    if (shutdown.exit.code !== 0 || shutdown.exit.signal !== null) {
      throw new Error(
        `Resume probe exited abnormally: code=${shutdown.exit.code} signal=${shutdown.exit.signal}`,
      );
    }
    return Object.freeze({
      supported: true,
      listed,
      transcriptItems: transcript.items,
      inputRestored,
      runRestored,
      evidenceItems: evidence.items.length,
      terminalRestored,
      approvalReceipts,
      approvalsRestored,
      diffEntries,
      diffRestored,
    });
  } finally {
    await resumeClient.close().catch(() => undefined);
  }
}

function harnessUsageComplete(value: FinalUsage): boolean {
  return value.inputTokensReported
    && value.cachedInputTokensReported
    && value.outputTokensReported
    && value.reasoningTokensReported
    && value.costReported;
}

function observe(event: AppEvent): void {
  if (event.type === "run/started") {
    try {
      if (admittedRuntimeRunId !== undefined) throw new Error("Runtime repeated original Run admission");
      admittedRuntimeRunId = event.runId;
      admittedRunLimits = parseRunLimits(event.data.runLimits);
      if (admittedRunLimits !== undefined) {
        record("run.limits", {
          runtimeRunId: event.runId,
          runtimeSequence: event.sequence,
          runLimits: admittedRunLimits,
        });
      }
    } catch (cause) {
      asynchronousFailure = cause;
    }
  } else if (event.type === "turn/started") {
    record("model.request", { runtimeSequence: event.sequence });
  } else if (event.type === "assistant/delta"
    || event.type === "assistant/tool-call-delta"
    || event.type === "provider/progress") {
    if (!firstModelOutputByTurn.has(event.turnId)) {
      firstModelOutputByTurn.set(event.turnId, elapsedMilliseconds());
    }
  } else if (event.type === "assistant/end") {
    const contextManifest = contextManifestByTurn.get(event.turnId);
    contextManifestByTurn.delete(event.turnId);
    const firstModelOutputElapsedMs = firstModelOutputByTurn.get(event.turnId);
    firstModelOutputByTurn.delete(event.turnId);
    usage.responses++;
    const input = nonNegativeInteger(event.data.inputTokens);
    const output = nonNegativeInteger(event.data.outputTokens);
    usage.inputTokens += input ?? 0;
    usage.outputTokens += output ?? 0;
    usage.inputComplete &&= event.data.inputTokensReported === "true";
    usage.outputComplete &&= event.data.outputTokensReported === "true";
    record("model.response", {
      runtimeSequence: event.sequence,
      inputTokens: input,
      outputTokens: output,
      inputTokensReported: event.data.inputTokensReported === "true",
      outputTokensReported: event.data.outputTokensReported === "true",
      ...(firstModelOutputElapsedMs === undefined ? {} : { firstModelOutputElapsedMs }),
      ...(contextManifest === undefined ? {} : { contextManifest }),
    });
  } else if (event.type === "provider/usage") {
    try {
      modelUsage.observe(event.turnId, event.data);
    } catch (cause) {
      asynchronousFailure = cause;
    }
  } else if (event.type === "provider/call") {
    let contextManifest: ContextManifestTrace | undefined;
    try {
      contextManifest = contextManifestTrace(event.data);
    } catch (cause) {
      asynchronousFailure = cause;
      return;
    }
    if (contextManifest === undefined) return;
    if (contextManifestByTurn.has(event.turnId)) {
      asynchronousFailure = new Error("Runtime emitted more than one Context Manifest for a Provider turn");
      return;
    }
    contextManifestByTurn.set(event.turnId, contextManifest);
  } else if (event.type === "tool/proposed") {
    let trace: ToolInputTrace;
    try {
      trace = toolInputTrace(event.data);
    } catch (cause) {
      asynchronousFailure = cause;
      return;
    }
    const existing = toolInputByToolCall.get(event.toolCallId);
    if (existing !== undefined && JSON.stringify(existing) !== JSON.stringify(trace)) {
      asynchronousFailure = new Error("Runtime reused one Tool-call identity for different inputs");
      return;
    }
    toolInputByToolCall.set(event.toolCallId, trace);
  } else if (event.type === "tool/started") {
    const approval = approvalByToolCall.get(event.toolCallId);
    const input = toolInputByToolCall.get(event.toolCallId);
    const tool = stringValue(event.data.toolName);
    if (input === undefined || input.tool !== tool) {
      asynchronousFailure = new Error("Runtime started a Tool without its exact proposed-input evidence");
      return;
    }
    record("tool.started", {
      runtimeSequence: event.sequence,
      toolCallId: event.toolCallId,
      tool,
      inputKind: input.inputKind,
      inputCharacters: input.inputCharacters,
      inputFingerprint: input.inputFingerprint,
      ...(approval === undefined ? {} : { approval }),
    });
  } else if (event.type === "tool/finished") {
    record("tool.finished", {
      runtimeSequence: event.sequence,
      toolCallId: event.toolCallId,
      tool: stringValue(event.data.toolName),
      outcome: toolOutcome(event.data.outcome),
      errorCode: stringValue(event.data.errorCode),
      admission: stringValue(event.data.admission),
      disposition: stringValue(event.data.disposition),
      handlerOutcome: stringValue(event.data.handlerOutcome),
    });
    approvalByToolCall.delete(event.toolCallId);
    toolInputByToolCall.delete(event.toolCallId);
  } else if (event.type === "operation/unknown") {
    record("operation.unknown", {
      toolCallId: event.toolCallId || undefined,
      runtimeSequence: event.sequence,
      runtimeCode: stringValue(event.data.runtimeCode),
    });
  } else if (event.type === "approval/requested"
    || event.type === "approval/auto-approved") {
    const automatic = event.type === "approval/auto-approved";
    const approvalId = stringValue(event.data.approvalId);
    if (approvalId.length === 0) {
      asynchronousFailure = new Error("Runtime emitted approval/requested without approvalId");
      return;
    }
    const trace = approvalTrace(event, automatic);
    if (trace === undefined) {
      asynchronousFailure = new Error("Runtime emitted approval evidence without an exact bounded call");
      return;
    }
    approvalByToolCall.set(event.toolCallId, trace);
    approvalCount++;
    if (automatic) return;
    const approve = argumentsValue.autoApproveProfile !== undefined;
    const task = client.respondApproval({
      approvalId,
      outcome: approve ? "APPROVED" : "DENIED",
      scope: "ONCE",
      actor: approve ? "harnessbench:auto-approval" : "harnessbench:deny-by-default",
      reason: approve
        ? `Exact-call approval explicitly enabled for execution profile ${executionProfile}`
        : "Headless adapter denies effects unless --auto-approve-profile is explicit",
    }).then((acknowledgement) => {
      if (!acknowledgement.accepted) {
        throw new Error(`Runtime rejected approval response: ${acknowledgement.reason}`);
      }
    }).catch((cause: unknown) => {
      asynchronousFailure ??= cause;
    }).finally(() => {
      approvalTasks.delete(task);
    });
    approvalTasks.add(task);
  } else if (event.type === "approval/resolved") {
    const previous = approvalByToolCall.get(event.toolCallId);
    if (previous !== undefined) {
      approvalByToolCall.set(event.toolCallId, Object.freeze({
        ...previous,
        outcome: stringValue(event.data.outcome),
        scope: stringValue(event.data.scope),
      }));
    }
  }
}

function toolInputTrace(data: Readonly<Record<string, JsonValue>>): ToolInputTrace {
  const tool = stringValue(data.toolName);
  const inputKind = stringValue(data.inputKind);
  const inputCharacters = nonNegativeInteger(data.argumentsCharacters);
  const argumentsSha256 = stringValue(data.argumentsSha256);
  if (tool.length === 0 || tool.length > 128
    || (inputKind !== "JSON" && inputKind !== "FREE_FORM")
    || inputCharacters === undefined || inputCharacters > 16_777_216
    || !/^[a-f0-9]{64}$/u.test(argumentsSha256)) {
    throw new Error("Runtime emitted invalid bounded Tool proposed-input evidence");
  }
  return Object.freeze({
    tool,
    inputKind,
    inputCharacters,
    inputFingerprint: createHmac("sha256", toolInputFingerprintKey)
      .update(argumentsSha256, "ascii")
      .digest("hex"),
  });
}

function contextManifestTrace(
  data: Readonly<Record<string, JsonValue>>,
): ContextManifestTrace | undefined {
  const digest = stringValue(data.contextManifestDigest);
  if (digest.length === 0) return undefined;
  if (!/^[a-f0-9]{64}$/u.test(digest)) {
    throw new Error("Runtime emitted an invalid Context Manifest digest");
  }
  const sourcesValue = stringValue(data.contextManifestSources);
  const sources = sourcesValue.length === 0 ? [] : sourcesValue.split(",");
  if (sources.length > 128 || sources.some((source) => source.length === 0 || source.length > 256)) {
    throw new Error("Runtime emitted invalid bounded Context Manifest sources");
  }
  const messages = nonNegativeInteger(data.contextManifestMessages);
  const contextMessages = nonNegativeInteger(data.contextManifestContextMessages);
  const projectionTaggedMessages = nonNegativeInteger(data.contextManifestProjectionTaggedMessages);
  const toolDefinitions = nonNegativeInteger(data.contextManifestToolDefinitions);
  if (messages === undefined || contextMessages === undefined
    || projectionTaggedMessages === undefined || toolDefinitions === undefined
    || contextMessages > messages || projectionTaggedMessages > messages) {
    throw new Error("Runtime emitted invalid Context Manifest counts");
  }
  return Object.freeze({
    digest,
    sources: Object.freeze(sources),
    messages,
    contextMessages,
    projectionTaggedMessages,
    toolDefinitions,
  });
}

function approvalTrace(event: AppEvent, automatic: boolean): ApprovalTrace | undefined {
  const call = objectValue(event.data.call);
  const effect = objectValue(event.data.tool);
  const effectFacts = objectValue(effect?.effect);
  const approvalId = stringValue(event.data.approvalId);
  const argumentsSha256 = stringValue(call?.argumentsSha256);
  const effectKind = stringValue(effectFacts?.kind);
  const policy = stringValue(event.data.policy);
  if (approvalId.length === 0
    || !/^[a-f0-9]{64}$/u.test(argumentsSha256)
    || effectKind.length === 0
    || policy.length === 0) {
    return undefined;
  }
  return Object.freeze({
    approvalId,
    argumentsSha256,
    effectKind,
    policy,
    requestedAs: automatic ? "AUTOMATIC" : "MANUAL",
  });
}

function toolOutcome(value: JsonValue | undefined): string {
  return value === "SUCCEEDED"
    ? "SUCCEEDED"
    : value === "UNKNOWN"
    ? "UNKNOWN"
    : value === "CANCELLED"
    ? "CANCELLED"
    : "KNOWN_FAILURE";
}

function nonNegativeInteger(value: JsonValue | undefined): number | undefined {
  const parsed = typeof value === "number"
    ? value
    : typeof value === "string" && /^[0-9]+$/.test(value)
    ? Number(value)
    : Number.NaN;
  return Number.isSafeInteger(parsed) && parsed >= 0 ? parsed : undefined;
}

function stringValue(value: JsonValue | undefined): string {
  return typeof value === "string" ? value : "";
}

function providerHttpStatusFromRuntimeReasonCode(value: string): number | undefined {
  const match = /^DEEPSEEK_HTTP_([1-5][0-9]{2})$/.exec(value);
  if (match === null) return undefined;
  const status = Number(match[1]);
  return Number.isSafeInteger(status) ? status : undefined;
}

function objectValue(
  value: JsonValue | undefined,
): Readonly<Record<string, JsonValue>> | undefined {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    return undefined;
  }
  return value as Readonly<Record<string, JsonValue>>;
}

function parseArguments(argv: readonly string[]): AdapterArguments {
  let requireWorkspaceChange = false;
  let runtimeCommand = "";
  const runtimeArgs: string[] = [];
  let runtimeCwd: string | undefined;
  let autoApproveProfile: string | undefined;
  let expectedProvider: string | undefined;
  let expectedReasoningEffort: HarnessReasoningEffort | undefined;
  let contextProjectionArm: "capacity-v1" | "budget-aware-v1" | undefined;
  let requestShapeArm: "canonical-v1" | "stable-task-prefix-v1" | undefined;
  let readBatchArm: "serial-v1" | "parallel-read-batch-v1" | undefined;
  let verificationGuidanceArm:
    | "accepted-evidence-v1"
    | "product-scope-v2"
    | "evidence-convergence-v3"
    | "evidence-convergence-v4"
    | undefined;
  for (let index = 0; index < argv.length; index++) {
    const argument = argv[index];
    if (argument === undefined) break;
    const value = (): string => {
      const next = argv[++index];
      if (next === undefined || next.length === 0) {
        throw new Error(`${argument} requires a non-empty value`);
      }
      if (next.length > MAX_ARGUMENT_CHARACTERS) {
        throw new Error(`${argument} exceeds the argument size bound`);
      }
      return next;
    };
    switch (argument) {
      case "--require-workspace-change": requireWorkspaceChange = true; break;
      case "--runtime-command": runtimeCommand = value(); break;
      case "--runtime-arg": runtimeArgs.push(value()); break;
      case "--runtime-cwd": runtimeCwd = value(); break;
      case "--auto-approve-profile": autoApproveProfile = value(); break;
      case "--expected-provider": expectedProvider = value(); break;
      case "--expected-reasoning-effort": {
        const effort = value();
        if (!isHarnessReasoningEffort(effort)) {
          throw new Error(
            "--expected-reasoning-effort must be none, low, medium, high, xhigh or max",
          );
        }
        expectedReasoningEffort = effort;
        break;
      }
      case "--context-projection-arm": {
        const arm = value();
        if (arm !== "capacity-v1" && arm !== "budget-aware-v1") {
          throw new Error(
            "--context-projection-arm must be capacity-v1 or budget-aware-v1",
          );
        }
        contextProjectionArm = arm;
        break;
      }
      case "--request-shape-arm": {
        const arm = value();
        if (arm !== "canonical-v1" && arm !== "stable-task-prefix-v1") {
          throw new Error("--request-shape-arm must be canonical-v1 or stable-task-prefix-v1");
        }
        requestShapeArm = arm;
        break;
      }
      case "--read-batch-arm": {
        const arm = value();
        if (arm !== "serial-v1" && arm !== "parallel-read-batch-v1") {
          throw new Error("--read-batch-arm must be serial-v1 or parallel-read-batch-v1");
        }
        readBatchArm = arm;
        break;
      }
      case "--verification-guidance-arm": {
        const arm = value();
        if (arm !== "accepted-evidence-v1"
          && arm !== "product-scope-v2"
          && arm !== "evidence-convergence-v3"
          && arm !== "evidence-convergence-v4") {
          throw new Error(
            "--verification-guidance-arm must be accepted-evidence-v1, product-scope-v2, evidence-convergence-v3 or evidence-convergence-v4",
          );
        }
        verificationGuidanceArm = arm;
        break;
      }
      default: throw new Error(`Unknown adapter argument: ${argument}`);
    }
  }
  if (runtimeCommand.length === 0) {
    throw new Error("--runtime-command is required");
  }
  if (runtimeArgs.length > MAX_ARGUMENTS) {
    throw new Error(`--runtime-arg exceeds the ${MAX_ARGUMENTS} argument bound`);
  }
  if ((expectedProvider === undefined) !== (expectedReasoningEffort === undefined)) {
    throw new Error(
      "--expected-provider and --expected-reasoning-effort must be supplied together",
    );
  }
  return Object.freeze({
    requireWorkspaceChange,
    runtimeCommand,
    runtimeArgs: Object.freeze(runtimeArgs),
    ...(runtimeCwd === undefined ? {} : { runtimeCwd }),
    ...(autoApproveProfile === undefined ? {} : { autoApproveProfile }),
    ...(expectedProvider === undefined ? {} : {
      expectedProvider,
      expectedReasoningEffort: expectedReasoningEffort!,
    }),
    ...(contextProjectionArm === undefined ? {} : { contextProjectionArm }),
    ...(requestShapeArm === undefined ? {} : { requestShapeArm }),
    ...(readBatchArm === undefined ? {} : { readBatchArm }),
    ...(verificationGuidanceArm === undefined ? {} : { verificationGuidanceArm }),
  });
}

function runtimeEnvironment(workspacePath: string): Readonly<Record<string, string>> {
  const environment: Record<string, string> = {};
  for (const [name, value] of Object.entries(process.env)) {
    if (value !== undefined) environment[name] = value;
  }
  environment.LONGO_WORKSPACE = workspacePath;
  if (argumentsValue.expectedProvider !== undefined) {
    environment.LONGO_PROVIDER = argumentsValue.expectedProvider;
    environment.LONGO_MODEL = requiredEnvironment("HARNESSBENCH_MODEL_ID");
    Object.assign(
      environment,
      providerReasoningEnvironment(
        argumentsValue.expectedProvider,
        argumentsValue.expectedReasoningEffort!,
      ),
    );
  }
  if (argumentsValue.contextProjectionArm !== undefined) {
    environment.LONGO_CONTEXT_PROJECTION = argumentsValue.contextProjectionArm;
  }
  if (argumentsValue.requestShapeArm !== undefined) {
    environment.LONGO_REQUEST_SHAPE = argumentsValue.requestShapeArm;
  }
  if (argumentsValue.readBatchArm !== undefined) {
    environment.LONGO_READ_BATCH = argumentsValue.readBatchArm;
  }
  if (argumentsValue.verificationGuidanceArm !== undefined) {
    environment.LONGO_VERIFICATION_GUIDANCE = argumentsValue.verificationGuidanceArm;
  }
  return environment;
}

function assertExpectedModelProfile(
  productHost: Readonly<{
    available: boolean;
    provider: string;
    model: string;
    reasoningEffort: string;
  }>,
): void {
  if (argumentsValue.expectedProvider === undefined) return;
  const expectedModel = requiredEnvironment("HARNESSBENCH_MODEL_ID");
  if (!productHost.available
      || productHost.provider !== argumentsValue.expectedProvider
      || productHost.model !== expectedModel
      || productHost.reasoningEffort !== argumentsValue.expectedReasoningEffort) {
    throw new Error(
      "Java Product Host model profile does not match the HarnessBench declaration: "
      + `expected=${JSON.stringify({
        available: true,
        provider: argumentsValue.expectedProvider,
        model: expectedModel,
        reasoningEffort: argumentsValue.expectedReasoningEffort,
      })} observed=${JSON.stringify({
        available: productHost.available,
        provider: productHost.provider,
        model: productHost.model,
        reasoningEffort: productHost.reasoningEffort,
      })}`,
    );
  }
}

function isHarnessReasoningEffort(value: string): value is HarnessReasoningEffort {
  return value === "none"
    || value === "low"
    || value === "medium"
    || value === "high"
    || value === "xhigh"
    || value === "max";
}

function requiredEnvironment(name: string): string {
  const value = process.env[name];
  if (value === undefined || value.length === 0) {
    throw new Error(`${name} is required`);
  }
  return value;
}

function boundedMessage(cause: unknown): string {
  const value = cause instanceof Error ? cause.message : String(cause);
  return value.slice(0, 8_192);
}

function boundedTail(value: string, maximum: number): string {
  return value.length <= maximum ? value : value.slice(value.length - maximum);
}
