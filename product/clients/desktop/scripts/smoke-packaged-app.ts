import { spawn } from "node:child_process";
import { chmod, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, dirname, isAbsolute, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import {
  JavaHostDiagnostics,
  waitForStartupFrame,
} from "../main/startup-frame.js";
import { assertCredentialAbsent } from "./smoke-credential-scan.js";
import { packagedLayout } from "./packaged-layout.js";
import { isSessionTitleRequest, titleMetadataResponse } from "./smoke-title-provider.js";
import { collectSmokeProcessResult, startupMetricSummary } from "./smoke-process-result.js";
import type { AppResult } from "./smoke-process-result.js";
import { PACKAGED_SMOKE_CREDENTIAL, WINDOWS_REFUSAL_MODE } from "../main/smoke-native-windows.js";
import { hasSuccessfulToolReceipt } from "./smoke-tool-receipt.js";

const MAX_OUTPUT_BYTES = 262_144;
const TIMEOUT_MS = 60_000;
const PACKAGED_COLD_START_P95_BUDGET_MS = 5_000;
const PACKAGED_COLD_START_MAX_BUDGET_MS = 7_500;
const STARTUP_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "startup-surface-loaded",
  "product-launched",
  "java-startup-frame",
  "renderer-loaded",
  "renderer-ready",
]);
const ONBOARDING_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "onboarding-ready",
]);
const HOST_RESTART_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "startup-surface-loaded",
  "product-launched",
  "java-startup-frame",
  "renderer-loaded",
  "renderer-ready",
  "java-crash-injected",
  "java-restart-scheduled:1:250",
  "product-launched",
  "java-startup-frame",
  "renderer-ready",
  "java-restart-complete",
]);
const RENDERER_CRASH_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "startup-surface-loaded",
  "product-launched",
  "java-startup-frame",
  "renderer-loaded",
  "renderer-ready",
  "renderer-crash-injected",
  "renderer-gone",
  "renderer-ready",
  "renderer-restart-complete",
]);
const WINDOW_CLOSE_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "startup-surface-loaded",
  "product-launched",
  "java-startup-frame",
  "renderer-loaded",
  "renderer-ready",
  "window-close-visible",
  "window-close-hidden",
  "window-close-restored",
]);
const OWNER_EXIT_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "startup-surface-loaded",
  "product-launched",
  "java-startup-frame",
  "renderer-loaded",
  "renderer-ready",
  "owner-exit-injected",
]);
const ACTIVE_RUN_CRASH_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "startup-surface-loaded",
  "product-launched",
  "java-startup-frame",
  "renderer-loaded",
  "renderer-ready",
  "active-task-sent",
  "active-stream-visible",
  "active-stream-crash-injected",
  "renderer-gone",
  "renderer-ready",
  "active-streaming-recovered",
  "active-approval-visible",
  "active-approval-crash-injected",
  "renderer-gone",
  "renderer-ready",
  "active-approval-recovered",
  "active-approval-allowed",
  "active-tool-crash-injected",
  "renderer-gone",
  "renderer-ready",
  "active-tool-recovered",
  "active-run-complete",
]);
const WINDOWS_REFUSAL_PHASES = Object.freeze([...STARTUP_PHASES, "windows-default-sandbox-refused"]);
const WINDOWS_ACTIVE_RUN_CRASH_PHASES = Object.freeze([
  ...STARTUP_PHASES,
  "windows-explicit-full-access",
  "active-task-sent",
  "active-stream-visible",
  "active-stream-crash-injected",
  "renderer-gone",
  "renderer-ready",
  "active-streaming-recovered",
  "active-read-tool-recovered",
  "active-run-complete",
]);
const ACTIVE_HOST_CRASH_PHASES = Object.freeze([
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
]);
const WINDOWS_ACTIVE_HOST_CRASH_PHASES = Object.freeze(ACTIVE_HOST_CRASH_PHASES.flatMap((phase) =>
  phase === "active-host-task-sent" ? ["windows-explicit-full-access", phase]
    : phase === "active-host-patch-approved" ? ["active-host-patch-full-access-settled"]
    : phase === "active-host-recovery-continued" ? ["windows-recovery-sandbox-refused"] : [phase]));
const PROJECT_TASK_SWITCH_PHASES = Object.freeze([
  "main-loaded",
  "single-instance-acquired",
  "app-ready",
  "startup-surface-loaded",
  "product-launched",
  "java-startup-frame",
  "renderer-loaded",
  "renderer-ready",
  "project-switch-task-sent",
  "project-switch-task-complete",
  "project-switch-to-target",
  "product-launched",
  "java-startup-frame",
  "renderer-ready",
  "project-switch-catalog-visible",
  "project-switch-task-opened",
  "product-launched",
  "java-startup-frame",
  "renderer-ready",
  "project-switch-task-restored",
]);
const WINDOWS_PROJECT_TASK_SWITCH_PHASES = Object.freeze(PROJECT_TASK_SWITCH_PHASES.flatMap((phase) =>
  phase === "project-switch-task-sent" ? ["windows-explicit-full-access", phase] : [phase]));
