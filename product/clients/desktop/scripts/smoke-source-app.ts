import { hasSuccessfulToolReceipt } from "./smoke-tool-receipt.js";
import { createHash } from "node:crypto";
import { spawn, spawnSync } from "node:child_process";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import {
  newlyObservedReleaseGates,
  type SmokeReleaseGate,
} from "./smoke-release-gates.js";
import { isSessionTitleRequest, titleMetadataResponse } from "./smoke-title-provider.js";
import { buildSourceDesktopArtifacts } from "./source-smoke-artifacts.js";
import { verifyJavaManagedWorktreeFileActions } from "../test/managed-worktree-producer.fixture.js";

if (Bun.version !== "1.3.14") {
  throw new Error(`Source Desktop evidence requires Bun 1.3.14; received ${Bun.version}`);
}
const { values: options } = parseArgs({
  args: process.argv.slice(2),
  options: {
    "project-task-switch": { type: "boolean" },
    "idle-restart": { type: "boolean" },
    "renderer-crash": { type: "boolean" },
    "source-launcher": { type: "boolean" },
    "prepared": { type: "boolean" },
  },
});
const scenario = ["project-task-switch", "idle-restart", "renderer-crash"]
  .filter((name) => options[name as keyof typeof options] === true).map((name) => `--${name}`);
if (scenario.length > 1) {
  throw new Error("Select at most one isolated Desktop scenario");
}

const MAX_OUTPUT_BYTES = 262_144;
const TIMEOUT_MS = 120_000;
const DAILY_WORKFLOW_TIMEOUT_MS = 180_000;
const SMOKE_CLEANUP_TIMEOUT_MS = 2_000;
const COLD_START_BUDGET_MS = 15_000;
const TASK_SWITCH_P95_BUDGET_MS = 500;
const TASK_SWITCH_MAX_BUDGET_MS = 750;
const WARM_TASK_SWITCH_P95_BUDGET_MS = 100;
const TASK_SWITCH_LONG_TASK_MAX_MS = 100;
const TASK_SWITCH_LONG_TASK_COUNT_BUDGET = 1;
// Cross-platform working set includes shared Chromium pages, so keep enough
// headroom for CI/OS variance while still catching a new heavyweight surface
// or an accidentally retained transcript/diff graph.
const APP_WORKING_SET_BUDGET_MB = 750;
const RENDERER_WORKING_SET_BUDGET_MB = 300;
// RSS includes Chromium code pages, Skia, Shiki/Pierre modules, and shared
// process memory. These Renderer-owned limits catch the failure modes that
// matter to the product directly: retained projections/transcripts and an
// accidentally de-virtualized workbench.
const RENDERER_USED_JS_HEAP_BUDGET_MB = 96;
const RENDERER_DOM_NODE_BUDGET = 2_000;
const REVIEW_RETAINED_JS_HEAP_BUDGET_MB = 32;
const packageDirectory = resolve(fileURLToPath(new URL("..", import.meta.url)));
const repository = resolve(packageDirectory, "../../..");
if (!options.prepared) buildSourceDesktopArtifacts(packageDirectory);
const electronExecutable = createRequire(import.meta.url)("electron") as string;
const javac = Bun.which("javac");
if (javac === null) throw new Error("Source Desktop daily workflow requires javac on PATH");
const smokeRoot = await mkdtemp(join(tmpdir(), "longo-source-desktop."));
const workspace = join(smokeRoot, "workspace");
const alternateWorkspace = join(smokeRoot, "alternate-workspace");
const projectSwitchStateRoot = join(smokeRoot, "project-switch-state");
const projectSwitchSessions = join(projectSwitchStateRoot, "sessions");
const configurationRoot = join(smokeRoot, "configuration");
const hostBundle = join(smokeRoot, "host-product");
const activeHostWorkspace = join(smokeRoot, "active-host-workspace");
const providerUnknownWorkspace = join(smokeRoot, "provider-unknown-workspace");
const sessions = join(smokeRoot, "sessions");
const state = join(smokeRoot, "state");
const rendererRecoverySessions = join(smokeRoot, "renderer-recovery-sessions");
const rendererRecoveryState = join(smokeRoot, "renderer-recovery-state");
const activeHostSessions = join(smokeRoot, "active-host-sessions");
const activeHostState = join(smokeRoot, "active-host-state");
const providerUnknownSessions = join(smokeRoot, "provider-unknown-sessions");
const providerUnknownState = join(smokeRoot, "provider-unknown-state");
const userData = join(smokeRoot, "electron-profile");
const API_KEY = "non-secret-source-desktop-smoke";
const ENCODER = new TextEncoder();
const INITIAL_SOURCE = `final class Main {
    static int value() { return 1; }

    public static void main(String[] args) {
        if (value() != 2) throw new AssertionError(value());
    }
}
`;
const FINAL_SOURCE = INITIAL_SOURCE.replace("return 1", "return 2");
const REVIEW_COMMENT = "Replace the magic number with one named EXPECTED_VALUE constant and rerun javac.";
const TASK_OBJECTIVE = "Replace the magic value with one named constant and preserve Main.value behavior.";
const SUCCESS_CRITERION = "The current javac check passes after the reviewed revision.";
const TASK_CONSTRAINT = "Change only Main.java.";
const QUESTION_ANSWER = "Keep current javac check";
const STEERING_INPUT = "Keep the change minimal and touch only Main.java.";
const FOLLOW_UP_INPUT = "After the current fix, summarize why the matching check is sufficient.";
const REVIEWED_SOURCE = `final class Main {
    private static final int EXPECTED_VALUE = 2;
    static int value() { return EXPECTED_VALUE; }

    public static void main(String[] args) {
        if (value() != EXPECTED_VALUE) throw new AssertionError(value());
    }
}
`;
const INTERRUPTED_INITIAL_SOURCE = `final class Interrupted {
    int value() { return 1; }
}
// ${"source".repeat(9_000)}
`;
const INTERRUPTED_FINAL_SOURCE = INTERRUPTED_INITIAL_SOURCE.replace("return 1", "return 2");
let providerRequests = 0;
let titleProviderRequests = 0;
let dailyInitialProviderStream: ReadableStreamDefaultController<Uint8Array> | undefined;
let dailyInitialProviderReleased = false;
let dailyInitialReleaseRequested = false;
let dailyCandidateProviderStream: ReadableStreamDefaultController<Uint8Array> | undefined;
let dailyCandidateProviderReleased = false;
let dailyCandidateReleaseRequested = false;
let interruptedProviderStream: ReadableStreamDefaultController<Uint8Array> | undefined;
const patchArguments = JSON.stringify({
  files: [{
    path: "Main.java",
    expectedSha256: createHash("sha256").update(INITIAL_SOURCE).digest("hex"),
    replacements: [{ oldText: "return 1", newText: "return 2" }],
  }],
});
const checkArguments = JSON.stringify({ argv: [javac, "-d", "target/classes", "Main.java"] });
const reviewPatchArguments = JSON.stringify({
  files: [{
    path: "Main.java",
    expectedSha256: createHash("sha256").update(FINAL_SOURCE).digest("hex"),
    replacements: [
      {
        oldText: "final class Main {\n    static int value() { return 2; }",
        newText: "final class Main {\n    private static final int EXPECTED_VALUE = 2;\n    static int value() { return EXPECTED_VALUE; }",
      },
      {
        oldText: "if (value() != 2) throw new AssertionError(value());",
        newText: "if (value() != EXPECTED_VALUE) throw new AssertionError(value());",
      },
    ],
  }],
});
const interruptedPatchArguments = JSON.stringify({
  files: [{
    path: "Interrupted.java",
    expectedSha256: createHash("sha256").update(INTERRUPTED_INITIAL_SOURCE).digest("hex"),
    replacements: [{ oldText: "return 1", newText: "return 2" }],
  }],
});
let projectSwitchProviderRequests = 0;
let projectSwitchTitleProviderRequests = 0;
let provider: Bun.Server<undefined> | undefined;
let projectSwitchProvider: Bun.Server<undefined> | undefined;
let smokeFailure: { readonly cause: unknown } | undefined;

