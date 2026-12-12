import { spawn, spawnSync } from "node:child_process";
import { existsSync } from "node:fs";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import { buildSourceDesktopArtifacts } from "./source-smoke-artifacts.js";

if (process.platform === "win32") {
  process.stdout.write("Source onboarding Provider smoke is not available on Windows; packaged layout is checked separately.\n");
  process.exit(0);
}

const MAX_OUTPUT_BYTES = 262_144;
const TIMEOUT_MS = 120_000;
const READY_KEY = "source-onboarding-ready-canary";
const REJECTED_KEY = "source-onboarding-rejected-canary";
const OFFLINE_KEY = "source-onboarding-offline-canary";
const packageDirectory = resolve(fileURLToPath(new URL("..", import.meta.url)));
const repository = resolve(packageDirectory, "../../..");
const { values: options } = parseArgs({
  args: process.argv.slice(2),
  options: { prepared: { type: "boolean" } },
});
if (!options.prepared) buildSourceDesktopArtifacts(packageDirectory);
const smokeRoot = await mkdtemp(join(tmpdir(), "longo-source-onboarding."));
const workspace = join(smokeRoot, "workspace");
const productRoot = join(smokeRoot, "product");
const productExecutable = join(productRoot, "longo");
const electronExecutable = createRequire(import.meta.url)("electron") as string;
let statusRequests = 0;

const provider = Bun.serve({
  hostname: "127.0.0.1",
  port: 0,
  fetch(request) {
    const url = new URL(request.url);
    if (request.method !== "GET" || url.pathname !== "/v1/models") {
      return new Response("unexpected endpoint", { status: 404 });
    }
    statusRequests += 1;
    if (request.headers.get("authorization") === `Bearer ${OFFLINE_KEY}`) {
      return new Response(JSON.stringify({ error: { message: "temporarily unavailable" } }), {
        status: 503,
        headers: { "Content-Type": "application/json" },
      });
    }
    if (request.headers.get("authorization") !== `Bearer ${READY_KEY}`) {
      return new Response(JSON.stringify({ error: { message: "invalid credential" } }), {
        status: 401,
        headers: { "Content-Type": "application/json" },
      });
    }
    return Response.json({
      object: "list",
      data: [
        { id: "deepseek-flash", object: "model" },
        { id: "deepseek-v4-pro", object: "model" },
      ],
    });
  },
});

try {
  await mkdir(workspace, { recursive: true, mode: 0o700 });
  // Exercise the same complete Product layout as Desktop packaging. A copied
  // standalone launcher beside only a Host wrapper cannot run the Java-owned
  // configuration entrypoint under runtime/jre + runtime/lib and therefore is
  // not a valid source substitute for the shipped product.
  const built = spawnSync(process.execPath, [
    resolve(repository, "scripts/build-terminal-product-distribution.ts"),
    productRoot,
  ], {
    cwd: repository,
    env: process.env,
    encoding: "utf8",
    maxBuffer: 16 * 1024 * 1024,
    windowsHide: true,
  });
  if (built.status !== 0 || built.signal !== null) {
    throw new Error(`Source Product distribution build failed\n${built.stdout}${built.stderr}`);
  }

  const automatic = await runOnboarding("onboarding", "", "automatic");
  assertProcess(automatic, [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "onboarding-ready",
  ], "automatic first run");

  const rejected = await runOnboarding("onboarding-provider-rejected", REJECTED_KEY, "rejected");
  assertProcess(rejected, [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "onboarding-provider-hydration-locked",
    "onboarding-provider-hydration-retry-ready",
    "onboarding-provider-hydrated",
    "onboarding-provider-submitted",
    "onboarding-provider-rejected-retained",
  ], "rejected Provider");
  if (existsSync(join(smokeRoot, "user-data-rejected", "credentials-local-v1.json"))
    || existsSync(join(smokeRoot, "config-rejected", "config.json"))) {
    throw new Error("Rejected Provider onboarding persisted an invalid credential or configuration");
  }

  const offline = await runOnboarding("onboarding-provider-offline", OFFLINE_KEY, "offline");
  assertProcess(offline, [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "onboarding-provider-hydration-locked",
    "onboarding-provider-hydration-retry-ready",
    "onboarding-provider-hydrated",
    "onboarding-provider-submitted",
    "onboarding-provider-offline-option",
    "onboarding-provider-offline",
    "startup-surface-loaded",
    "product-launched",
    "java-startup-frame",
    "renderer-loaded",
    "renderer-ready",
    "onboarding-provider-workbench-ready",
  ], "offline Provider");

  const ready = await runOnboarding("onboarding-provider-ready", READY_KEY, "ready");
  assertProcess(ready, [
    "main-loaded",
    "single-instance-acquired",
    "app-ready",
    "onboarding-provider-hydration-locked",
    "onboarding-provider-hydration-retry-ready",
    "onboarding-provider-hydrated",
    "onboarding-provider-submitted",
    "onboarding-provider-ready",
    "startup-surface-loaded",
    "product-launched",
    "java-startup-frame",
    "renderer-loaded",
    "renderer-ready",
    "onboarding-provider-workbench-ready",
  ], "ready Provider");

  if (statusRequests !== 3) {
    throw new Error(`Source onboarding expected three zero-token Provider checks; received ${String(statusRequests)}`);
  }
  for (const output of [rejected.output, offline.output, ready.output]) {
    if (output.includes(READY_KEY) || output.includes(REJECTED_KEY) || output.includes(OFFLINE_KEY)) {
      throw new Error("Source onboarding diagnostics exposed a credential canary");
    }
  }
  process.stdout.write(
    "Verified automatic Electron first run, rejection retry without persistence, explicit offline continuation, and READY handoff through the real product launcher and Java Product Host.\n",
  );
} finally {
  provider.stop(true);
  await rm(smokeRoot, { recursive: true, force: true });
}