const PLACEHOLDER_CREDENTIAL = PACKAGED_SMOKE_CREDENTIAL;
const nativeWindows = process.platform === "win32";
const ENCODER = new TextEncoder();
const desktopRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const layout = packagedLayout(desktopRoot);
const executable = packagedElectronExecutable();
const smokeRoot = await mkdtemp(join(tmpdir(), "longo-desktop-smoke."));
const smokeUserData = join(smokeRoot, "electron-profile");
let activeProviderRequests = 0;
let activeTitleProviderRequests = 0;
let activeProviderStream: ReadableStreamDefaultController<Uint8Array> | undefined;
const activeProvider = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  idleTimeout: 255,
  async fetch(request) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
      return new Response("unexpected endpoint", { status: 404 });
    }
    if (request.headers.get("authorization") !== `Bearer ${PLACEHOLDER_CREDENTIAL}`) {
      return new Response("invalid credential", { status: 401 });
    }
    const payload: unknown = await request.json();
    if (isSessionTitleRequest(payload)) {
      activeTitleProviderRequests += 1;
      return titleMetadataResponse("Verify renderer recovery", "desktop_active_recovery_title");
    }
    activeProviderRequests += 1;
    if (activeProviderRequests === 1) {
      let firstChunkSent = false;
      return new Response(new ReadableStream<Uint8Array>({
        start(controller) {
          activeProviderStream = controller;
        },
        pull(controller) {
          if (firstChunkSent) return;
          firstChunkSent = true;
          controller.enqueue(activeSse({
            id: "desktop_active_recovery_tool",
            object: "chat.completion.chunk",
            created: 1787443200,
            model: "deepseek-v4-flash",
            choices: [{
              index: 0,
              delta: {
                role: "assistant",
                reasoning_content: "retain one Java-authoritative active Run",
                content: "Streaming checkpoint before renderer recovery.",
              },
              finish_reason: null,
            }],
          }));
        },
      }), activeEventStreamHeaders());
    }
    if (activeProviderRequests === 2) {
      if (nativeWindows && !hasSuccessfulToolReceipt(payload, "call_desktop_active_recovery_list", "list_files")) {
        return new Response("native Windows inventory must return a successful authoritative Tool fact", { status: 409 });
      }
      return new Response([
        activeSseText({
          id: "desktop_active_recovery_final",
          object: "chat.completion.chunk",
          created: 1787443201,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: {
              role: "assistant",
              reasoning_content: "verify Electron Renderer recovery",
              content: nativeWindows
                ? "Active Run recovered through streaming and read-only tool execution."
                : "Active Run recovered through streaming, approval, and tool execution.",
            },
            finish_reason: null,
          }],
        }),
        activeSseText({
          id: "desktop_active_recovery_final",
          object: "chat.completion.chunk",
          created: 1787443201,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
          usage: { prompt_tokens: 31, completion_tokens: 9, total_tokens: 40 },
        }),
        "data: [DONE]\n\n",
      ].join(""), activeEventStreamHeaders());
    }
    return new Response("unexpected extra Provider request", { status: 409 });
  },
});
let interruptedProviderRequests = 0;
let interruptedTitleProviderRequests = 0;
let titleRequestsAtRecoveryDispatch: number | undefined;
let interruptedProviderStream: ReadableStreamDefaultController<Uint8Array> | undefined;
let interruptedRecoveryProviderStream: ReadableStreamDefaultController<Uint8Array> | undefined;
const interruptedPatchArguments = JSON.stringify({
  files: [{
    path: "Interrupted.java",
    expectedSha256: "absent",
    content: "final class Interrupted { int value() { return 2; } }\n",
  }],
});
const interruptedProvider = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  idleTimeout: 255,
  async fetch(request) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
      return new Response("unexpected endpoint", { status: 404 });
    }
    if (request.headers.get("authorization") !== `Bearer ${PLACEHOLDER_CREDENTIAL}`) {
      return new Response("invalid credential", { status: 401 });
    }
    const payload: unknown = await request.json();
    if (isSessionTitleRequest(payload)) {
      interruptedTitleProviderRequests += 1;
      return titleMetadataResponse("Verify host recovery", "desktop_active_host_title");
    }
    interruptedProviderRequests += 1;
    if (interruptedProviderRequests === 1) {
      return new Response([
        activeSseText({
          id: "desktop_active_host_patch",
          object: "chat.completion.chunk",
          created: 1787443202,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: {
              role: "assistant",
              reasoning_content: "commit one reviewable change before interruption",
              tool_calls: [{
                index: 0,
                id: "call_desktop_active_host_patch",
                type: "function",
                function: { name: "apply_patch", arguments: interruptedPatchArguments },
              }],
            },
            finish_reason: null,
          }],
        }),
        activeSseText({
          id: "desktop_active_host_patch",
          object: "chat.completion.chunk",
          created: 1787443202,
          model: "deepseek-v4-flash",
          choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }],
          usage: { prompt_tokens: 23, completion_tokens: 7, total_tokens: 30 },
        }),
        "data: [DONE]\n\n",
      ].join(""), activeEventStreamHeaders());
    }
    if (interruptedProviderRequests === 2) {
      if (nativeWindows && !hasSuccessfulToolReceipt(payload, "call_desktop_active_host_patch", "apply_patch")) {
        return new Response("native Windows patch must return a successful authoritative Tool fact", { status: 409 });
      }
      // This is the original Provider turn that is deliberately left open
      // until the Java Host is killed. A recovery action must not reuse it.
      return new Response(new ReadableStream<Uint8Array>({
        start(controller) {
          interruptedProviderStream = controller;
          controller.enqueue(activeSse({
            id: "desktop_active_host_recovery",
            object: "chat.completion.chunk",
            created: 1787443202,
            model: "deepseek-v4-flash",
            choices: [{
              index: 0,
              delta: {
                role: "assistant",
                reasoning_content: "retain an incomplete Java-authoritative task boundary",
                content: "Streaming checkpoint before Java Host recovery.",
              },
              finish_reason: null,
            }],
          }));
        },
      }), activeEventStreamHeaders());
    }
    if (interruptedProviderRequests !== 3) {
      return new Response("recovery must dispatch exactly once after explicit continuation", { status: 409 });
    }
    titleRequestsAtRecoveryDispatch = interruptedTitleProviderRequests;
    // The explicit recovery is a new Provider turn. Keep its first delta
    // visible long enough for the smoke to observe the running boundary; it
    // is not a retry of the interrupted request.
    return new Response(new ReadableStream<Uint8Array>({
      start(controller) {
        interruptedRecoveryProviderStream = controller;
        controller.enqueue(activeSse({
          id: "desktop_active_host_recovery_continuation",
          object: "chat.completion.chunk",
          created: 1787443203,
          model: "deepseek-v4-flash",
          choices: [{
            index: 0,
            delta: {
              role: "assistant",
              reasoning_content: "continue from the verified workspace boundary",
              content: "Recovery continuation is active.",
            },
            finish_reason: null,
          }],
        }));
      },
    }), activeEventStreamHeaders());
  },
});
let projectSwitchProviderRequests = 0;
let projectSwitchTitleProviderRequests = 0;
const projectSwitchProvider = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  idleTimeout: 255,
  async fetch(request) {
    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/chat/completions") {
      return new Response("unexpected endpoint", { status: 404 });
    }
    if (request.headers.get("authorization") !== `Bearer ${PLACEHOLDER_CREDENTIAL}`) {
      return new Response("invalid credential", { status: 401 });
    }
    const payload: unknown = await request.json();
    if (isSessionTitleRequest(payload)) {
      projectSwitchTitleProviderRequests += 1;
      return titleMetadataResponse("Verify project task resume", "desktop_project_switch_title");
    }
    projectSwitchProviderRequests += 1;
    if (projectSwitchProviderRequests !== 1) {
      return new Response("project switch must not redispatch the completed task", { status: 409 });
    }
    return new Response([
      activeSseText({
        id: "desktop_project_switch_final",
        object: "chat.completion.chunk",
        created: 1787443203,
        model: "deepseek-v4-flash",
        choices: [{
          index: 0,
          delta: { role: "assistant", content: "Cross-project task resume is verified." },
          finish_reason: null,
        }],
      }),
      activeSseText({
        id: "desktop_project_switch_final",
        object: "chat.completion.chunk",
        created: 1787443203,
        model: "deepseek-v4-flash",
        choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
        usage: { prompt_tokens: 12, completion_tokens: 7, total_tokens: 19 },
      }),
      "data: [DONE]\n\n",
    ].join(""), activeEventStreamHeaders());
  },
});