try {
provider = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  idleTimeout: 255,
  async fetch(request) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
      return new Response("unexpected endpoint", { status: 404 });
    }
    if (request.headers.get("authorization") !== `Bearer ${API_KEY}`) {
      return new Response("invalid credential", { status: 401 });
    }
    const body: unknown = await request.json();
    if (!isRecord(body) || body.model !== "deepseek-v4-flash"
        || body.stream !== true || body.parallel_tool_calls === true) {
      return new Response("invalid Provider request", { status: 400 });
    }
    if (isSessionTitleRequest(body)) {
      titleProviderRequests += 1;
      return eventStreamResponse([
        {
          id: `desktop_title_${String(titleProviderRequests)}`,
          object: "chat.completion.chunk",
          created: 1787529590,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: { role: "assistant", content: "Longo smoke task" },
            finish_reason: null,
          }],
        },
        {
          id: `desktop_title_${String(titleProviderRequests)}`,
          object: "chat.completion.chunk",
          created: 1787529590,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
          usage: {
            prompt_tokens: 18,
            completion_tokens: 4,
            total_tokens: 22,
            prompt_cache_hit_tokens: 0,
            prompt_cache_miss_tokens: 18,
          },
        },
      ]);
    }
    providerRequests += 1;
    if (providerRequests === 1) return gatedDailyPatchResponse();
    if (providerRequests === 2) {
      const requestEvidence = JSON.stringify(body);
      if (!requestEvidence.includes(STEERING_INPUT) || requestEvidence.includes(FOLLOW_UP_INPUT)) {
        return new Response("steering and follow-up placement crossed the next safe Provider boundary", { status: 422 });
      }
      return toolCallResponse("desktop_check", "run_command", checkArguments, 29, 24, 7, 3);
    }
    if (providerRequests === 3) return gatedDailyCandidateResponse();
    if (providerRequests === 4) {
      const requestEvidence = JSON.stringify(body);
      if (!requestEvidence.includes(FOLLOW_UP_INPUT)) {
        return new Response("queued follow-up was not consumed after the current candidate answer", { status: 422 });
      }
      return eventStreamResponse([
        {
          id: "desktop_daily_final",
          object: "chat.completion.chunk",
          created: 1787529610,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: {
              role: "assistant",
              reasoning_content: "answer the retained follow-up from settled workspace and check facts",
              content: "The fix is implemented and the matching Java check passed.",
            },
            finish_reason: null,
          }],
        },
        {
          id: "desktop_daily_final",
          object: "chat.completion.chunk",
          created: 1787529610,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
          usage: {
            prompt_tokens: 41,
            completion_tokens: 12,
            total_tokens: 53,
            prompt_cache_hit_tokens: 34,
            prompt_cache_miss_tokens: 7,
            completion_tokens_details: { reasoning_tokens: 5 },
          },
        },
      ]);
    }
    if (providerRequests === 5) {
      const requestEvidence = JSON.stringify(body);
      if (!requestEvidence.includes(REVIEW_COMMENT)
          || !requestEvidence.includes("Longo authoritative review evidence")
          || !requestEvidence.includes("return 2")
          || !requestEvidence.includes(TASK_OBJECTIVE)
          || !requestEvidence.includes(SUCCESS_CRITERION)
          || !requestEvidence.includes(TASK_CONSTRAINT)) {
        return new Response("review feedback lost its authoritative Diff or Task Brief context", { status: 422 });
      }
      return toolCallResponse("desktop_review_patch", "apply_patch", reviewPatchArguments, 31, 25, 8, 4);
    }
    if (providerRequests === 6) {
      return toolCallResponse("desktop_review_check", "run_command", checkArguments, 34, 28, 7, 3);
    }
    if (providerRequests === 7) return eventStreamResponse([
      {
        id: "desktop_review_final",
        object: "chat.completion.chunk",
        created: 1787529640,
        model: "deepseek-v4-flash",
        choices: [{
          index: 0,
          delta: {
            role: "assistant",
            reasoning_content: "report the exact review fix and current check only",
            content: "The review feedback is implemented with EXPECTED_VALUE and the current Java check passed.",
          },
          finish_reason: null,
        }],
      },
      {
        id: "desktop_review_final",
        object: "chat.completion.chunk",
        created: 1787529640,
        model: "deepseek-v4-flash",
        choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
        usage: {
          prompt_tokens: 38,
          completion_tokens: 12,
          total_tokens: 50,
          prompt_cache_hit_tokens: 31,
          prompt_cache_miss_tokens: 7,
          completion_tokens_details: { reasoning_tokens: 5 },
        },
      },
    ]);
    if (providerRequests === 8) {
      return toolCallResponse("desktop_second_task_check", "run_command", checkArguments, 24, 19, 8, 4);
    }
    if (providerRequests === 9) return eventStreamResponse([
      {
        id: "desktop_second_task_final",
        object: "chat.completion.chunk",
        created: 1787529660,
        model: "deepseek-v4-flash",
        choices: [{
          index: 0,
          delta: {
            role: "assistant",
            reasoning_content: "answer from the current repository facts only",
            content: "Main.value now returns 2 and the matching Java check is present.",
          },
          finish_reason: null,
        }],
      },
      {
        id: "desktop_second_task_final",
        object: "chat.completion.chunk",
        created: 1787529660,
        model: "deepseek-v4-flash",
        choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
        usage: {
          prompt_tokens: 24,
          completion_tokens: 10,
          total_tokens: 34,
          prompt_cache_hit_tokens: 19,
          prompt_cache_miss_tokens: 5,
          completion_tokens_details: { reasoning_tokens: 4 },
        },
      },
    ]);
    if (providerRequests === 10) {
      return toolCallResponse(
        "desktop_second_task_question",
        "ask_user",
        JSON.stringify({
          question: "Which verification posture should the recommendation preserve?",
          options: [QUESTION_ANSWER, "Recommend broader checks"],
          allowFreeText: false,
        }),
        26,
        20,
        9,
        4,
      );
    }
    if (providerRequests === 11) {
      if (!hasSuccessfulToolReceipt(body, "call_desktop_second_task_question", "ask_user", QUESTION_ANSWER)) {
        return new Response("question answer did not return through the exact Tool result", { status: 422 });
      }
      return eventStreamResponse([
        {
          id: "desktop_second_task_question_final",
          object: "chat.completion.chunk",
          created: 1787529680,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: {
              role: "assistant",
              reasoning_content: "honor the exact accepted verification choice",
              content: "The current javac verification posture remains unchanged.",
            },
            finish_reason: null,
          }],
        },
        {
          id: "desktop_second_task_question_final",
          object: "chat.completion.chunk",
          created: 1787529680,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
          usage: {
            prompt_tokens: 28,
            completion_tokens: 9,
            total_tokens: 37,
            prompt_cache_hit_tokens: 22,
            prompt_cache_miss_tokens: 6,
            completion_tokens_details: { reasoning_tokens: 4 },
          },
        },
      ]);
    }
    // Cross-project resume owns a separate Provider below; recovery starts
    // immediately after the eleven daily-workflow turns, without a dead slot.
    if (providerRequests === 12) {
      return toolCallResponse(
        "desktop_active_host_patch",
        "apply_patch",
        interruptedPatchArguments,
        23,
        18,
        8,
        4,
      );
    }
    if (providerRequests === 13) {
      return new Response(new ReadableStream<Uint8Array>({
        start(controller) {
          interruptedProviderStream = controller;
          controller.enqueue(ENCODER.encode(`data: ${JSON.stringify({
            id: "desktop_active_host_recovery",
            object: "chat.completion.chunk",
            created: 1787529780,
            model: "deepseek-v4-flash",
            choices: [{
              index: 0,
              delta: {
                role: "assistant",
                reasoning_content: "retain the committed write across Java Host recovery",
                content: "Streaming checkpoint before Java Host recovery.",
              },
              finish_reason: null,
            }],
          })}\n\n`));
        },
      }), eventStreamHeaders());
    }
    if (providerRequests === 14) {
      const requestEvidence = JSON.stringify(body);
      if (!requestEvidence.includes("Continue this interrupted coding task safely from the verified recovery point")
          || !requestEvidence.includes("Prove safe recovery after the Java Host stops during an active task.")) {
        return new Response("Host recovery lost its continuation or original task evidence", { status: 422 });
      }
      return new Response(new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(ENCODER.encode(`data: ${JSON.stringify({
          id: "desktop_active_host_recovered",
          object: "chat.completion.chunk",
          created: 1787529800,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: {
              role: "assistant",
              reasoning_content: "resume only from the committed workspace evidence",
              content: "The interrupted task resumed from its confirmed workspace state.",
            },
            finish_reason: null,
          }],
          })}\n\n`));
        },
      }), eventStreamHeaders());
    }
    if (providerRequests === 15) return new Response(
      `data: ${JSON.stringify({
        id: "desktop_provider_unknown",
        object: "chat.completion.chunk",
        created: 1787529820,
        model: "deepseek-v4-flash",
        choices: [{
          index: 0,
          delta: {
            role: "assistant",
            reasoning_content: "report only confirmed local state before the transport boundary",
            content: "Partial Provider answer before the connection was lost.",
          },
          finish_reason: null,
        }],
      })}\n\n`,
      eventStreamHeaders(),
    );
    if (providerRequests === 16) {
      const requestEvidence = JSON.stringify(body);
      if (!requestEvidence.includes("Continue this interrupted coding task safely from the verified recovery point")
          || !requestEvidence.includes("Explain the confirmed workspace state without changing files.")) {
        return new Response("safe recovery lost its explicit request or original task evidence", { status: 422 });
      }
      return eventStreamResponse([
        {
          id: "desktop_provider_recovered",
          object: "chat.completion.chunk",
          created: 1787529840,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: {
              role: "assistant",
              reasoning_content: "continue from the Host-issued recovery boundary without replay",
              content: "Safe recovery used confirmed local evidence and did not replay the uncertain turn.",
            },
            finish_reason: null,
          }],
        },
        {
          id: "desktop_provider_recovered",
          object: "chat.completion.chunk",
          created: 1787529840,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
          usage: {
            prompt_tokens: 22,
            completion_tokens: 11,
            total_tokens: 33,
            prompt_cache_hit_tokens: 15,
            prompt_cache_miss_tokens: 7,
            completion_tokens_details: { reasoning_tokens: 5 },
          },
        },
      ]);
    }
    return new Response("unexpected extra Provider request", { status: 409 });
  },
});

