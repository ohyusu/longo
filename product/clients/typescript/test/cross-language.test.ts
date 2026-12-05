import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { test, expect } from "bun:test";
import {
  LongoAppClient,
  plainPromptSubmission,
  spawnAppServer,
} from "../src/index.js";

async function cleanupCrossLanguageFixture(
  workspace: string,
  close: () => Promise<unknown> | undefined,
  primaryFailure: Error | undefined,
): Promise<void> {
  const cleanupFailures: unknown[] = [];
  for (const cleanup of [close, () => rm(workspace, { recursive: true, force: true })]) {
    try {
      await cleanup();
    } catch (failure) {
      if (primaryFailure === undefined || failure !== primaryFailure) cleanupFailures.push(failure);
    }
  }
  if (cleanupFailures.length === 0) return;
  if (primaryFailure !== undefined) {
    Object.defineProperty(primaryFailure, "cleanupFailures", {
      value: Object.freeze(cleanupFailures),
    });
    return;
  }
  if (cleanupFailures.length === 1) throw cleanupFailures[0];
  throw new AggregateError(cleanupFailures, "Cross-language fixture cleanup failed");
}

const enabled = process.env.LONGO_CROSS_LANGUAGE === "1";
const crossLanguageTest = enabled ? test : test.skip;

interface GoldenServerOptions {
  readonly workspace: string;
  readonly mainClass?: string;
  readonly runtimeVersion?: string;
  readonly scenario?: string;
  readonly sessionDirectory?: string;
  readonly gracefulExitMilliseconds?: number;
  readonly onDiagnostic?: (chunk: string) => void;
}

/**
 * Starts the real Java entry point. The gate supplies a resolved test
 * classpath from the shell script; Maven remains the build tool, never the
 * process lifetime owner.
 */