try {
  const workspace = join(smokeRoot, "workspace");
  const alternateWorkspace = join(smokeRoot, "alternate-workspace");
  const stateRoot = join(smokeRoot, "state");
  const sessions = join(stateRoot, "sessions");
  const configurationRoot = join(smokeRoot, "configuration");
  const jvmUserHome = join(smokeRoot, "jvm-home");
  const activeHostStateRoot = join(smokeRoot, "active-host-state");
  const activeHostSessions = join(activeHostStateRoot, "sessions");
  const projectSwitchStateRoot = join(smokeRoot, "project-switch-state");
  const projectSwitchSessions = join(projectSwitchStateRoot, "sessions");
  await mkdir(workspace, { recursive: true, mode: 0o700 });
  await mkdir(alternateWorkspace, { recursive: true, mode: 0o700 });
  await mkdir(sessions, { recursive: true, mode: 0o700 });
  await mkdir(configurationRoot, { recursive: true, mode: 0o700 });
  await mkdir(jvmUserHome, { mode: 0o700 });
  await mkdir(activeHostSessions, { recursive: true, mode: 0o700 });
  await mkdir(projectSwitchSessions, { recursive: true, mode: 0o700 });
  await chmod(stateRoot, 0o700);
  await chmod(sessions, 0o700);
  await chmod(configurationRoot, 0o700);
  await chmod(jvmUserHome, 0o700);
  await chmod(activeHostStateRoot, 0o700);
  await chmod(activeHostSessions, 0o700);
  await chmod(projectSwitchStateRoot, 0o700);
  await chmod(projectSwitchSessions, 0o700);

  const environment = {
    ...cleanRoomBaseEnvironment(jvmUserHome),
    LONGO_CONFIG_DIRECTORY: configurationRoot,
    LONGO_WORKSPACE: workspace,
    LONGO_PROVIDER: "deepseek",
    LONGO_MODEL: "deepseek-v4-flash",
    LONGO_DEEPSEEK_REASONING_EFFORT: "high",
    LONGO_SESSION_DIRECTORY: sessions,
    LONGO_PRODUCT_STATE_FILE: join(stateRoot, "ui.json"),
    DEEPSEEK_API_KEY: PLACEHOLDER_CREDENTIAL,
  };
  await writeFile(join(configurationRoot, "config.json"), JSON.stringify({
    schemaVersion: 1,
    provider: "deepseek",
    model: "deepseek-v4-flash",
    deepseekReasoningEffort: "high",
  }) + "\n", { mode: 0o600 });
  const configuredColdStartResult = await runPackagedApp({
    ...cleanRoomBaseEnvironment(jvmUserHome),
    LONGO_CONFIG_DIRECTORY: configurationRoot,
    LONGO_WORKSPACE: workspace,
    LONGO_SESSION_DIRECTORY: sessions,
    LONGO_PRODUCT_STATE_FILE: join(stateRoot, "configured-cold-start-ui.json"),
    DEEPSEEK_API_KEY: PLACEHOLDER_CREDENTIAL,
    LONGO_DESKTOP_SMOKE: "1",
  });
  if (configuredColdStartResult.code !== 0 || configuredColdStartResult.signal !== null) {
    throw new Error(
      `Packaged Desktop configured cold start failed without injected provider/model facts `
      + `(code=${String(configuredColdStartResult.code)}, signal=${String(configuredColdStartResult.signal)})\n`
      + configuredColdStartResult.output,
    );
  }
  assertOrderedExactPhases(configuredColdStartResult.output, STARTUP_PHASES);
  const browserHostDiagnostic = await smokePackagedBrowserHost(environment);
  const onboardingResult = await runPackagedApp({
    ...cleanRoomBaseEnvironment(jvmUserHome),
    LONGO_WORKSPACE: workspace,
    LONGO_SESSION_DIRECTORY: sessions,
    LONGO_CONFIG_DIRECTORY: join(smokeRoot, "onboarding-configuration"),
    LONGO_PRODUCT_STATE_FILE: join(stateRoot, "onboarding-ui.json"),
    LONGO_DESKTOP_SMOKE: "onboarding",
  });
  if (onboardingResult.code !== 0 || onboardingResult.signal !== null) {
    throw new Error(
      `Packaged Desktop onboarding smoke failed (code=${String(onboardingResult.code)}, signal=${String(onboardingResult.signal)})\n${onboardingResult.output}`,
    );
  }
  assertOrderedExactPhases(onboardingResult.output, ONBOARDING_PHASES);
  const result = await runPackagedApp({
    ...environment,
    LONGO_DESKTOP_SMOKE: "1",
  });

  if (result.code !== 0 || result.signal !== null) {
    throw new Error(
      `Packaged Desktop exited unsuccessfully (code=${String(result.code)}, signal=${String(result.signal)})\n${result.output}`,
    );
  }
  assertOrderedExactPhases(result.output, STARTUP_PHASES);
  const restartResult = await runPackagedApp({
    ...environment,
    LONGO_DESKTOP_SMOKE: "host-restart",
  });
  if (restartResult.code !== 0 || restartResult.signal !== null) {
    throw new Error(
      `Packaged Desktop Host restart smoke failed (code=${String(restartResult.code)}, signal=${String(restartResult.signal)})\n${restartResult.output}`,
    );
  }
  assertOrderedExactPhases(restartResult.output, HOST_RESTART_PHASES);
  const rendererCrashResult = await runPackagedApp({
    ...environment,
    LONGO_DESKTOP_SMOKE: "renderer-crash",
  });
  if (rendererCrashResult.code !== 0 || rendererCrashResult.signal !== null) {
    throw new Error(
      `Packaged Desktop Renderer crash smoke failed (code=${String(rendererCrashResult.code)}, signal=${String(rendererCrashResult.signal)})\n${rendererCrashResult.output}`,
    );
  }
  assertOrderedExactPhases(rendererCrashResult.output, RENDERER_CRASH_PHASES);
  const windowCloseResult = process.platform === "darwin"
    ? await runPackagedApp({
      ...environment,
      LONGO_DESKTOP_SMOKE: "window-close",
    })
    : undefined;
  if (windowCloseResult !== undefined) {
    if (windowCloseResult.code !== 0 || windowCloseResult.signal !== null) {
      throw new Error(
        `Packaged Desktop window-close smoke failed (code=${String(windowCloseResult.code)}, signal=${String(windowCloseResult.signal)})\n${windowCloseResult.output}`,
      );
    }
    assertOrderedExactPhases(windowCloseResult.output, WINDOW_CLOSE_PHASES);
  }
  const ownerExitResult = await runPackagedApp({
    ...environment,
    LONGO_DESKTOP_SMOKE: "owner-exit",
  });
  if (ownerExitResult.code !== 0 || ownerExitResult.signal !== null) {
    throw new Error(
      `Packaged Desktop owner-exit smoke failed (code=${String(ownerExitResult.code)}, signal=${String(ownerExitResult.signal)})\n${ownerExitResult.output}`,
    );
  }
  assertOrderedExactPhases(ownerExitResult.output, OWNER_EXIT_PHASES);
  await assertDesktopOwnedHostExited(ownerExitResult.output);
  const windowsRefusalResult = nativeWindows ? await runPackagedApp({
    ...environment,
    LONGO_PRODUCT_STATE_FILE: join(stateRoot, "windows-sandbox-refusal-ui.json"),
    LONGO_BASE_URL: `http://127.0.0.1:${String(activeProvider.port)}/v1/`,
    LONGO_DESKTOP_SMOKE: WINDOWS_REFUSAL_MODE,
  }) : undefined;
  if (windowsRefusalResult !== undefined) {
    if (windowsRefusalResult.code !== 0 || windowsRefusalResult.signal !== null) {
      throw new Error(`Native Windows default sandbox refusal smoke failed\n${windowsRefusalResult.output}`);
    }
    assertOrderedExactPhases(windowsRefusalResult.output, WINDOWS_REFUSAL_PHASES);
    if (activeProviderRequests !== 0 || activeTitleProviderRequests !== 0) {
      throw new Error("Native Windows default sandbox refusal must precede every Provider call");
    }
  }
  let toolReleased = false;
  const activeRunCrashResult = await runPackagedApp({
    ...environment,
    LONGO_BASE_URL: `http://127.0.0.1:${String(activeProvider.port)}/v1/`,
    // Slow cross-architecture CI/VM Renderer recovery can exceed 30 seconds.
    // Keep the authoritative Provider turn alive long enough to prove that a
    // Renderer crash does not cancel or redispatch it.
    LONGO_MODEL_TIMEOUT_SECONDS: "120",
    LONGO_MAX_OUTPUT_TOKENS: "512",
    LONGO_DESKTOP_SMOKE: "active-run-crash",
  }, (output) => {
    if (toolReleased || !output.includes("[desktop-smoke] active-streaming-recovered\n")) return;
    toolReleased = true;
    releaseActiveToolCall();
  });
  if (activeRunCrashResult.code !== 0 || activeRunCrashResult.signal !== null) {
    throw new Error(
      `Packaged Desktop active Run Renderer crash smoke failed (code=${String(activeRunCrashResult.code)}, signal=${String(activeRunCrashResult.signal)})\n${activeRunCrashResult.output}`,
    );
  }
  if (!activeRunCrashResult.output.includes("[desktop-smoke] active-stream-visible\n")) {
    throw new Error(
      `Packaged Desktop did not render the deterministic active stream; Provider port=${String(activeProvider.port)}, requests=${String(activeProviderRequests)}, title requests=${String(activeTitleProviderRequests)}, stream open=${String(activeProviderStream !== undefined)}\n${activeRunCrashResult.output}`,
    );
  }
  assertOrderedExactPhases(activeRunCrashResult.output, nativeWindows ? WINDOWS_ACTIVE_RUN_CRASH_PHASES : ACTIVE_RUN_CRASH_PHASES);
  if (activeProviderRequests !== 2) {
    throw new Error(`Active Renderer crash smoke expected two Provider turns; received ${String(activeProviderRequests)}`);
  }
  if (activeTitleProviderRequests !== 1) {
    throw new Error(`Active Renderer crash smoke expected one isolated title turn; received ${String(activeTitleProviderRequests)}`);
  }
  const activeHostCrashResult = await runPackagedApp({
    ...environment,
    LONGO_SESSION_DIRECTORY: activeHostSessions,
    LONGO_PRODUCT_STATE_FILE: join(activeHostStateRoot, "ui.json"),
    LONGO_BASE_URL: `http://127.0.0.1:${String(interruptedProvider.port)}/v1/`,
    LONGO_MODEL_TIMEOUT_SECONDS: "30",
    LONGO_MAX_OUTPUT_TOKENS: "512",
    LONGO_DESKTOP_SMOKE: "active-host-crash",
  });
  if (activeHostCrashResult.code !== 0 || activeHostCrashResult.signal !== null) {
    throw new Error(
      `Packaged Desktop active Java Host crash smoke failed (code=${String(activeHostCrashResult.code)}, signal=${String(activeHostCrashResult.signal)})\n${activeHostCrashResult.output}`,
    );
  }
  assertOrderedExactPhases(activeHostCrashResult.output, nativeWindows ? WINDOWS_ACTIVE_HOST_CRASH_PHASES : ACTIVE_HOST_CRASH_PHASES);
  if (nativeWindows && await readFile(join(workspace, "Interrupted.java"), "utf8")
      !== "final class Interrupted { int value() { return 2; } }\n") {
    throw new Error("Native Windows explicit Full access patch was not preserved across Host recovery");
  }
  const expectedInterruptedProviderRequests = nativeWindows ? 2 : 3;
  if (interruptedProviderRequests !== expectedInterruptedProviderRequests) {
    throw new Error(
      `Active Host crash smoke expected ${String(expectedInterruptedProviderRequests)} Provider calls; received ${String(interruptedProviderRequests)}`,
    );
  }
  // Title generation follows a settled model response. Only the root task has one:
  // Windows refuses recovery before dispatch; other platforms keep its stream open.
  const expectedTitlesAtRecoveryDispatch = nativeWindows ? undefined : 1;
  if (titleRequestsAtRecoveryDispatch !== expectedTitlesAtRecoveryDispatch || interruptedTitleProviderRequests !== 1) {
    throw new Error(
      `Active Host crash smoke expected one root title and recovery dispatch=${String(!nativeWindows)}; `
      + `before recovery=${String(titleRequestsAtRecoveryDispatch)}, total=${String(interruptedTitleProviderRequests)}`,
    );
  }
  const projectTaskSwitchResult = await runPackagedApp({
    ...environment,
    LONGO_SESSION_DIRECTORY: projectSwitchSessions,
    LONGO_PRODUCT_STATE_FILE: join(projectSwitchStateRoot, "ui.json"),
    LONGO_BASE_URL: `http://127.0.0.1:${String(projectSwitchProvider.port)}/v1/`,
    LONGO_MAX_OUTPUT_TOKENS: "512",
    LONGO_DESKTOP_SMOKE: "project-task-switch",
    LONGO_DESKTOP_SMOKE_TARGET_WORKSPACE: alternateWorkspace,
  });
  if (projectTaskSwitchResult.code !== 0 || projectTaskSwitchResult.signal !== null) {
    throw new Error(
      `Packaged Desktop project task switch smoke failed (code=${String(projectTaskSwitchResult.code)}, signal=${String(projectTaskSwitchResult.signal)})\n${projectTaskSwitchResult.output}`,
    );
  }
  assertOrderedExactPhases(projectTaskSwitchResult.output, nativeWindows ? WINDOWS_PROJECT_TASK_SWITCH_PHASES : PROJECT_TASK_SWITCH_PHASES);
  if (projectSwitchProviderRequests !== 1) {
    throw new Error(
      `Project task switch smoke must preserve one settled Provider dispatch; received ${String(projectSwitchProviderRequests)}`,
    );
  }
  if (projectSwitchTitleProviderRequests > 1) {
    throw new Error(`Project task switch smoke duplicated its cancellable title turn; received ${String(projectSwitchTitleProviderRequests)}`);
  }
  const coldStartResults = [
    configuredColdStartResult,
    result,
    restartResult,
    rendererCrashResult,
    ...(windowCloseResult === undefined ? [] : [windowCloseResult]),
    ownerExitResult,
    ...(windowsRefusalResult === undefined ? [] : [windowsRefusalResult]),
    activeRunCrashResult,
    activeHostCrashResult,
    projectTaskSwitchResult,
  ];
  const coldStartOutputs = coldStartResults.map((sample) => sample.output);
  await assertCredentialAbsent(smokeRoot, PLACEHOLDER_CREDENTIAL, [
    ...coldStartOutputs, onboardingResult.output, browserHostDiagnostic,
  ]);
  const coldStartSamples = coldStartOutputs.map((output) => exactPerformanceMetric(output, "cold-start-ms"));
  const packagedColdStartP95Ms = percentile(coldStartSamples, 0.95);
  const packagedColdStartMaxMs = Math.max(...coldStartSamples);
  const expectedSampleCount = process.platform === "darwin" || nativeWindows ? 9 : 8;
  if (coldStartSamples.length !== expectedSampleCount
      || packagedColdStartP95Ms > PACKAGED_COLD_START_P95_BUDGET_MS
      || packagedColdStartMaxMs > PACKAGED_COLD_START_MAX_BUDGET_MS) {
    throw new Error(
      `Packaged Desktop cold start regressed: p95=${packagedColdStartP95Ms.toFixed(1)}ms, `
        + `max=${packagedColdStartMaxMs.toFixed(1)}ms, samples=${coldStartSamples
          .map((value) => value.toFixed(1)).join("/")}ms`,
    );
  }
  const platformLifecycle = process.platform === "darwin"
    ? ", plus macOS background retention"
    : nativeWindows ? ", plus native Windows default sandbox refusal and explicit Full access fixture tasks (no command sandbox qualification)" : "";
  const hostRecovery = nativeWindows
    ? "idle Java Host recovery, interrupted-change review and refused recovery admission"
    : "idle/active Java Host recovery";
  process.stdout.write(
    `Verified packaged Browser Host, Desktop startup (p95 ${packagedColdStartP95Ms.toFixed(1)}ms; samples ${coldStartSamples.map((value) => value.toFixed(1)).join("/")}ms), exact cross-project task resume, active/idle Renderer recovery, ${hostRecovery}, and crash-time owner reaping${platformLifecycle}: ${basename(executable)} -> shared renderer -> bundled Java Host\n`,
  );
} finally {
  try {
    activeProviderStream?.close();
  } catch {
    // The killed Java process can close its HTTP stream before cleanup.
  }
  try {
    interruptedProviderStream?.close();
    interruptedRecoveryProviderStream?.close();
  } catch {
    // Expected when the active Java Host is killed mid-response.
  }
  activeProvider.stop(true);
  interruptedProvider.stop(true);
  projectSwitchProvider.stop(true);
  if (process.env.LONGO_DESKTOP_SMOKE_KEEP_ROOT === "1") {
    process.stderr.write(`Preserved packaged Desktop smoke root: ${smokeRoot}\n`);
  } else {
    await rm(smokeRoot, { recursive: true, force: true });
  }
}