// Cross-project resume is an independent product scenario. Keep its Provider
// request budget isolated from daily/recovery turns so a new Session cannot be
// mistaken for a later step in another scenario.
projectSwitchProvider = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  idleTimeout: 255,
  async fetch(request) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
      return new Response("unexpected endpoint", { status: 404 });
    }
    if (request.headers.get("authorization") !== `Bearer ${API_KEY}`) {
      return new Response("invalid credential", { status: 401 });
    }
    const body: unknown = await request.json();
    if (isSessionTitleRequest(body)) {
      projectSwitchTitleProviderRequests++;
      return titleMetadataResponse("Verify project task resume", "desktop_project_switch_title");
    }
    projectSwitchProviderRequests++;
    if (projectSwitchProviderRequests !== 1) {
      return new Response("project switch must not redispatch the completed task", { status: 409 });
    }
    return eventStreamResponse([
      {
        id: "desktop_project_switch_final",
        object: "chat.completion.chunk",
        created: 1787529720,
        model: "deepseek-v4-flash",
        choices: [{
          index: 0,
          delta: { role: "assistant", content: "Cross-project task resume is verified." },
          finish_reason: null,
        }],
      },
      {
        id: "desktop_project_switch_final",
        object: "chat.completion.chunk",
        created: 1787529720,
        model: "deepseek-v4-flash",
        choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
        usage: {
          prompt_tokens: 18,
          completion_tokens: 7,
          total_tokens: 25,
          prompt_cache_hit_tokens: 12,
          prompt_cache_miss_tokens: 6,
          completion_tokens_details: { reasoning_tokens: 3 },
        },
      },
    ]);
  },
});

  await Promise.all([
    mkdir(workspace, { recursive: true, mode: 0o700 }),
    mkdir(alternateWorkspace, { recursive: true, mode: 0o700 }),
    mkdir(activeHostWorkspace, { recursive: true, mode: 0o700 }),
    mkdir(providerUnknownWorkspace, { recursive: true, mode: 0o700 }),
    mkdir(sessions, { recursive: true, mode: 0o700 }),
    mkdir(state, { recursive: true, mode: 0o700 }),
    mkdir(projectSwitchSessions, { recursive: true, mode: 0o700 }),
    mkdir(projectSwitchStateRoot, { recursive: true, mode: 0o700 }),
    mkdir(configurationRoot, { recursive: true, mode: 0o700 }),
    mkdir(rendererRecoverySessions, { recursive: true, mode: 0o700 }),
    mkdir(rendererRecoveryState, { recursive: true, mode: 0o700 }),
    mkdir(activeHostSessions, { recursive: true, mode: 0o700 }),
    mkdir(activeHostState, { recursive: true, mode: 0o700 }),
    mkdir(providerUnknownSessions, { recursive: true, mode: 0o700 }),
    mkdir(providerUnknownState, { recursive: true, mode: 0o700 }),
    mkdir(userData, { recursive: true, mode: 0o700 }),
    mkdir(join(workspace, "target", "classes"), { recursive: true, mode: 0o700 }),
  ]);
  await writeFile(join(workspace, "Main.java"), INITIAL_SOURCE);
  await writeFile(join(workspace, ".gitignore"), "target/\n");
  await writeFile(join(alternateWorkspace, "README.md"), "# Alternate source smoke project\n");
  await writeFile(join(activeHostWorkspace, "Interrupted.java"), INTERRUPTED_INITIAL_SOURCE);
  await writeFile(join(providerUnknownWorkspace, "README.md"), "# Provider UNKNOWN recovery smoke project\n");
  await writeFile(join(configurationRoot, "config.json"), JSON.stringify({
    schemaVersion: 1,
    provider: "deepseek",
    model: "deepseek-v4-flash",
    deepseekReasoningEffort: "high",
  }) + "\n", { mode: 0o600 });
  initializeGitWorkspace(workspace);
  initializeGitWorkspace(activeHostWorkspace, ["Interrupted.java"]);
  initializeGitWorkspace(providerUnknownWorkspace, ["README.md"]);
  initializeGitWorkspace(alternateWorkspace, ["README.md"]);
  let hostLauncher = resolve(repository, "scripts/run-source-web-host.sh");
  if (!options["source-launcher"]) {
    process.stdout.write("[desktop-gates] current-host-build-start\n");
    const started = performance.now();
    const built = spawnSync(process.execPath, [
      resolve(repository, "scripts/build-terminal-product-distribution.ts"), hostBundle, "--host-only",
    ], { cwd: repository, env: process.env, encoding: "utf8", maxBuffer: 16 * 1024 * 1024 });
    if (built.status !== 0 || built.signal !== null) {
      throw new Error(`Current-source Java Host assembly failed\n${built.stdout}${built.stderr}`);
    }
    hostLauncher = join(hostBundle, "runtime/bin/longo-web");
    process.stdout.write(`[desktop-gates] current-host-build-ms:${Math.round(performance.now() - started)}\n`);
    await verifyJavaManagedWorktreeFileActions(join(hostBundle, "runtime/bin/longo-app-server"));
    process.stdout.write("[desktop-gates] java-managed-worktree-file-actions:passed\n");
  } else {
    process.stdout.write("[desktop-gates] java-managed-worktree-file-actions:not-run-source-launcher\n");
  }
  process.stdout.write(`[desktop-gates] host-launch:${options["source-launcher"] ? "source-maven" : "current-source-bundle"}\n`);
  const desktopEnvironment = {
    ...process.env,
    LONGO_PRODUCT_LAUNCHER: "",
    LONGO_HOST_LAUNCHER: hostLauncher,
    LONGO_CONFIG_DIRECTORY: configurationRoot,
    LONGO_WORKSPACE: workspace,
    LONGO_PROVIDER: "deepseek",
    LONGO_MODEL: "deepseek-v4-flash",
    LONGO_DEEPSEEK_REASONING_EFFORT: "high",
    LONGO_BASE_URL: `http://127.0.0.1:${String(provider.port)}/v1/`,
    LONGO_MODEL_TIMEOUT_SECONDS: "30",
    LONGO_MAX_OUTPUT_TOKENS: "512",
    LONGO_SESSION_DIRECTORY: sessions,
    LONGO_PRODUCT_STATE_FILE: join(state, "ui.json"),
    DEEPSEEK_API_KEY: API_KEY,
  };
  if (scenario[0] === "--project-task-switch") {
    await verifyProjectTaskSwitch(desktopEnvironment);
    process.stdout.write("Verified isolated source Desktop cross-project task resume with one Provider turn. Full acceptance was not run.\n");
  } else if (scenario[0] === "--idle-restart") {
    await verifyIdleRestart(desktopEnvironment);
    process.stdout.write("Verified isolated source Desktop authenticated idle restart. Full acceptance was not run.\n");
  } else if (scenario[0] === "--renderer-crash") {
    await verifyRendererCrash(desktopEnvironment);
    process.stdout.write("Verified isolated source Desktop Renderer crash recovery. Full acceptance was not run.\n");
  } else {
    await verifyFullWorkflow(desktopEnvironment);
  }
} catch (cause) {
  smokeFailure = { cause };
  throw cause;
} finally {
  const cleanupFailures: unknown[] = [];
  try {
    interruptedProviderStream?.close();
  } catch {
    // Expected when the active Java Host is killed mid-response.
  }
  let providerCleanupTimeout: ReturnType<typeof setTimeout> | undefined;
  const stops = [provider, projectSwitchProvider]
    .filter((server): server is Bun.Server<undefined> => server !== undefined)
    .map((server) => Promise.resolve().then(() => server.stop(true)).catch((cause: unknown) => {
      cleanupFailures.push(cause);
    }));
  try {
    await Promise.race([
      Promise.all(stops),
      new Promise<never>((_resolve, reject) => {
        providerCleanupTimeout = setTimeout(() => {
          reject(new Error("Source Desktop Provider cleanup did not settle"));
        }, SMOKE_CLEANUP_TIMEOUT_MS);
      }),
    ]);
  } catch (cause) {
    cleanupFailures.push(cause);
  } finally {
    clearTimeout(providerCleanupTimeout);
  }
  // A forced or uncertain Electron exit does not acknowledge Java's independent
  // parent-watchdog cleanup. Preserve that fixture instead of racing its owner.
  if (smokeFailure !== undefined || cleanupFailures.length > 0
      || process.env.LONGO_DESKTOP_SMOKE_KEEP_ROOT === "1") {
    try {
      process.stderr.write("[desktop-smoke] retained-root:" + smokeRoot + "\n");
    } catch (cause) {
      cleanupFailures.push(cause);
    }
  } else {
    await rm(smokeRoot, { recursive: true, force: true });
  }
  if (cleanupFailures.length > 0) {
    throw new AggregateError(
      smokeFailure === undefined ? cleanupFailures : [smokeFailure.cause, ...cleanupFailures],
      "Source Desktop smoke cleanup failed",
      { cause: smokeFailure === undefined ? cleanupFailures[0] : smokeFailure.cause },
    );
  }
}