async function runOnboarding(
  mode: "onboarding" | "onboarding-provider-ready" | "onboarding-provider-rejected" | "onboarding-provider-offline",
  apiKey: string,
  identity: string,
): Promise<ProcessResult> {
  const userData = join(smokeRoot, `user-data-${identity}`);
  const config = join(smokeRoot, `config-${identity}`);
  const sessions = join(smokeRoot, `sessions-${identity}`);
  const state = join(smokeRoot, `state-${identity}`);
  await Promise.all([
    mkdir(userData, { recursive: true, mode: 0o700 }),
    mkdir(config, { recursive: true, mode: 0o700 }),
    mkdir(sessions, { recursive: true, mode: 0o700 }),
    mkdir(state, { recursive: true, mode: 0o700 }),
  ]);
  return runElectron({
    ...process.env,
    LONGO_PRODUCT_LAUNCHER: productExecutable,
    LONGO_CONFIG_DIRECTORY: config,
    LONGO_WORKSPACE: workspace,
    LONGO_PROVIDER: "",
    LONGO_MODEL: "",
    LONGO_BASE_URL: `http://127.0.0.1:${String(provider.port)}/v1/`,
    LONGO_MODEL_TIMEOUT_SECONDS: "10",
    LONGO_SESSION_DIRECTORY: sessions,
    LONGO_PRODUCT_STATE_FILE: join(state, "ui.json"),
    LONGO_DESKTOP_SMOKE: mode,
    LONGO_DESKTOP_SMOKE_API_KEY: apiKey,
    DEEPSEEK_API_KEY: "",
  }, userData);
}

interface ProcessResult {
  readonly code: number | null;
  readonly signal: NodeJS.Signals | null;
  readonly output: string;
}

function runElectron(environment: NodeJS.ProcessEnv, userData: string): Promise<ProcessResult> {
  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawn(electronExecutable, [
      ".",
      `--user-data-dir=${userData}`,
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
    let outputBytes = 0;
    let settled = false;
    const timeout = setTimeout(() => {
      child.kill("SIGKILL");
      finish(new Error(`Source onboarding did not settle within ${String(TIMEOUT_MS)} ms`));
    }, TIMEOUT_MS);
    const finish = (
      cause?: Error,
      code: number | null = null,
      signal: NodeJS.Signals | null = null,
    ) => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      const output = Buffer.concat(chunks).toString("utf8");
      if (cause === undefined) resolvePromise({ code, signal, output });
      else rejectPromise(new Error(`${cause.message}\n${output}`, { cause }));
    };
    const append = (chunk: Buffer) => {
      outputBytes += chunk.length;
      if (outputBytes > MAX_OUTPUT_BYTES) {
        child.kill("SIGKILL");
        finish(new Error("Source onboarding output exceeded its bound"));
      } else chunks.push(chunk);
    };
    child.stdout.on("data", append);
    child.stderr.on("data", append);
    child.once("error", finish);
    child.once("close", (code, signal) => finish(undefined, code, signal));
  });
}

function assertProcess(result: ProcessResult, expected: readonly string[], label: string): void {
  if (result.code !== 0 || result.signal !== null) {
    throw new Error(
      `Source onboarding ${label} failed (code=${String(result.code)}, signal=${String(result.signal)})\n${result.output}`,
    );
  }
  const phases = Array.from(
    result.output.matchAll(/^\[desktop-smoke\] ([a-z0-9:-]+)$/gmu),
    (match) => match[1],
  );
  if (JSON.stringify(phases) !== JSON.stringify(expected)) {
    throw new Error(
      `Source onboarding ${label} lifecycle drifted: ${JSON.stringify(phases)}\n${result.output}`,
    );
  }
}