function exactPerformanceMetric(output: string, name: string): number {
  const values = [...output.matchAll(new RegExp(
    `^\\[desktop-perf\\] ${name}=([0-9]+(?:\\.[0-9]+)?)$`,
    "gmu",
  ))].map((match) => Number(match[1]));
  const value = values[0];
  if (values.length !== 1 || value === undefined || !Number.isFinite(value)) {
    throw new Error(`Packaged Desktop expected one ${name} performance sample`);
  }
  return value;
}

function percentile(values: readonly number[], quantile: number): number {
  const ordered = [...values].sort((left, right) => left - right);
  return ordered[Math.ceil(ordered.length * quantile) - 1] ?? Number.POSITIVE_INFINITY;
}

function cleanRoomBaseEnvironment(jvmUserHome: string): NodeJS.ProcessEnv {
  const quote = jvmUserHome.includes('"') ? "'" : '"';
  if (jvmUserHome.includes(quote) || /[\u0000-\u001f\u007f]/u.test(jvmUserHome)) {
    throw new Error("Packaged smoke JVM home contains unsupported quotation marks or control characters");
  }
  const environment: NodeJS.ProcessEnv = {};
  for (const [key, value] of Object.entries(process.env)) {
    // Each scenario owns its configuration, execution mode and test credentials.
    const name = key.toUpperCase();
    if (value !== undefined && !name.startsWith("LONGO_") && ![
      "JAVA_HOME", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
      "NODE", "NODE_OPTIONS", "NODE_PATH", "PATH",
      "DEEPSEEK_API_KEY", "OPENAI_API_KEY", "OPENAI_COMPATIBLE_API_KEY", "ZHIPU_API_KEY", "ANTHROPIC_API_KEY",
    ].includes(name)) environment[key] = value;
  }
  environment.JAVA_HOME = process.platform === "win32"
    ? "C:\\longo\\missing-system-jdk"
    : "/longo/missing-system-jdk";
  environment.PATH = process.platform === "win32"
    ? `${process.env.SystemRoot ?? "C:\\Windows"}\\System32;${process.env.SystemRoot ?? "C:\\Windows"}`
    : "/usr/bin:/bin";
  // A release build must ignore development launch overrides even when they
  // resolve to an executable. Accepting either would replace the packaged
  // Java Product Host with an ambient second authority.
  const authorityTrap = process.platform === "win32"
    ? `${process.env.SystemRoot ?? "C:\\Windows"}\\System32\\where.exe`
    : "/usr/bin/false";
  environment.LONGO_PRODUCT_LAUNCHER = authorityTrap;
  environment.LONGO_HOST_LAUNCHER = authorityTrap;
  // Keep ownership metadata local to this smoke run across every Host restart.
  environment.JDK_JAVA_OPTIONS = `${quote}-Duser.home=${jvmUserHome}${quote}`;
  return environment;
}


