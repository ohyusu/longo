import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

if (Bun.version !== "1.3.14") {
  throw new Error(`Distribution evidence requires Bun 1.3.14; received ${Bun.version}`);
}
if (process.platform === "win32") {
  throw new Error("The current distribution resource probe supports macOS/Linux ps only");
}
const runtime = process.env.LONGO_BUNDLED_RUNTIME;
if (runtime === undefined || runtime.length === 0) {
  throw new Error("LONGO_BUNDLED_RUNTIME is required");
}

const workspace = await mkdtemp(join(tmpdir(), "longo-distribution-budget-"));
let runtimeDiagnostics = "";
const started = performance.now();
const [{ createTestRenderer }, clientModule] = await Promise.all([
  import("@opentui/core/testing"),
  import("@ohyusu/longo-app-client"),
]);
const moduleLoadMs = performance.now() - started;
const renderer = await createTestRenderer({ width: 120, height: 40 });
await renderer.renderOnce();
const rendererReadyMs = performance.now() - started;
const transport = clientModule.spawnAppServer({
  command: runtime,
  cwd: workspace,
  env: runtimeEnvironment(workspace),
  gracefulExitMilliseconds: 5_000,
  onDiagnostic: (chunk) => {
    runtimeDiagnostics = boundedTail(runtimeDiagnostics + chunk, 16_384);
  },
});
const client = new clientModule.LongoAppClient(transport, {
  clientVersion: "distribution-resource-gate",
});
const cpuSampleWindowMilliseconds = 10_000;

try {
  await client.initialize();
  const fullyInitializedMs = performance.now() - started;
  await Bun.sleep(500);
  const javaRssBytes = await processRssBytes(requiredPid(transport.pid));
  const clientRssBytes = process.memoryUsage().rss;
  const cpuWallStarted = performance.now();
  const clientCpuStarted = process.cpuUsage();
  const javaCpuStarted = await processCpuMilliseconds(requiredPid(transport.pid));
  await Bun.sleep(cpuSampleWindowMilliseconds);
  const clientCpu = process.cpuUsage(clientCpuStarted);
  const javaCpu = await processCpuMilliseconds(requiredPid(transport.pid))
    - javaCpuStarted;
  const wallMicros = (performance.now() - cpuWallStarted) * 1_000;
  const clientCpuMicros = clientCpu.user + clientCpu.system;
  const runtimeCpuMicros = Math.max(0, javaCpu) * 1_000;
  const clientIdleCpuPercent = clientCpuMicros / wallMicros * 100;
  const runtimeIdleCpuPercent = runtimeCpuMicros / wallMicros * 100;
  const idleCpuPercent = clientIdleCpuPercent + runtimeIdleCpuPercent;
  console.log(JSON.stringify({
    moduleLoadMs,
    rendererSetupMs: rendererReadyMs - moduleLoadMs,
    rendererReadyMs,
    runtimeHandshakeMs: fullyInitializedMs - rendererReadyMs,
    fullyInitializedMs,
    clientRssBytes,
    javaRssBytes,
    combinedIdleRssBytes: clientRssBytes + javaRssBytes,
    cpuSampleWindowMilliseconds,
    clientIdleCpuPercent,
    runtimeIdleCpuPercent,
    idleCpuPercent,
  }));
} catch (cause) {
  throw new Error(
    `Bundled Runtime resource candidate failed${runtimeDiagnostics.length === 0 ? "" : `:\n${runtimeDiagnostics}`}`,
    { cause },
  );
} finally {
  await client.shutdown().catch(() => client.close()).catch(() => undefined);
  renderer.renderer.destroy();
  await rm(workspace, { recursive: true, force: true });
}

function boundedTail(value: string, maximum: number): string {
  return value.length <= maximum ? value : value.slice(value.length - maximum);
}

function runtimeEnvironment(workspace: string): Readonly<Record<string, string>> {
  const environment: Record<string, string> = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined) environment[key] = value;
  }
  environment.LONGO_GOLDEN_WORKSPACE = workspace;
  environment.LONGO_RUNTIME_VERSION = "distribution-budget-runtime";
  environment.JAVA_HOME = "/longo/bundled-runtime-does-not-use-java-home";
  environment.PATH = "/usr/bin:/bin";
  return environment;
}

function requiredPid(pid: number | undefined): number {
  if (pid === undefined) throw new Error("Bundled Runtime process has no pid");
  return pid;
}

async function processRssBytes(pid: number): Promise<number> {
  const value = await psValue(pid, "rss=");
  const kibibytes = Number.parseInt(value, 10);
  if (!Number.isSafeInteger(kibibytes) || kibibytes < 1) {
    throw new Error(`ps returned an invalid RSS value: ${JSON.stringify(value)}`);
  }
  return kibibytes * 1_024;
}

async function processCpuMilliseconds(pid: number): Promise<number> {
  const value = await psValue(pid, "time=");
  const [dayText, clockText] = value.includes("-")
    ? value.split("-", 2) as [string, string]
    : ["0", value];
  const parts = clockText.split(":").map(Number);
  if (parts.some((part) => !Number.isFinite(part)) || parts.length < 2
    || parts.length > 3) {
    throw new Error(`ps returned an invalid CPU time: ${JSON.stringify(value)}`);
  }
  const seconds = parts.length === 3
    ? (parts[0] ?? 0) * 3_600 + (parts[1] ?? 0) * 60 + (parts[2] ?? 0)
    : (parts[0] ?? 0) * 60 + (parts[1] ?? 0);
  return (Number(dayText) * 86_400 + seconds) * 1_000;
}

async function psValue(pid: number, field: string): Promise<string> {
  const child = Bun.spawn(["ps", "-o", field, "-p", String(pid)], {
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
  });
  const [stdout, stderr, exitCode] = await Promise.all([
    new Response(child.stdout).text(),
    new Response(child.stderr).text(),
    child.exited,
  ]);
  if (exitCode !== 0) {
    throw new Error(`ps failed for Runtime ${pid}: ${stderr.trim()}`);
  }
  return stdout.trim();
}