function spawnGoldenServer(options: GoldenServerOptions) {
  const repository = fileURLToPath(new URL("../../../..", import.meta.url));
  const classpath = process.env.LONGO_APP_SERVER_CLASSPATH;
  if (classpath === undefined || classpath.trim().length === 0) {
    throw new Error("Run scripts/verify-app-protocol-cross-language.sh to prepare the Java test classpath");
  }
  const mainClass = options.mainClass
    ?? "io.github.ohyusu.longo.appserver.LongoAppServerMain";
  const properties = [
    `-Dlongo.golden.workspace=${options.workspace}`,
    ...(options.runtimeVersion === undefined
      ? [] : [`-Dlongo.runtime.version=${options.runtimeVersion}`]),
    ...(options.scenario === undefined
      ? [] : [`-Dlongo.golden.scenario=${options.scenario}`]),
    ...(options.sessionDirectory === undefined
      ? [] : [`-Dlongo.golden.session.directory=${options.sessionDirectory}`]),
  ];
  return spawnAppServer({
    command: process.env.JAVA_EXECUTABLE
      ?? (process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", "java") : "java"),
    args: ["-cp", classpath, ...properties, mainClass],
    cwd: repository,
    ...(options.gracefulExitMilliseconds === undefined
      ? {} : { gracefulExitMilliseconds: options.gracefulExitMilliseconds }),
    ...(options.onDiagnostic === undefined ? {} : { onDiagnostic: options.onDiagnostic }),
  });
}

crossLanguageTest(
  "drives the real Java App Server through the TypeScript client",
  async () => {
    const workspace = await mkdtemp(join(tmpdir(), "longo-golden-"));
    let diagnostics = "";
    let protocolOutput = "";
    let client: LongoAppClient | undefined;
    let primaryFailure: Error | undefined;
    try {
      const processTransport = spawnGoldenServer({
        workspace,
        runtimeVersion: "golden-java-runtime",
        gracefulExitMilliseconds: 10_000,
        onDiagnostic: (chunk) => {
          diagnostics += chunk;
        },
      });
      const diagnosticDecoder = new TextDecoder();
      const transport = {
        readable: (async function* () {
          for await (const chunk of processTransport.readable) {
            protocolOutput += diagnosticDecoder.decode(chunk, { stream: true });
            if (protocolOutput.length > 8_192) {
              protocolOutput = protocolOutput.slice(-8_192);
            }
            yield chunk;
          }
          protocolOutput += diagnosticDecoder.decode();
        })(),
        write: (bytes: Uint8Array) => processTransport.write(bytes),
        close: () => processTransport.close(),
      };
      client = new LongoAppClient(transport, {
        clientVersion: "typescript-cross-language-gate",
      });
      const initialized = await client.initialize();
      expect(initialized.result.runtimeVersion).toBe("golden-java-runtime");
      const started = await client.startRun({
        prompt: plainPromptSubmission("Return the deterministic golden response."),
        inputId: "msg_typescript_cross_language",
        sessionId: "",
        intent: "NORMAL",
        approvalPolicy: "REQUEST_APPROVAL",
        metadata: { gate: "java-typescript" },
      });
      const terminal = await client.waitForTerminal(started.runId);
      expect(terminal.event.type).toBe("run/completed");
      expect(terminal.event.data.status).toBe("ANSWERED");
      expect(terminal.event.data.reasonCode).toBe("code.answered");
      expect(terminal.finalText).toBe("Java→TypeScript final 😀");
      expect(terminal.usage).toEqual({
        inputTokens: "0",
        outputTokens: "0",
        cost: "0",
        inputTokensReported: false,
        outputTokensReported: false,
        costReported: false,
        complete: false,
      });
      const shutdown = await client.shutdown();
      expect(shutdown.result.accepted).toBeTrue();
      expect(shutdown.exit).toEqual({ code: 0, signal: null });
    } catch (failure) {
      primaryFailure = new Error(
        `Cross-language fixture failed. Java diagnostics:\n${diagnostics}`
          + `\nProtocol output tail:\n${protocolOutput}`,
        { cause: failure },
      );
      throw primaryFailure;
    } finally {
      await cleanupCrossLanguageFixture(
        workspace, () => client?.close().catch(() => undefined), primaryFailure,
      );
    }
  },
  30_000,
);

crossLanguageTest(
  "mutates one authoritative retained input across the real Java boundary",
  async () => {
    const workspace = await mkdtemp(join(tmpdir(), "longo-input-golden-"));
    let diagnostics = "";
    let client: LongoAppClient | undefined;
    let primaryFailure: Error | undefined;
    try {
      const transport = spawnGoldenServer({
        workspace,
        runtimeVersion: "golden-java-runtime",
        scenario: "retained-input",
        gracefulExitMilliseconds: 10_000,
        onDiagnostic: (chunk) => { diagnostics += chunk; },
      });
      client = new LongoAppClient(transport, {
        clientVersion: "typescript-retained-input-cross-language-gate",
      });
      const initialized = await client.initialize();
      expect(initialized.result.capabilities.sessionInputs).toBeTrue();
      const listed = await client.readSessionInputs({
        sessionId: "session-retained-golden",
      });
      expect(listed.items).toHaveLength(1);
      expect(listed.items[0]).toMatchObject({
        inputId: "message-retained-golden",
        placement: "FOLLOW_UP",
        status: "PENDING",
        revision: 1,
        preview: "Run the targeted verification next.",
      });

      const read = await client.readSessionInput({
        sessionId: "session-retained-golden",
        inputId: "message-retained-golden",
      });
      expect(read.structurePreserved).toBeFalse();
      expect(read.prompt.parts).toEqual([{
        kind: "TEXT",
        text: "Run the targeted verification next.",
        referenceType: "",
        referenceId: "",
        referenceLabel: "",
        attributes: {},
      }]);

      const replaced = await client.replaceSessionInput({
        sessionId: "session-retained-golden",
        inputId: "message-retained-golden",
        expectedRevision: 1,
        prompt: plainPromptSubmission("Run the focused verification first."),
      });
      expect(replaced).toMatchObject({
        outcome: "APPLIED",
        current: [{ revision: 2, preview: "Run the focused verification first." }],
      });

      const promoted = await client.promoteSessionInput({
        sessionId: "session-retained-golden",
        inputId: "message-retained-golden",
        expectedRevision: 2,
      });
      expect(promoted).toMatchObject({
        outcome: "APPLIED",
        current: [{ revision: 3, placement: "STEERING", status: "PENDING" }],
      });

      const discarded = await client.discardSessionInput({
        sessionId: "session-retained-golden",
        inputId: "message-retained-golden",
        expectedRevision: 3,
      });
      expect(discarded).toMatchObject({
        outcome: "APPLIED",
        current: [{ revision: 4, placement: "STEERING", status: "DISCARDED" }],
      });
      expect((await client.readSessionInputs({
        sessionId: "session-retained-golden",
      })).items).toEqual([]);

      const shutdown = await client.shutdown();
      expect(shutdown.result.accepted).toBeTrue();
      expect(shutdown.exit).toEqual({ code: 0, signal: null });
    } catch (failure) {
      primaryFailure = new Error(
        `Retained-input cross-language fixture failed. Java diagnostics:\n${diagnostics}`,
        { cause: failure },
      );
      throw primaryFailure;
    } finally {
      await cleanupCrossLanguageFixture(
        workspace, () => client?.close().catch(() => undefined), primaryFailure,
      );
    }
  },
  30_000,
);


crossLanguageTest("retains exact Tool input content after a cold Java restart", async () => {
  const workspace = await mkdtemp(join(tmpdir(), "compileflow-tool-input-golden-"));
  let diagnostics = "";
  let client: LongoAppClient | undefined;
  let primaryFailure: Error | undefined;
  let firstTranscript: Awaited<ReturnType<LongoAppClient["readSessionTranscript"]>> | undefined;
  try {
    for (let generation = 0; generation < 2; generation++) {
      const transport = spawnGoldenServer({
        workspace,
        sessionDirectory: join(workspace, "session journal"),
        scenario: "transcript-input",
        gracefulExitMilliseconds: 10_000,
        onDiagnostic: (chunk) => { diagnostics += chunk; },
      });
      client = new LongoAppClient(transport, { clientVersion: "transcript-input-cross-language" });
      expect((await client.initialize()).result.capabilities.sessionTranscript).toBeTrue();
      const transcript = await client.readSessionTranscript({
        sessionId: "session-transcript-input-golden",
        snapshotVersion: -1,
        beforeSequence: 0,
        maxItems: 32,
      });
      expect(transcript.found).toBeTrue();
      expect(transcript.snapshotVersion).toBe(2);
      const calls = transcript.items[1]?.toolCalls;
      expect(calls).toEqual([
        { toolCallId: "whitespace-json", toolName: "lookup", argumentsJson: " \n{\"value\":1}\t ", argumentsTruncated: false },
        { toolCallId: "empty-free-form", toolName: "lookup", argumentsJson: "", argumentsTruncated: false },
        { toolCallId: "whitespace-free-form", toolName: "lookup", argumentsJson: " \t\n", argumentsTruncated: false },
      ]);
      if (generation === 0) firstTranscript = transcript;
      else {
        if (firstTranscript === undefined) throw new Error("Missing original transcript");
        expect(transcript).toEqual(firstTranscript);
      }
      expect((await client.shutdown()).exit).toEqual({ code: 0, signal: null });
      await client.close();
      client = undefined;
    }
  } catch (cause) {
    primaryFailure = new Error("Exact Tool input Java producer failed:\n" + diagnostics, { cause });
    throw primaryFailure;
  } finally {
    await cleanupCrossLanguageFixture(workspace, () => client?.close(), primaryFailure);
  }
}, 30_000);

crossLanguageTest("initializes a real Java authority with an already retained Run", async () => {
  const workspace = await mkdtemp(join(tmpdir(), "compileflow-retained-protocol-"));
  let diagnostics = "";
  let client: LongoAppClient | undefined;
  let primaryFailure: Error | undefined;
  try {
    const transport = spawnGoldenServer({
      workspace,
      mainClass: "io.github.ohyusu.longo.appserver.RetainedRunGoldenMain",
      onDiagnostic: (chunk) => { diagnostics += chunk; },
    });
    client = new LongoAppClient(transport, { clientVersion: "retained-cross-language" });
    const observed: string[] = [];
    client.onEvent((event) => observed.push(event.type));
    const initialized = await client.initialize();
    expect(initialized.result.retainedRunIds).toEqual(["original-run"]);
    expect(initialized.snapshots[0]?.runId).toBe("original-run");
    expect(observed.filter((type) => type === "run/started")).toHaveLength(1);
    expect((await client.cancelRun({ runId: "original-run", reason: "fixture" })).accepted).toBeTrue();
  } catch (cause) {
    primaryFailure = new Error(`Retained Java producer failed: ${diagnostics}`, { cause });
    throw primaryFailure;
  } finally {
    await cleanupCrossLanguageFixture(workspace, () => client?.close(), primaryFailure);
  }
}, 30_000);