async function smokePackagedBrowserHost(environment: NodeJS.ProcessEnv): Promise<string> {
  const launch = packagedJavaHostLaunch([
    "--no-open",
    "--startup-frame=json",
  ]);
  const child = spawn(launch.executable, launch.arguments, {
    cwd: desktopRoot,
    env: {
      ...environment,
      LONGO_AVAILABLE_PROVIDERS: "deepseek",
    },
    shell: false,
    stdio: ["pipe", "pipe", "pipe"],
    windowsHide: true,
  });
  const diagnostics = new JavaHostDiagnostics();
  try {
    const startup = await waitForStartupFrame(child, diagnostics);
    const origin = `http://127.0.0.1:${String(startup.port)}`;
    const page = await fetch(`${origin}/`, {
      redirect: "error",
      signal: AbortSignal.timeout(10_000),
    });
    const html = await page.text();
    if (!page.ok || !/^text\/html(?:;|$)/iu.test(page.headers.get("content-type") ?? "")
        || !html.includes('id="root"') || !html.includes("bootstrap.js")) {
      throw new Error("Packaged Browser Host did not serve the shared Renderer entry point");
    }
    const contentSecurityPolicy = page.headers.get("content-security-policy") ?? "";
    if (!contentSecurityPolicy.includes("default-src 'self'")
        || !contentSecurityPolicy.includes("connect-src 'self'")) {
      throw new Error("Packaged Browser Host did not publish the expected local CSP");
    }
    const bootstrap = await fetch(`${origin}/_bootstrap`, {
      method: "POST",
      headers: {
        "Content-Type": "text/plain",
        Origin: origin,
      },
      body: startup.capability,
      redirect: "error",
      signal: AbortSignal.timeout(10_000),
    });
    const setCookie = bootstrap.headers.get("set-cookie") ?? "";
    const cookie = setCookie.split(";", 1)[0] ?? "";
    if (bootstrap.status !== 204 || !cookie.startsWith(`longo_browser_session_${String(startup.port)}=`)
        || !/;\s*HttpOnly(?:;|$)/iu.test(setCookie)
        || !/;\s*SameSite=Strict(?:;|$)/iu.test(setCookie)) {
      throw new Error("Packaged Browser Host did not settle one secure bootstrap session");
    }
    const session = await fetch(`${origin}/_session`, {
      method: "POST",
      headers: { Cookie: cookie, Origin: origin },
      redirect: "error",
      signal: AbortSignal.timeout(10_000),
    });
    if (session.status !== 204) {
      throw new Error("Packaged Browser Host session could not authenticate the shared Renderer");
    }
    const replay = await fetch(`${origin}/_bootstrap`, {
      method: "POST",
      headers: { "Content-Type": "text/plain", Origin: origin },
      body: startup.capability,
      redirect: "error",
      signal: AbortSignal.timeout(10_000),
    });
    if (replay.status !== 403) {
      throw new Error("Packaged Browser Host accepted a consumed bootstrap capability");
    }
    return diagnostics.render();
  } finally {
    await terminateProcess(child);
  }
}

