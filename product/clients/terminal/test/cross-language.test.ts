import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { expect, test } from "bun:test";
import {
  AppRemoteError,
  LongoAppClient,
  plainPromptSubmission,
  spawnAppServer,
} from "@ohyusu/longo-app-client";
import type { AppEvent } from "@ohyusu/longo-app-client";
import { TerminalController } from "../src/controller.js";

const enabled = process.env.LONGO_TERMINAL_CROSS_LANGUAGE === "1";
const crossLanguageTest = enabled ? test : test.skip;

crossLanguageTest(
  "consumes live controls across the real Java Runtime boundary",
  async () => {
    const repository = fileURLToPath(new URL("../../../..", import.meta.url));
    const root = await mkdtemp(join(tmpdir(), "longo-terminal-golden-"));
    let diagnostics = "";
    const observedEvents: AppEvent[] = [];
    let closeOwned: (() => Promise<unknown>) | undefined;
    let controllerForDiagnostics: TerminalController | undefined;
    let fixtureFailure: Error | undefined;
    try {
      const workspace = join(root, "workspace");
      const sessionDirectory = join(root, "sessions");
      await mkdir(workspace);
      const bundledRuntime = process.env.LONGO_BUNDLED_RUNTIME;
      const transport = spawnAppServer({
        ...(bundledRuntime === undefined ? goldenJavaProcess([
          "-Dlongo.runtime.version=golden-java-runtime",
          `-Dlongo.golden.workspace=${workspace}`,
          `-Dlongo.golden.session.directory=${sessionDirectory}`,
          "-Dlongo.golden.control.delay.millis=1000",
        ]) : { command: bundledRuntime, args: [] }),
        cwd: bundledRuntime === undefined ? repository : workspace,
        ...(bundledRuntime === undefined
          ? {}
          : { env: runtimeEnvironment(workspace, {
            LONGO_GOLDEN_SESSION_DIRECTORY: sessionDirectory,
          }) }),
        gracefulExitMilliseconds: 10_000,
        onDiagnostic: (chunk) => { diagnostics += chunk; },
      });
      closeOwned = () => transport.close();
      const client = new LongoAppClient(transport, {
        clientVersion: "terminal-cross-language-gate",
      });
      closeOwned = () => client.close();
      client.onEvent((event) => observedEvents.push(event));
      const controller = new TerminalController(client, {
        actor: "gate:terminal",
        sessionId: "session-control-golden",
      });
      controllerForDiagnostics = controller;
      closeOwned = () => controller.close();
      await controller.initialize();
      await controller.start("  Return the deterministic\r\n    golden response.  ");
      await waitUntil(
        () => observedEvents.some((event) => event.type === "turn/started"),
        5_000,
        "the first authoritative turn to start",
      );
      expect(await controller.steer(
        "  Honor the stricter\r\n    response format.  ",
      )).toBeTrue();
      await waitUntil(
        () => observedEvents.some((event) => event.type === "run/input-queued"
          && event.data.placement === "STEERING"),
        5_000,
        "the steering acceptance event",
      );
      const acceptedSteer = observedEvents.find(
        (event) => event.type === "run/input-queued"
          && event.data.placement === "STEERING",
      );
      expect(acceptedSteer).toBeDefined();
      const retry = await client.steer({
        runId: acceptedSteer?.runId ?? "",
        inputId: String(acceptedSteer?.data.messageId ?? ""),
        prompt: plainPromptSubmission(
          "  Honor the stricter\n    response format.  ",
        ),
      });
      expect(retry).toMatchObject({
        accepted: true,
        inputId: acceptedSteer?.data.messageId,
        placement: "STEERING",
      });
      let identityConflict: unknown;
      try {
        await client.steer({
          runId: acceptedSteer?.runId ?? "",
          inputId: String(acceptedSteer?.data.messageId ?? ""),
          prompt: plainPromptSubmission("A different instruction must not reuse this identity."),
        });
      } catch (failure) {
        identityConflict = failure;
      }
      expect(identityConflict).toBeInstanceOf(AppRemoteError);
      expect((identityConflict as AppRemoteError).reasonCode)
        .toBe("protocol.session-input-id-reused");
      expect(await controller.followUp(
        "\tReport the final\n  summary next.  ",
      )).toBeTrue();
      const snapshot = await Promise.race([
        controller.waitForTerminal(),
        Bun.sleep(10_000).then(() => {
          throw new Error(
            `Timed out waiting for controlled terminal; phase=${controller.getSnapshot().phase}; `
            + `diagnostic=${controller.getSnapshot().diagnostic}; events=${eventTrace(observedEvents)}`,
          );
        }),
      ]);
      expect(snapshot.phase).toBe("ready");
      expect(snapshot.runtimeVersion).toBe("golden-java-runtime");
      expect(snapshot.authoritativeFinal).toBe("Java→TypeScript controlled final 😀");
      expect(snapshot.terminalType).toBe("run/completed");
      expect(snapshot.terminalReason).toBe("code.answered");
      expect(snapshot.conversation.at(-1)?.content)
        .toBe("  Return the deterministic\n    golden response.  ");
      expect(snapshot.deliveryEvidence).toMatchObject({
        status: "ANSWERED",
        changeCount: 0,
        diffState: "COMPLETE",
        verification: {
          required: false,
          admitted: false,
          relation: "NONE",
          scopeComplete: true,
          evidenceComplete: true,
        },
      });
      expect(snapshot.usage).toEqual({
        inputTokens: "0",
        outputTokens: "0",
        cost: "0",
        inputTokensReported: false,
        outputTokensReported: false,
        costReported: false,
        complete: false,
      });
      expect(snapshot.diagnostic).toBe("");
      expect(snapshot.sequence).toBeGreaterThan(1);
      const queued = observedEvents.filter((event) => event.type === "run/input-queued");
      const consumed = observedEvents.filter((event) => event.type === "run/input-consumed");
      expect(queued.map((event) => event.data.placement)).toEqual([
        "STEERING",
        "FOLLOW_UP",
      ]);
      expect(consumed.map((event) => event.data.placement)).toEqual([
        "STEERING",
        "FOLLOW_UP",
      ]);
      expect(consumed.map((event) => event.data.messageId)).toEqual(
        queued.map((event) => event.data.messageId),
      );
      expect(snapshot.activities.some((activity) =>
        activity.type === "ui/steer"
        && !activity.authoritative
        && activity.detail.includes("does not prove Runtime consumption")
      )).toBeTrue();
    } catch (failure) {
      fixtureFailure = new Error(
        `Terminal cross-language fixture failed. phase=${controllerForDiagnostics?.getSnapshot().phase ?? "initializing"}; `
        + `diagnostic=${controllerForDiagnostics?.getSnapshot().diagnostic ?? ""}; events=${eventTrace(observedEvents)}; `
        + `Java diagnostics:\n${diagnostics}`,
        { cause: failure },
      );
      throw fixtureFailure;
    } finally {
      const cleanupFailures: unknown[] = [];
      try {
        await closeOwned?.();
      } catch (failure) {
        cleanupFailures.push(failure);
      }
      try {
        await rm(root, { recursive: true, force: true });
      } catch (failure) {
        cleanupFailures.push(failure);
      }
      if (cleanupFailures.length > 0) {
        throw new AggregateError(
          fixtureFailure === undefined
            ? cleanupFailures
            : [fixtureFailure, ...cleanupFailures],
          "Terminal cross-language fixture cleanup failed",
          fixtureFailure === undefined ? {} : { cause: fixtureFailure },
        );
      }
    }
  },
  30_000,
);