async function verifyIdleRestart(desktopEnvironment: NodeJS.ProcessEnv): Promise<void> {
  const result = await runElectron({ ...desktopEnvironment, LONGO_DESKTOP_SMOKE: "idle-restart" });
  if (result.code !== 0 || result.signal !== null
      || !result.output.includes("[desktop-smoke] idle-restart-complete")
      || result.output.match(/\[desktop-smoke\] java-startup-frame/gu)?.length !== 2
      || result.output.includes(API_KEY)) {
    throw new Error(`Source Desktop authenticated idle restart failed\n${result.output.replaceAll(API_KEY, "[redacted]")}`);
  }
}

async function verifyFullWorkflow(desktopEnvironment: NodeJS.ProcessEnv): Promise<void> {
  const result = await runElectron({
    ...desktopEnvironment,
    LONGO_DESKTOP_SMOKE: "daily-workflow",
  });
  if (result.code !== 0 || result.signal !== null) {
    throw new Error(
      `Source Desktop smoke failed (code=${String(result.code)}, signal=${String(result.signal)})\n${result.output}`,
    );
  }
  const phases = Array.from(result.output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu), match => match[1]);
  const expected = [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "startup-surface-loaded",
    "product-launched",
    "java-startup-frame",
    "renderer-loaded",
    "renderer-ready",
    "daily-task-sent",
    "daily-steering-retained",
    "daily-follow-up-retained",
    "daily-running-inputs-retained",
    "daily-patch-approved",
    "daily-check-approved",
    "daily-steering-consumed",
    "daily-running-inputs-consumed",
    "daily-task-complete",
    "daily-task-brief-saved",
    "daily-usage-evidence",
    "daily-review-feedback-sent",
    "daily-review-feedback-patch-approved",
    "daily-review-feedback-check-approved",
    "daily-review-feedback-complete",
    "daily-task-brief-reviewed",
    "daily-review-complete",
    "daily-delivery-complete",
    "daily-native-new-task-composer-ready",
    "daily-second-task-approval-visible",
    "daily-background-approval-reachable",
    "daily-background-approval-restored",
    "daily-second-task-check-approved",
    "daily-second-task-complete",
    "daily-second-task-question-visible",
    "daily-background-question-reachable",
    "daily-background-question-restored",
    "daily-second-task-question-answered",
    "daily-second-task-question-complete",
    "daily-lazy-review-open-start",
    "daily-lazy-review-opened",
    "daily-lazy-review-changes-tab",
    "daily-lazy-review-file-opened",
    "daily-lazy-review-restored",
    "daily-task-switch-complete",
    "daily-unsent-draft-written",
    "daily-unsent-draft-persisted",
  ];
  if (JSON.stringify(phases) !== JSON.stringify(expected)) {
    throw new Error(`Source Desktop lifecycle drifted: ${JSON.stringify(phases)}\n${result.output}`);
  }
  const performanceEvidence = parsePerformanceEvidence(result.output);
  const coldStartMs = onlyMetric(performanceEvidence, "cold-start-ms");
  const startupAppReadyMs = onlyMetric(performanceEvidence, "startup-app-ready-ms");
  const startupWorkspaceReadyMs = onlyMetric(performanceEvidence, "startup-workspace-ready-ms");
  const startupSurfaceReadyMs = onlyMetric(performanceEvidence, "startup-surface-ready-ms");
  const startupJavaHostReadyMs = onlyMetric(performanceEvidence, "startup-java-host-ready-ms");
  const startupRendererLoadedMs = onlyMetric(performanceEvidence, "startup-renderer-loaded-ms");
  const taskSwitchDurations = performanceEvidence.get("task-switch-ms") ?? [];
  const taskSwitchDriverDurations = performanceEvidence.get("task-switch-driver-ms") ?? [];
  const taskSwitchLongTaskCount = onlyMetric(performanceEvidence, "task-switch-long-task-count");
  const taskSwitchLongTaskMaxMs = onlyMetric(performanceEvidence, "task-switch-long-task-max-ms");
  const appWorkingSetMb = onlyMetric(performanceEvidence, "app-working-set-mb");
  const rendererWorkingSetMb = onlyMetric(performanceEvidence, "renderer-working-set-mb");
  const rendererUsedJsHeapMb = onlyMetric(performanceEvidence, "renderer-used-js-heap-mb");
  const rendererDomNodes = onlyMetric(performanceEvidence, "renderer-dom-nodes");
  const beforeReviewRendererMb = onlyMetric(
    performanceEvidence,
    "memory-before-review-renderer-working-set-mb",
  );
  const afterReviewRendererMb = onlyMetric(
    performanceEvidence,
    "memory-after-review-renderer-working-set-mb",
  );
  const beforeReviewHeapMb = onlyMetric(
    performanceEvidence,
    "memory-before-review-renderer-used-js-heap-mb",
  );
  const afterReviewHeapMb = onlyMetric(
    performanceEvidence,
    "memory-after-review-renderer-used-js-heap-mb",
  );
  if (coldStartMs > COLD_START_BUDGET_MS) {
    throw new Error(`Source Desktop cold start ${coldStartMs.toFixed(1)}ms exceeded ${String(COLD_START_BUDGET_MS)}ms; `
      + `startup phases app/workspace/surface/Java/Renderer=${startupAppReadyMs}/${startupWorkspaceReadyMs}/`
      + `${startupSurfaceReadyMs}/${startupJavaHostReadyMs}/${startupRendererLoadedMs}ms`);
  }
  if (taskSwitchDurations.length !== 21) {
    throw new Error(`Source Desktop expected twenty-one task-switch samples; received ${String(taskSwitchDurations.length)}`);
  }
  if (taskSwitchDriverDurations.length !== 21) {
    throw new Error(`Source Desktop expected twenty-one task-switch driver samples; received ${String(taskSwitchDriverDurations.length)}`);
  }
  const taskSwitchP95 = percentile(taskSwitchDurations, 0.95);
  const taskSwitchDriverP95 = percentile(taskSwitchDriverDurations, 0.95);
  const taskSwitchMax = Math.max(...taskSwitchDurations);
  // Both task projections and their first revisit settle before measurement,
  // so every recorded sample is a steady-state product navigation contract.
  const warmTaskSwitchDurations = taskSwitchDurations;
  const warmTaskSwitchP95 = percentile(warmTaskSwitchDurations, 0.95);
  if (taskSwitchP95 > TASK_SWITCH_P95_BUDGET_MS || taskSwitchMax > TASK_SWITCH_MAX_BUDGET_MS) {
    throw new Error(
      `Source Desktop task switching regressed: p95=${taskSwitchP95.toFixed(1)}ms, max=${taskSwitchMax.toFixed(1)}ms`,
    );
  }
  if (warmTaskSwitchDurations.length !== 21
      || warmTaskSwitchP95 > WARM_TASK_SWITCH_P95_BUDGET_MS) {
    throw new Error(
      `Source Desktop warm task switching regressed: p95=${warmTaskSwitchP95.toFixed(1)}ms, `
        + `samples=${warmTaskSwitchDurations.map((value) => value.toFixed(1)).join("/")}ms`,
    );
  }
  if (taskSwitchLongTaskCount > TASK_SWITCH_LONG_TASK_COUNT_BUDGET
      || taskSwitchLongTaskMaxMs > TASK_SWITCH_LONG_TASK_MAX_MS) {
    throw new Error(
      `Source Desktop task switching blocked the Renderer: ${taskSwitchLongTaskCount.toFixed(0)} long tasks, max=${taskSwitchLongTaskMaxMs.toFixed(1)}ms`,
    );
  }
  const reviewRetainedHeapMb = afterReviewHeapMb - beforeReviewHeapMb;
  if (appWorkingSetMb > APP_WORKING_SET_BUDGET_MB
      || rendererWorkingSetMb > RENDERER_WORKING_SET_BUDGET_MB) {
    throw new Error(
      `Source Desktop memory regressed: app=${appWorkingSetMb.toFixed(1)}MB, `
        + `Renderer=${rendererWorkingSetMb.toFixed(1)}MB; evidence=${JSON.stringify({
          rendererUsedJsHeapMb, rendererDomNodes, beforeReviewRendererMb, afterReviewRendererMb,
          beforeReviewHeapMb, afterReviewHeapMb, reviewRetainedHeapMb,
        })}`,
    );
  }
  if (rendererUsedJsHeapMb > RENDERER_USED_JS_HEAP_BUDGET_MB
      || rendererDomNodes > RENDERER_DOM_NODE_BUDGET
      || reviewRetainedHeapMb > REVIEW_RETAINED_JS_HEAP_BUDGET_MB) {
    throw new Error(
      `Source Desktop retained-memory regressed: heap=${rendererUsedJsHeapMb.toFixed(1)}MB, `
        + `DOM=${rendererDomNodes.toFixed(0)}, Review retained heap=${reviewRetainedHeapMb.toFixed(1)}MB`,
    );
  }
  // Preserve validated phase evidence even if a later independent lifecycle
  // scenario fails. This is deliberately not a full-workflow success marker.
  process.stdout.write(`[desktop-gates] daily-performance-passed:${JSON.stringify({
    coldStartMs, startupJavaHostReadyMs, samples: taskSwitchDurations.length,
    taskSwitchP95, taskSwitchDriverP95, taskSwitchLongTaskCount,
    rendererWorkingSetMb, rendererUsedJsHeapMb, rendererDomNodes, reviewRetainedHeapMb,
  })}\n`);
  const expectedSelectedSession = result.output.match(/^\[desktop-smoke\] daily-navigation:([^\r\n]+)$/mu)?.[1];
  if (expectedSelectedSession === undefined) {
    throw new Error(`Source Desktop did not publish its exact selected task identity\n${result.output}`);
  }
  const workspaceState = JSON.parse(
    await readFile(join(userData, "workspace-state.json"), "utf8"),
  ) as unknown;
  if (!isRecord(workspaceState)
      || !Array.isArray(workspaceState.workspaces)
      || !isRecord(workspaceState.workspaces[0])
      || workspaceState.workspaces[0].sessionId !== expectedSelectedSession) {
    throw new Error("Source Desktop did not persist the exact selected task navigation");
  }
  const resumeResult = await runElectron({
    ...desktopEnvironment,
    LONGO_DESKTOP_SMOKE: "session-resume",
  });
  if (resumeResult.code !== 0 || resumeResult.signal !== null) {
    throw new Error(
      `Source Desktop Session resume failed (code=${String(resumeResult.code)}, signal=${String(resumeResult.signal)})\n${resumeResult.output}`,
    );
  }
  const resumePhases = Array.from(
    resumeResult.output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu),
    match => match[1],
  );
  const expectedResumePhases = [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "startup-surface-loaded",
    "product-launched",
    "java-startup-frame",
    "renderer-loaded",
    "renderer-ready",
    "session-structured-prompt-restored",
    "session-unsent-draft-restored",
    "session-resume-complete",
  ];
  if (JSON.stringify(resumePhases) !== JSON.stringify(expectedResumePhases)) {
    throw new Error(`Source Desktop Session resume lifecycle drifted: ${JSON.stringify(resumePhases)}\n${resumeResult.output}`);
  }
  await verifyProjectTaskSwitch(desktopEnvironment);
  await verifyIdleRestart(desktopEnvironment);
  if (result.output.includes(API_KEY)) {
    throw new Error("Source Desktop diagnostics exposed its credential canary");
  }
  if (resumeResult.output.includes(API_KEY)) {
    throw new Error("Source Desktop resume diagnostics exposed its credential canary");
  }
  if (providerRequests !== 11) {
    throw new Error(`Source Desktop expected eleven daily Provider turns; received ${String(providerRequests)}`);
  }
  if (await readFile(join(workspace, "Main.java"), "utf8") !== REVIEWED_SOURCE) {
    throw new Error("Source Desktop did not leave the exact approved source");
  }
  if (git(workspace, ["show", "HEAD:Main.java"]) !== REVIEWED_SOURCE.trimEnd()) {
    throw new Error("Source Desktop did not commit the exact reviewed source");
  }
  if (git(workspace, ["status", "--porcelain"]) !== "") {
    throw new Error("Source Desktop delivery left unexpected workspace changes");
  }
  const retainedDeliveryRecovery = [
    ...new Bun.Glob("delivery-recovery-v1/**/*.json").scanSync({ cwd: sessions, onlyFiles: true }),
  ];
  if (retainedDeliveryRecovery.length !== 0) {
    throw new Error("Source Desktop retained an already committed task delivery checkpoint");
  }
  await verifyRendererCrash(desktopEnvironment);
  const activeHostCrashResult = await runElectron({
    ...desktopEnvironment,
    LONGO_DESKTOP_SMOKE: "active-host-crash",
    LONGO_WORKSPACE: activeHostWorkspace,
    LONGO_SESSION_DIRECTORY: activeHostSessions,
    LONGO_PRODUCT_STATE_FILE: join(activeHostState, "ui.json"),
  });
  if (activeHostCrashResult.code !== 0 || activeHostCrashResult.signal !== null) {
    throw new Error(
      `Source Desktop active Java Host crash smoke failed (code=${String(activeHostCrashResult.code)}, `
        + `signal=${String(activeHostCrashResult.signal)})\n${activeHostCrashResult.output}`,
    );
  }
  const activeHostCrashPhases = Array.from(
    activeHostCrashResult.output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu),
    match => match[1],
  );
  const expectedActiveHostCrashPhases = [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "startup-surface-loaded",
    "product-launched",
    "java-startup-frame",
    "renderer-loaded",
    "renderer-ready",
    "active-host-task-sent",
    "active-host-patch-approved",
    "active-host-change-preserved",
    "active-host-stream-active",
    "active-host-java-crash-injected",
    "java-restart-scheduled:1:250",
    "product-launched",
    "java-startup-frame",
    "renderer-ready",
    "active-host-recovery-required",
    "active-host-interrupted-review",
    "active-host-recovery-continued",
  ];
  if (JSON.stringify(activeHostCrashPhases) !== JSON.stringify(expectedActiveHostCrashPhases)) {
    throw new Error(
      `Source Desktop active Host recovery lifecycle drifted: ${JSON.stringify(activeHostCrashPhases)}\n`
        + activeHostCrashResult.output,
    );
  }
  if (observedProviderRequests() !== 14) {
    throw new Error(`Source Desktop expected fourteen daily/recovery Provider turns; received ${String(providerRequests)}`);
  }
  if (await readFile(join(activeHostWorkspace, "Interrupted.java"), "utf8") !== INTERRUPTED_FINAL_SOURCE) {
    throw new Error("Source Desktop did not preserve the exact interrupted large-file change");
  }
  if (!git(activeHostWorkspace, ["status", "--porcelain"]).includes(" M Interrupted.java")) {
    throw new Error("Source Desktop did not preserve the interrupted workspace change");
  }
  if (activeHostCrashResult.output.includes(API_KEY)) {
    throw new Error("Source Desktop active Host recovery diagnostics exposed its credential canary");
  }
  const providerUnknownResult = await runElectron({
    ...desktopEnvironment,
    LONGO_DESKTOP_SMOKE: "provider-unknown-recovery",
    LONGO_WORKSPACE: providerUnknownWorkspace,
    LONGO_SESSION_DIRECTORY: providerUnknownSessions,
    LONGO_PRODUCT_STATE_FILE: join(providerUnknownState, "ui.json"),
  });
  if (providerUnknownResult.code !== 0 || providerUnknownResult.signal !== null) {
    throw new Error(
      `Source Desktop Provider UNKNOWN recovery failed (code=${String(providerUnknownResult.code)}, `
        + `signal=${String(providerUnknownResult.signal)})\n${providerUnknownResult.output}`,
    );
  }
  const providerUnknownPhases = Array.from(
    providerUnknownResult.output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu),
    match => match[1],
  );
  const expectedProviderUnknownPhases = [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "startup-surface-loaded",
    "product-launched",
    "java-startup-frame",
    "renderer-loaded",
    "renderer-ready",
    "provider-unknown-task-sent",
    "provider-unknown-visible",
    "provider-recovery-prepared",
    "provider-recovery-sent",
    "provider-recovery-complete",
  ];
  if (JSON.stringify(providerUnknownPhases) !== JSON.stringify(expectedProviderUnknownPhases)) {
    throw new Error(
      `Source Desktop Provider UNKNOWN lifecycle drifted: ${JSON.stringify(providerUnknownPhases)}\n`
        + providerUnknownResult.output,
    );
  }
  if (observedProviderRequests() !== 16 || projectSwitchProviderRequests !== 1) {
    throw new Error(`Source Desktop expected sixteen daily/recovery turns plus one isolated project turn; `
      + `received ${String(providerRequests)}/${String(projectSwitchProviderRequests)}`);
  }
  if (titleProviderRequests < 1 || titleProviderRequests > 8) {
    throw new Error(
      `Source Desktop expected one bounded derived-title lane; received ${String(titleProviderRequests)} calls`,
    );
  }
  if (providerUnknownResult.output.includes(API_KEY)) {
    throw new Error("Source Desktop Provider UNKNOWN diagnostics exposed its credential canary");
  }
  if (git(providerUnknownWorkspace, ["status", "--porcelain"]) !== "") {
    throw new Error("Source Desktop Provider UNKNOWN recovery mutated the read-only workspace");
  }
  process.stdout.write(
    `Verified the current-source Electron daily loop with exact steering/follow-up placement and cross-project task resume `
      + `(cold start ${coldStartMs.toFixed(1)}ms), `
      + `startup phases app/workspace/surface/Java/Renderer `
      + `${startupAppReadyMs.toFixed(1)}/${startupWorkspaceReadyMs.toFixed(1)}/`
      + `${startupSurfaceReadyMs.toFixed(1)}/${startupJavaHostReadyMs.toFixed(1)}/`
      + `${startupRendererLoadedMs.toFixed(1)}ms, `
      + `multi-task switching (p95 ${taskSwitchP95.toFixed(1)}ms; `
      + `warm p95 ${warmTaskSwitchP95.toFixed(1)}ms; `
      + `driver p95 ${taskSwitchDriverP95.toFixed(1)}ms; `
      + `samples ${taskSwitchDurations.map((value) => value.toFixed(1)).join("/")}ms; `
      + `${taskSwitchLongTaskCount.toFixed(0)} long tasks), `
      + `working set ${appWorkingSetMb.toFixed(1)}MB app / ${rendererWorkingSetMb.toFixed(1)}MB Renderer, `
      + `Renderer heap ${rendererUsedJsHeapMb.toFixed(1)}MB / ${rendererDomNodes.toFixed(0)} DOM nodes, `
      + `Review delta ${(afterReviewRendererMb - beforeReviewRendererMb).toFixed(1)}MB RSS / `
      + `${reviewRetainedHeapMb.toFixed(1)}MB JS heap, `
      + "exact full-process Session and unsent draft resume, bounded Renderer crash recovery, "
      + "reviewable write-preserving Java Host recovery, and no-replay Provider UNKNOWN recovery.\n",
  );
}