async function terminateProcess(child: ReturnType<typeof spawn>): Promise<void> {
  if (child.exitCode !== null || child.signalCode !== null) return;
  child.kill("SIGTERM");
  await new Promise<void>((resolvePromise) => {
    let settled = false;
    const finish = () => {
      if (settled) return;
      settled = true;
      clearTimeout(forceKill);
      clearTimeout(giveUp);
      child.off("exit", finish);
      resolvePromise();
    };
    const forceKill = setTimeout(() => {
      if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
    }, 5_000);
    const giveUp = setTimeout(finish, 7_000);
    child.once("exit", finish);
  });
}

async function runPackagedApp(
  environment: NodeJS.ProcessEnv,
  onOutput?: (output: string) => void,
): Promise<AppResult> {
  const timeoutMs = smokeTimeoutMs(environment);
  const mode = environment.LONGO_DESKTOP_SMOKE;
  const intentionalLinuxCrash = process.platform === "linux"
    && (mode === "renderer-crash" || mode === "active-run-crash");
  // Large Chromium cores can keep the kernel waiting for the system collector.
  // Keep ELF crash notes and the real fault/exit status for these synthetic crashes.
  const command = intentionalLinuxCrash ? "/bin/sh" : executable;
  const prefix = intentionalLinuxCrash ? [
    "-ec", 'if [ -e /proc/self/coredump_filter ]; then printf "0\\n" > /proc/self/coredump_filter; fi; exec "$@"',
    "desktop-crash-smoke", executable,
  ] : [];
  const child = spawn(command, [
    ...prefix,
    `--user-data-dir=${smokeUserData}`,
    // This is an isolated, disposable profile containing no user secrets.
    // Avoid touching macOS Keychain from repeatedly rebuilt ad-hoc smoke
    // bundles; production launches retain Chromium's secure OS backend.
    "--password-store=basic",
    ...(process.platform === "darwin" ? ["--use-mock-keychain"] : []),
  ], {
    cwd: desktopRoot,
    env: environment,
    shell: false,
    stdio: ["ignore", "pipe", "pipe"],
    windowsHide: true,
  });
  const result = await collectSmokeProcessResult(child, timeoutMs, MAX_OUTPUT_BYTES, onOutput);
  const timings = startupMetricSummary(result.output);
  if (timings.length > 0) {
    const normalMode = environment.LONGO_PROVIDER === undefined ? "saved-configuration" : "normal";
    process.stdout.write(`[desktop-startup] ${mode === "1" ? normalMode : mode} ${timings}\n`);
  }
  return result;
}