function eventTrace(events: readonly AppEvent[]): string {
  return events.map((event) =>
    `${event.sequence}:${event.type}:${String(
      event.data.runtimeCode ?? event.data.reasonCode ?? event.data.message ?? "",
    )}`
  ).join(",");
}

async function waitUntil(
  predicate: () => boolean,
  timeoutMilliseconds: number,
  description: string,
): Promise<void> {
  const deadline = Date.now() + timeoutMilliseconds;
  while (!predicate()) {
    if (Date.now() >= deadline) {
      throw new Error(`Timed out waiting for ${description}`);
    }
    await Bun.sleep(10);
  }
}

crossLanguageTest(
  "resumes committed history across two Java product-edge processes",
  async () => {
    const repository = fileURLToPath(new URL("../../../..", import.meta.url));
    const root = await mkdtemp(join(tmpdir(), "longo-terminal-session-"));
    const workspace = join(root, "workspace");
    const sessionDirectory = join(root, "sessions");
    const sessionId = "cross-process-session";
    try {
      await mkdir(workspace);
      const first = await runSessionProcess({
        repository,
        workspace,
        sessionDirectory,
        sessionId,
        prompt: "Persist this first task message.",
      });
      expect(first.authoritativeFinal).toBe("First task answer persisted.");

      const resumed = await runSessionProcess({
        repository,
        workspace,
        sessionDirectory,
        sessionId: "new-session-before-discovery",
        continueMostRecent: true,
        prompt: "Resume this exact history in the next task.",
      });
      expect(resumed.authoritativeFinal).toBe("Session history verified across fresh task resources.");
      expect(resumed.sessionId).toBe(sessionId);
      expect(resumed.diagnostic).toBe("");
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  },
  60_000,
);

crossLanguageTest(
  "reconciles one exact task identity across fresh Java product-edge processes",
  async () => {
    const repository = fileURLToPath(new URL("../../../..", import.meta.url));
    const root = await mkdtemp(join(tmpdir(), "longo-task-reconcile-"));
    const workspace = join(root, "workspace");
    const sessionDirectory = join(root, "sessions");
    const sessionId = "cross-process-task-reconcile";
    const inputId = "msg_cross_process_task_reconcile";
    const prompt = "Persist this first task message.";
    const launch = () => {
      let diagnostics = "";
      const transport = spawnAppServer({
        ...goldenJavaProcess([
          "-Dlongo.runtime.version=golden-task-reconcile-runtime",
          `-Dlongo.golden.workspace=${workspace}`,
          "-Dlongo.golden.scenario=session",
          `-Dlongo.golden.session.directory=${sessionDirectory}`,
        ]),
        cwd: repository,
        gracefulExitMilliseconds: 10_000,
        onDiagnostic: (chunk) => { diagnostics += chunk; },
      });
      return {
        client: new LongoAppClient(transport, {
          clientVersion: "cross-process-task-reconcile-gate",
        }),
        diagnostics: () => diagnostics,
      };
    };
    const request = {
      prompt: plainPromptSubmission(prompt),
      inputId,
      sessionId,
      intent: "NORMAL" as const,
      approvalPolicy: "REQUEST_APPROVAL" as const,
      metadata: { gate: "cross-process-task-reconcile" },
    };
    try {
      await mkdir(workspace);
      const first = launch();
      try {
        await first.client.initialize();
        const started = await first.client.startRun(request);
        expect(started).toMatchObject({ inputId, outcome: "STARTED" });
        expect((await first.client.waitForTerminal(started.runId)).event.type)
          .toBe("run/completed");
        expect((await first.client.shutdown()).exit)
          .toEqual({ code: 0, signal: null });
      } catch (failure) {
        throw new Error(
          `First task-admission process failed:\n${first.diagnostics()}`,
          { cause: failure },
        );
      } finally {
        await first.client.close().catch(() => undefined);
      }

      const second = launch();
      const events: AppEvent[] = [];
      second.client.onEvent((event) => events.push(event));
      try {
        await second.client.initialize();
        const reconciled = await second.client.startRun(request);
        expect(reconciled).toEqual({
          runId: expect.any(String),
          inputId,
          outcome: "ALREADY_COMMITTED",
        });
        expect(events.filter((event) => event.runId.length > 0)).toEqual([]);
        await expect(second.client.startRun({
          ...request,
          prompt: plainPromptSubmission("Different content must not reuse this identity."),
        })).rejects.toMatchObject({
          reasonCode: "protocol.task-input-id-reused",
        });
        expect((await second.client.shutdown()).exit)
          .toEqual({ code: 0, signal: null });
      } catch (failure) {
        throw new Error(
          `Second task-reconciliation process failed:\n${second.diagnostics()}`,
          { cause: failure },
        );
      } finally {
        await second.client.close().catch(() => undefined);
      }
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  },
  60_000,
);

crossLanguageTest(
  "continues committed history across two isolated tasks in one Java process",
  async () => {
    const repository = fileURLToPath(new URL("../../../..", import.meta.url));
    const root = await mkdtemp(join(tmpdir(), "longo-terminal-sequential-"));
    const workspace = join(root, "workspace");
    const sessionDirectory = join(root, "sessions");
    const sessionId = "same-process-session";
    const bundledRuntime = process.env.LONGO_BUNDLED_RUNTIME;
    let diagnostics = "";
    try {
      await mkdir(workspace);
      const transport = spawnAppServer({
        ...(bundledRuntime === undefined ? goldenJavaProcess([
          "-Dlongo.runtime.version=golden-sequential-runtime",
          `-Dlongo.golden.workspace=${workspace}`,
          "-Dlongo.golden.scenario=session",
          `-Dlongo.golden.session.directory=${sessionDirectory}`,
        ]) : { command: bundledRuntime, args: [] }),
        cwd: bundledRuntime === undefined ? repository : workspace,
        ...(bundledRuntime === undefined
          ? {}
          : { env: runtimeEnvironment(workspace, {
            LONGO_GOLDEN_SCENARIO: "session",
            LONGO_GOLDEN_SESSION_DIRECTORY: sessionDirectory,
            LONGO_RUNTIME_VERSION: "golden-sequential-runtime",
          }) }),
        gracefulExitMilliseconds: 10_000,
        onDiagnostic: (chunk) => { diagnostics += chunk; },
      });
      const client = new LongoAppClient(transport, {
        clientVersion: "terminal-same-process-sequential-gate",
      });
      const controller = new TerminalController(client, {
        actor: "gate:same-process-sequential",
        sessionId,
      });
      try {
        await controller.initialize();
        await controller.start("Persist this first task message.");
        const first = await controller.waitForTerminal();
        expect(first.phase).toBe("ready");
        expect(first.authoritativeFinal).toBe("First task answer persisted.");

        await controller.start("Resume this exact history in the next task.");
        const second = await controller.waitForTerminal();
        expect(second.phase).toBe("ready");
        expect(second.authoritativeFinal)
          .toBe("Session history verified across fresh task resources.");
        expect(second.conversation.map((item) => [item.role, item.content])).toEqual([
          ["user", "Persist this first task message."],
          ["assistant", "First task answer persisted."],
          ["user", "Resume this exact history in the next task."],
        ]);
      } finally {
        await controller.close().catch(() => undefined);
      }
    } catch (failure) {
      throw new Error(
        `Same-process sequential task gate failed. Java diagnostics:\n${diagnostics}`,
        { cause: failure },
      );
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  },
  60_000,
);

crossLanguageTest(
  "reads advertised command artifacts through the real Java product boundary",
  async () => {
    const repository = fileURLToPath(new URL("../../../..", import.meta.url));
    const root = await mkdtemp(join(tmpdir(), "longo-terminal-artifact-"));
    const workspace = join(root, "workspace");
    const source = join(workspace, "src");
    const tests = join(workspace, "test");
    const sessionDirectory = join(root, "sessions");
    let diagnostics = "";
    try {
      await mkdir(source, { recursive: true });
      await mkdir(tests, { recursive: true });
      await writeFile(join(source, "Calculator.java"), [
        "public final class Calculator {",
        "    public int add(int left, int right) {",
        "        return left - right;",
        "    }",
        "}",
        "",
      ].join("\n"));
      await writeFile(join(tests, "CalculatorTest.java"), [
        "public final class CalculatorTest {",
        "    public static void main(String[] args) {",
        "        if (new Calculator().add(2, 3) != 5) throw new AssertionError();",
        "    }",
        "}",
        "",
      ].join("\n"));
      const transport = spawnAppServer({
        ...goldenJavaProcess([
          `-Djava.io.tmpdir=${root}`,
          "-Dlongo.runtime.version=golden-artifact-runtime",
          `-Dlongo.golden.workspace=${workspace}`,
          "-Dlongo.golden.scenario=patch",
          `-Dlongo.golden.session.directory=${sessionDirectory}`,
        ]),
        cwd: repository,
        gracefulExitMilliseconds: 10_000,
        onDiagnostic: (chunk) => { diagnostics += chunk; },
      });
      const client = new LongoAppClient(transport, {
        clientVersion: "terminal-artifact-cross-language-gate",
      });
      const controller = new TerminalController(client, {
        actor: "gate:terminal-artifact",
        sessionId: "artifact-session-grant",
      });
      try {
        await controller.initialize();
        await controller.start("Fix Calculator.add and compile the exact result.");
        const approved = new Set<string>();
        let installedPatchSessionGrant = false;
        const deadline = Date.now() + 20_000;
        while (controller.getSnapshot().phase !== "ready"
          && controller.getSnapshot().phase !== "failed"
          && Date.now() < deadline) {
          const approval = controller.getSnapshot().approval;
          if (approval !== undefined && !approved.has(approval.approvalId)) {
            expect(approval.digestVerified).toBeTrue();
            expect(approval.argumentsBytes).toBeGreaterThan(0);
            expect(approval.argumentsJson.endsWith("…")).toBeFalse();
            approved.add(approval.approvalId);
            if (approval.toolName === "apply_patch") {
              expect(approval.sessionGrant).toMatchObject({
                kind: "TOOL",
                lifetime: "RUNTIME_SESSION",
              });
              installedPatchSessionGrant = true;
              await controller.respondApproval("APPROVED", "SESSION");
            } else {
              await controller.respondApproval("APPROVED");
            }
          }
          await Bun.sleep(20);
        }
        const snapshot = await controller.waitForTerminal();
        expect(snapshot.phase).toBe("ready");
        expect(snapshot.deliveryEvidence).toMatchObject({
          status: "COMPLETED",
          changeCount: 1,
          diffState: "COMPLETE",
          verification: { admitted: true, relation: "CURRENT" },
        });
        expect(snapshot.deliveryEvidence?.artifacts.length).toBeGreaterThan(0);
        expect(approved.size).toBeGreaterThan(0);
        expect(installedPatchSessionGrant).toBeTrue();
        expect(await controller.openArtifact(1)).toBeTrue();
        const viewer = controller.getSnapshot().artifactViewer;
        expect(viewer?.artifact.digest).toBe(
          snapshot.deliveryEvidence?.artifacts[0]?.digest,
        );
        expect(viewer?.pages[0]?.fetchedOffset).toBe(0);
        expect(viewer?.pages[0]?.endOfArtifact).toBeTrue();
        controller.closeArtifact();

        await controller.start(
          "Run a second fresh task in this Session and verify grant reuse.",
        );
        const secondManualTools: string[] = [];
        const secondDeadline = Date.now() + 20_000;
        while (controller.getSnapshot().phase !== "ready"
          && controller.getSnapshot().phase !== "failed"
          && Date.now() < secondDeadline) {
          const approval = controller.getSnapshot().approval;
          if (approval !== undefined
            && !approved.has(approval.approvalId)) {
            approved.add(approval.approvalId);
            secondManualTools.push(approval.toolName);
            await controller.respondApproval("APPROVED");
          }
          await Bun.sleep(20);
        }
        const second = await controller.waitForTerminal();
        expect(second.phase).toBe("ready");
        expect(secondManualTools).not.toContain("apply_patch");
        expect(second.activities.some((activity) =>
          activity.type === "approval/auto-approved"
          && activity.detail.includes("Runtime Session grant auto-approved")
        )).toBeTrue();

        await controller.openApprovalGrants();
        const grantPanel = controller.getSnapshot().approvalGrants;
        expect(grantPanel?.grants).toHaveLength(1);
        expect(grantPanel?.grants[0]).toMatchObject({
          kind: "TOOL",
          lifetime: "RUNTIME_SESSION",
        });
        expect(await controller.revokeSelectedApprovalGrant()).toBeTrue();
        expect(controller.getSnapshot().approvalGrants?.grants).toHaveLength(0);
        controller.closeApprovalGrants();

        await controller.start(
          "Run a third fresh task after permission revocation and ask again.",
        );
        let patchAskedAgain = false;
        const thirdDeadline = Date.now() + 20_000;
        while (controller.getSnapshot().phase !== "ready"
          && controller.getSnapshot().phase !== "failed"
          && Date.now() < thirdDeadline) {
          const approval = controller.getSnapshot().approval;
          if (approval !== undefined && !approved.has(approval.approvalId)) {
            approved.add(approval.approvalId);
            if (approval.toolName === "apply_patch") patchAskedAgain = true;
            await controller.respondApproval("APPROVED");
          }
          await Bun.sleep(20);
        }
        const third = await controller.waitForTerminal();
        expect(third.phase).toBe("ready");
        expect(patchAskedAgain).toBeTrue();
      } finally {
        await controller.close().catch(() => undefined);
      }
    } catch (failure) {
      throw new Error(
        `Terminal artifact cross-language fixture failed. Java diagnostics:\n${diagnostics}`,
        { cause: failure },
      );
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  },
  60_000,
);

async function runSessionProcess(options: {
  readonly repository: string;
  readonly workspace: string;
  readonly sessionDirectory: string;
  readonly sessionId: string;
  readonly continueMostRecent?: boolean;
  readonly prompt: string;
}) {
  const bundledRuntime = process.env.LONGO_BUNDLED_RUNTIME;
  let diagnostics = "";
  const transport = spawnAppServer({
    ...(bundledRuntime === undefined ? goldenJavaProcess([
      "-Dlongo.runtime.version=golden-session-runtime",
      `-Dlongo.golden.workspace=${options.workspace}`,
      "-Dlongo.golden.scenario=session",
      `-Dlongo.golden.session.directory=${options.sessionDirectory}`,
    ]) : { command: bundledRuntime, args: [] }),
    cwd: bundledRuntime === undefined ? options.repository : options.workspace,
    ...(bundledRuntime === undefined
      ? {}
      : { env: runtimeEnvironment(options.workspace, {
        LONGO_GOLDEN_SCENARIO: "session",
        LONGO_GOLDEN_SESSION_DIRECTORY: options.sessionDirectory,
      }) }),
    gracefulExitMilliseconds: 10_000,
    onDiagnostic: (chunk) => { diagnostics += chunk; },
  });
  const client = new LongoAppClient(transport, {
    clientVersion: "terminal-session-resume-gate",
  });
  const controller = new TerminalController(client, {
    actor: "gate:session-resume",
    sessionId: options.sessionId,
  });
  try {
    await controller.initialize();
    if (options.continueMostRecent) {
      expect(await controller.continueMostRecent()).toBeTrue();
      const restored = controller.getSnapshot();
      expect(restored.authoritativeFinal).toBe("");
      expect(restored.conversation.map((item) => [
        item.role,
        item.content,
        item.restored,
      ])).toEqual([
        ["user", "Persist this first task message.", true],
        ["assistant", "First task answer persisted.", true],
      ]);
    }
    await controller.start(options.prompt);
    const snapshot = await controller.waitForTerminal();
    if (snapshot.authoritativeFinal.length === 0) {
      throw new Error(
        `Session process produced no authoritative final: ${JSON.stringify(snapshot)}\n${diagnostics}`,
      );
    }
    return snapshot;
  } catch (failure) {
    throw new Error(
      `Cross-process session gate failed. Java diagnostics:\n${diagnostics}`,
      { cause: failure },
    );
  } finally {
    await controller.close().catch(() => undefined);
  }
}

/**
 * The gate builds the test classpath once; the protocol process is the Java
 * entry point itself so Maven plugin cleanup cannot change its exit contract.
 */
function goldenJavaProcess(properties: readonly string[]) {
  const classpath = process.env.LONGO_APP_SERVER_CLASSPATH;
  if (classpath === undefined || classpath.trim().length === 0) {
    throw new Error("Run scripts/verify-first-party-terminal.sh to prepare the Java test classpath");
  }
  return {
    command: process.env.JAVA_EXECUTABLE
      ?? (process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", "java") : "java"),
    args: [
      "-cp",
      classpath,
      ...properties,
      "io.github.ohyusu.longo.appserver.LongoAppServerMain",
    ],
  };
}

function runtimeEnvironment(
  workspace: string,
  overrides: Readonly<Record<string, string>> = {},
): Readonly<Record<string, string>> {
  const environment: Record<string, string> = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined) environment[key] = value;
  }
  environment.LONGO_GOLDEN_WORKSPACE = workspace;
  environment.LONGO_GOLDEN_CONTROL_DELAY_MILLIS = "1000";
  environment.LONGO_RUNTIME_VERSION = "golden-java-runtime";
  environment.JAVA_HOME = "/longo/bundled-runtime-does-not-use-java-home";
  environment.PATH = "/usr/bin:/bin";
  Object.assign(environment, overrides);
  return environment;
}