async function verifyRendererCrash(desktopEnvironment: NodeJS.ProcessEnv): Promise<void> {
  const result = await runElectron({
    ...desktopEnvironment,
    LONGO_DESKTOP_SMOKE: "renderer-crash",
    LONGO_SESSION_DIRECTORY: rendererRecoverySessions,
    LONGO_PRODUCT_STATE_FILE: join(rendererRecoveryState, "ui.json"),
  });
  if (result.code !== 0 || result.signal !== null) {
    throw new Error(`Source Desktop Renderer crash smoke failed (code=${String(result.code)}, signal=${String(result.signal)})\n${result.output}`);
  }
  const phases = Array.from(result.output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu), match => match[1]);
  const expected = [
    "main-loaded", "single-instance-acquired", "app-ready", "startup-surface-loaded",
    "product-launched", "java-startup-frame", "renderer-loaded", "renderer-ready",
    "renderer-crash-injected", "renderer-gone", "renderer-ready", "renderer-restart-complete",
  ];
  if (JSON.stringify(phases) !== JSON.stringify(expected)) {
    throw new Error(`Source Desktop Renderer recovery lifecycle drifted: ${JSON.stringify(phases)}\n${result.output}`);
  }
  if (result.output.includes(API_KEY)) throw new Error("Renderer crash diagnostics exposed its credential canary");
}