async function assertDesktopOwnedHostExited(output: string): Promise<void> {
  const match = /^\[desktop-owner-pid\] ([1-9][0-9]*)$/mu.exec(output);
  if (match?.[1] === undefined) {
    throw new Error(`Owner-exit smoke did not report the exact Java Host PID\n${output}`);
  }
  const pid = Number(match[1]);
  if (!Number.isSafeInteger(pid)) {
    throw new Error(`Owner-exit smoke reported an invalid Java Host PID: ${match[1]}`);
  }
  const deadline = Date.now() + 5_000;
  while (processAlive(pid) && Date.now() < deadline) {
    await Bun.sleep(50);
  }
  if (processAlive(pid)) {
    throw new Error(`Java Product Host ${String(pid)} survived its Desktop owner`);
  }
}

function processAlive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (cause) {
    return (cause as NodeJS.ErrnoException).code !== "ESRCH";
  }
}

function smokeTimeoutMs(environment: NodeJS.ProcessEnv): number {
  const mode = environment.LONGO_DESKTOP_SMOKE;
  if (mode === "active-run-crash") return 240_000;
  if (mode === "active-host-crash") return 120_000;
  if (mode === "project-task-switch") return 120_000;
  return TIMEOUT_MS;
}

function releaseActiveToolCall(): void {
  const controller = activeProviderStream;
  if (controller === undefined) throw new Error("Active Provider stream was not established");
  controller.enqueue(activeSse({
    id: "desktop_active_recovery_tool",
    object: "chat.completion.chunk",
    created: 1787443200,
    model: "deepseek-v4-flash",
    choices: [{
      index: 0,
      delta: {
        tool_calls: [{
          index: 0,
          id: nativeWindows ? "call_desktop_active_recovery_list" : "call_desktop_active_recovery_sleep",
          type: "function",
          function: nativeWindows
            ? { name: "list_files", arguments: JSON.stringify({ path: "", maxResults: 16 }) }
            : { name: "run_command", arguments: JSON.stringify({ argv: ["/bin/sleep", "5"], timeoutSeconds: 10 }) },
        }],
      },
      finish_reason: null,
    }],
  }));
  controller.enqueue(activeSse({
    id: "desktop_active_recovery_tool",
    object: "chat.completion.chunk",
    created: 1787443200,
    model: "deepseek-v4-flash",
    choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }],
    usage: { prompt_tokens: 23, completion_tokens: 7, total_tokens: 30 },
  }));
  controller.enqueue(ENCODER.encode("data: [DONE]\n\n"));
  controller.close();
  activeProviderStream = undefined;
}