async function verifyProjectTaskSwitch(desktopEnvironment: NodeJS.ProcessEnv): Promise<void> {
  const switchProvider = projectSwitchProvider;
  if (switchProvider === undefined) throw new Error("Source Desktop project switch Provider is not available");
  const result = await runElectron({
    ...desktopEnvironment,
    LONGO_SESSION_DIRECTORY: projectSwitchSessions,
    LONGO_PRODUCT_STATE_FILE: join(projectSwitchStateRoot, "ui.json"),
    LONGO_BASE_URL: `http://127.0.0.1:${String(switchProvider.port)}/v1/`,
    LONGO_DESKTOP_SMOKE: "project-task-switch",
    LONGO_DESKTOP_SMOKE_TARGET_WORKSPACE: alternateWorkspace,
  });
  if (result.output.includes(API_KEY)) {
    throw new Error("Source Desktop cross-project diagnostics exposed its credential canary");
  }
  const inputObservation = result.output.match(/^\[desktop-smoke\] project-switch-input:.*$/mu)?.[0];
  if (inputObservation !== undefined) process.stdout.write(`${inputObservation}\n`);
  const expected = [
    "main-loaded", "single-instance-acquired", "app-ready", "startup-surface-loaded",
    "product-launched", "java-startup-frame", "renderer-loaded", "renderer-ready",
    "project-switch-task-sent", "project-switch-task-complete", "project-switch-to-target",
    "product-launched", "java-startup-frame", "renderer-ready", "project-switch-catalog-visible",
    "project-switch-task-opened", "product-launched", "java-startup-frame", "renderer-ready",
    "project-switch-task-restored",
  ];
  const phases = Array.from(result.output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu), match => match[1]);
  if (result.code !== 0 || result.signal !== null || JSON.stringify(phases) !== JSON.stringify(expected)) {
    throw new Error(`Source Desktop cross-project task resume failed (code=${String(result.code)}, `
      + `signal=${String(result.signal)}, providerTurns=${String(projectSwitchProviderRequests)}, `
      + `providerTitles=${String(projectSwitchTitleProviderRequests)})\n${result.output}`);
  }
  if (projectSwitchProviderRequests !== 1 || projectSwitchTitleProviderRequests > 1) {
    throw new Error(`Source Desktop project switch Provider dispatch drifted: turns=${String(projectSwitchProviderRequests)}, `
      + `titles=${String(projectSwitchTitleProviderRequests)}`);
  }
}

function toolCallResponse(
  id: string,
  toolName: string,
  argumentsJson: string,
  promptTokens: number,
  cacheHitTokens: number,
  completionTokens: number,
  reasoningTokens: number,
): Response {
  return eventStreamResponse([
    {
      id,
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{
        index: 0,
        delta: {
          role: "assistant",
          reasoning_content: "request one governed operation",
          content: "",
          tool_calls: [{
            index: 0,
            id: `call_${id}`,
            type: "function",
            function: { name: toolName, arguments: argumentsJson },
          }],
        },
        finish_reason: null,
      }],
    },
    {
      id,
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }],
      usage: {
        prompt_tokens: promptTokens,
        completion_tokens: completionTokens,
        total_tokens: promptTokens + completionTokens,
        prompt_cache_hit_tokens: cacheHitTokens,
        prompt_cache_miss_tokens: promptTokens - cacheHitTokens,
        completion_tokens_details: { reasoning_tokens: reasoningTokens },
      },
    },
  ]);
}

function eventStreamResponse(chunks: readonly unknown[]): Response {
  return new Response(
    `${chunks.map((chunk) => `data: ${JSON.stringify(chunk)}\n\n`).join("")}data: [DONE]\n\n`,
    eventStreamHeaders(),
  );
}

function gatedDailyPatchResponse(): Response {
  return new Response(new ReadableStream<Uint8Array>({
    start(controller) {
      dailyInitialProviderStream = controller;
      controller.enqueue(ENCODER.encode(`data: ${JSON.stringify({
        id: "desktop_patch",
        object: "chat.completion.chunk",
        created: 1787529600,
        model: "deepseek-v4-flash",
        choices: [{
          index: 0,
          delta: {
            role: "assistant",
            reasoning_content: "inspect the task while accepting exact run controls",
            content: "",
          },
          finish_reason: null,
        }],
      })}\n\n`));
      if (dailyInitialReleaseRequested) queueMicrotask(releaseDailyPatchResponse);
    },
  }), eventStreamHeaders());
}

function releaseDailyPatchResponse(): void {
  if (dailyInitialProviderReleased) return;
  const controller = dailyInitialProviderStream;
  if (controller === undefined) {
    dailyInitialReleaseRequested = true;
    return;
  }
  dailyInitialProviderReleased = true;
  const chunks = [
    {
      id: "desktop_patch",
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{
        index: 0,
        delta: {
          tool_calls: [{
            index: 0,
            id: "call_desktop_patch",
            type: "function",
            function: { name: "apply_patch", arguments: patchArguments },
          }],
        },
        finish_reason: null,
      }],
    },
    {
      id: "desktop_patch",
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }],
      usage: {
        prompt_tokens: 23,
        completion_tokens: 8,
        total_tokens: 31,
        prompt_cache_hit_tokens: 18,
        prompt_cache_miss_tokens: 5,
        completion_tokens_details: { reasoning_tokens: 4 },
      },
    },
  ];
  // Cancellation can close the provider stream before the approval gate is
  // released. Treat that as an expected terminal race in the fixture; the
  // product has already observed the run boundary and must not fail the smoke
  // process by enqueueing into a closed stream.
  if (controller.desiredSize === null) {
    dailyInitialProviderStream = undefined;
    return;
  }
  for (const chunk of chunks) {
    controller.enqueue(ENCODER.encode(`data: ${JSON.stringify(chunk)}\n\n`));
  }
  controller.enqueue(ENCODER.encode("data: [DONE]\n\n"));
  controller.close();
  dailyInitialProviderStream = undefined;
}

function gatedDailyCandidateResponse(): Response {
  return new Response(new ReadableStream<Uint8Array>({
    start(controller) {
      dailyCandidateProviderStream = controller;
      controller.enqueue(ENCODER.encode(`data: ${JSON.stringify({
        id: "desktop_daily_candidate",
        object: "chat.completion.chunk",
        created: 1787529600,
        model: "deepseek-v4-flash",
        choices: [{
          index: 0,
          delta: {
            role: "assistant",
            reasoning_content: "finish the current request before the retained follow-up",
            content: "",
          },
          finish_reason: null,
        }],
      })}\n\n`));
      if (dailyCandidateReleaseRequested) queueMicrotask(releaseDailyCandidateResponse);
    },
  }), eventStreamHeaders());
}

function releaseDailyCandidateResponse(): void {
  if (dailyCandidateProviderReleased) return;
  const controller = dailyCandidateProviderStream;
  if (controller === undefined) {
    dailyCandidateReleaseRequested = true;
    return;
  }
  dailyCandidateProviderReleased = true;
  const chunks = [
    {
      id: "desktop_daily_candidate",
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{
        index: 0,
        delta: { content: "The minimal Main.java fix and matching check are complete." },
        finish_reason: null,
      }],
    },
    {
      id: "desktop_daily_candidate",
      object: "chat.completion.chunk",
      created: 1787529600,
      model: "deepseek-v4-flash",
      choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
      usage: {
        prompt_tokens: 35,
        completion_tokens: 11,
        total_tokens: 46,
        prompt_cache_hit_tokens: 30,
        prompt_cache_miss_tokens: 5,
        completion_tokens_details: { reasoning_tokens: 5 },
      },
    },
  ];
  for (const chunk of chunks) {
    controller.enqueue(ENCODER.encode(`data: ${JSON.stringify(chunk)}\n\n`));
  }
  controller.enqueue(ENCODER.encode("data: [DONE]\n\n"));
  controller.close();
  dailyCandidateProviderStream = undefined;
}