function activeSse(value: unknown): Uint8Array {
  return ENCODER.encode(activeSseText(value));
}

function activeSseText(value: unknown): string {
  return `data: ${JSON.stringify(value)}\n\n`;
}

function activeEventStreamHeaders(): ResponseInit {
  return {
    status: 200,
    headers: {
      "Content-Type": "text/event-stream",
      "Cache-Control": "no-cache",
    },
  };
}

function assertOrderedExactPhases(output: string, expected: readonly string[]): void {
  const observed = Array.from(
    output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu),
    (match) => match[1],
  );
  if (observed.length !== expected.length
      || observed.some((phase, index) => phase !== expected[index])) {
    throw new Error(
      `Packaged Desktop emitted invalid lifecycle phases: ${JSON.stringify(observed)}\n${output}`,
    );
  }
}

function packagedElectronExecutable(): string {
  const override = process.env.LONGO_DESKTOP_EXECUTABLE?.trim();
  if (override !== undefined && override.length > 0) {
    if (!isAbsolute(override)) {
      throw new Error("LONGO_DESKTOP_EXECUTABLE must be an absolute path");
    }
    if (resolve(override) !== resolve(layout.electronExecutable)) {
      throw new Error("LONGO_DESKTOP_EXECUTABLE must identify the same candidate as the packaged Java Host");
    }
    return layout.electronExecutable;
  }
  return layout.electronExecutable;
}

function packagedJavaHostLaunch(arguments_: readonly string[]): {
  readonly executable: string;
  readonly arguments: readonly string[];
} {
  return Object.freeze({
    executable: layout.javaExecutable,
    arguments: Object.freeze([
      "-Xms16m",
      "-Xmx4g",
      "-Xshare:on",
      "-XX:+UseSerialGC",
      "-XX:TieredStopAtLevel=1",
      "-Dfile.encoding=UTF-8",
      "-Djava.awt.headless=true",
      "-cp",
      layout.runtimeLibraries,
      "io.github.ohyusu.longo.web.LongoWebMain",
      ...arguments_,
    ]),
  });
}