function eventStreamHeaders(): ResponseInit {
  return {
    status: 200,
    headers: { "Content-Type": "text/event-stream", "Cache-Control": "no-cache" },
  };
}

function initializeGitWorkspace(directory: string, files: readonly string[] = ["Main.java", ".gitignore"]): void {
  git(directory, ["init", "-b", "main"]);
  git(directory, ["config", "user.name", "Longo Product Smoke"]);
  git(directory, ["config", "user.email", "product-smoke@invalid.example"]);
  git(directory, ["add", ...files]);
  git(directory, ["commit", "-m", "Initial fixture"]);
}

function git(directory: string, args: readonly string[]): string {
  const result = spawnSync("git", args, { cwd: directory, encoding: "utf8" });
  if (result.status !== 0) throw new Error(`git ${args.join(" ")} failed: ${result.stderr}`);
  return result.stdout.trimEnd();
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function observedProviderRequests(): number {
  return providerRequests;
}

function parsePerformanceEvidence(output: string): ReadonlyMap<string, readonly number[]> {
  const evidence = new Map<string, number[]>();
  for (const match of output.matchAll(/^\[desktop-perf\] ([a-z0-9-]+)=([0-9]+(?:\.[0-9]+)?)$/gmu)) {
    const name = match[1];
    if (name === undefined) throw new Error("Source Desktop metric name is missing");
    const values = evidence.get(name) ?? [];
    values.push(Number(match[2]));
    evidence.set(name, values);
  }
  return evidence;
}

function onlyMetric(evidence: ReadonlyMap<string, readonly number[]>, name: string): number {
  const values = evidence.get(name);
  const value = values?.[0];
  if (values?.length !== 1 || value === undefined || !Number.isFinite(value)) {
    throw new Error(`Source Desktop expected one ${name} performance sample`);
  }
  return value;
}

function percentile(values: readonly number[], quantile: number): number {
  const ordered = [...values].sort((left, right) => left - right);
  return ordered[Math.ceil(ordered.length * quantile) - 1] ?? Number.POSITIVE_INFINITY;
}

function runElectron(environment: NodeJS.ProcessEnv): Promise<{
  readonly code: number | null;
  readonly signal: NodeJS.Signals | null;
  readonly output: string;
}> {
  return new Promise((resolvePromise, rejectPromise) => {
    const timeoutMs = smokeTimeoutMs(environment);
    const child = spawn(electronExecutable, [
      ".",
      "--user-data-dir=" + userData,
      "--password-store=basic",
      ...(process.platform === "darwin" ? ["--use-mock-keychain"] : []),
    ], {
      cwd: packageDirectory,
      env: environment,
      shell: false,
      stdio: ["ignore", "pipe", "pipe"],
      windowsHide: true,
    });
    const chunks: Buffer[] = [];
    let outputTail = "";
    let progressTail = "";
    const observedReleaseGates = new Set<SmokeReleaseGate>();
    let outputBytes = 0;
    let settled = false;
    let failure: Error | undefined;
    let cleanupTimeout: ReturnType<typeof setTimeout> | undefined;
    const cleanupFailures: unknown[] = [];
    const finish = (code: number | null = null, signal: NodeJS.Signals | null = null) => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      clearTimeout(cleanupTimeout);
      const output = Buffer.concat(chunks).toString("utf8");
      if (cleanupFailures.length > 0) {
        rejectPromise(new AggregateError(
          failure === undefined ? cleanupFailures : [failure, ...cleanupFailures],
          (failure?.message ?? "Source Desktop smoke cleanup failed") + "\n" + output,
          { cause: failure ?? cleanupFailures[0] },
        ));
      } else if (failure !== undefined) {
        rejectPromise(new Error(failure.message + "\n" + output, { cause: failure }));
      } else {
        resolvePromise({ code, signal, output });
      }
    };
    const destroyOwnedPipes = () => {
      for (const pipe of [child.stdout, child.stderr]) {
        try { pipe.destroy(); } catch (cause) { cleanupFailures.push(cause); }
      }
    };
    const armCleanupDeadline = () => {
      if (settled || cleanupTimeout !== undefined) return;
      cleanupTimeout = setTimeout(() => {
        if (settled) return;
        cleanupFailures.push(new Error("Source Desktop child or output cleanup did not settle"));
        destroyOwnedPipes();
        // Releasing our handle is not evidence that the child or Java stopped.
        // The rejected entry preserves the fixture for that uncertain owner.
        try { child.unref(); } catch (cause) { cleanupFailures.push(cause); }
        finish();
      }, SMOKE_CLEANUP_TIMEOUT_MS);
    };
    const stop = (cause: Error) => {
      if (settled || failure !== undefined) return;
      failure = cause;
      clearTimeout(timeout);
      armCleanupDeadline();
      destroyOwnedPipes();
      try {
        child.kill("SIGKILL");
      } catch (cleanupFailure) {
        cleanupFailures.push(cleanupFailure);
      }
    };
    const append = (chunk: Buffer) => {
      if (settled || failure !== undefined) return;
      outputBytes += chunk.length;
      if (outputBytes > MAX_OUTPUT_BYTES) {
        stop(new Error("Source Desktop smoke output exceeded its bound"));
      } else {
        chunks.push(chunk);
        if (process.env.LONGO_DESKTOP_SMOKE_TRACE === "1") {
          // Forward only the harness's fixed, credential-free progress lines.
          // Raw Host and Renderer diagnostics remain in the bounded result.
          const lines = (progressTail + chunk.toString("utf8")).split("\n");
          progressTail = (lines.pop() ?? "").slice(-4_096);
          for (const line of lines) {
            if (/^\[desktop-probe\] /u.test(line)) process.stdout.write(line + "\n");
          }
        }
        const appendedOutput = outputTail + chunk.toString("utf8");
        try {
          for (const gate of newlyObservedReleaseGates(appendedOutput, observedReleaseGates)) {
            observedReleaseGates.add(gate);
            if (gate === "initial-response") releaseDailyPatchResponse();
            else releaseDailyCandidateResponse();
          }
        } catch (cause) {
          stop(cause instanceof Error ? cause : new Error("Source Desktop output callback failed", { cause }));
        }
        outputTail = appendedOutput.slice(-4_096);
      }
    };
    const observeError = (cause: Error) => {
      if (settled) return;
      if (failure === undefined) stop(cause);
      else cleanupFailures.push(cause);
    };
    child.stdout.on("data", append);
    child.stderr.on("data", append);
    child.stdout.on("error", observeError);
    child.stderr.on("error", observeError);
    child.on("error", observeError);
    child.once("exit", () => {
      if (settled) return;
      clearTimeout(timeout);
      armCleanupDeadline();
    });
    // close observes the exact child's exit and completion of both owned pipes.
    child.once("close", (code, signal) => finish(code, signal));
    const timeout = setTimeout(() => {
      stop(new Error("Source Desktop did not become ready within " + String(timeoutMs) + " ms"));
    }, timeoutMs);
  });
}

function smokeTimeoutMs(environment: NodeJS.ProcessEnv): number {
  // Daily workflow intentionally covers two complete tasks, Review feedback,
  // approval/question routing, 21 independently budgeted navigation samples,
  // lazy Diff loading and draft persistence. Its process deadline is a harness
  // liveness bound, not a product performance budget; the user-facing startup,
  // navigation, long-task and memory budgets remain independently enforced.
  if (environment.LONGO_DESKTOP_SMOKE === "daily-workflow") {
    return DAILY_WORKFLOW_TIMEOUT_MS;
  }
  if (environment.LONGO_DESKTOP_SMOKE === "active-host-crash") {
    return 240_000;
  }
  return TIMEOUT_MS;
}
