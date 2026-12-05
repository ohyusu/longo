import { fileURLToPath } from "node:url";

if (Bun.version !== "1.3.14") {
  throw new Error(`Distribution evidence requires Bun 1.3.14; received ${Bun.version}`);
}

const candidate = fileURLToPath(new URL("./distribution-candidate.ts", import.meta.url));
const trials: Trial[] = [];
for (let index = 0; index < 3; index++) {
  const child = Bun.spawn([process.execPath, "run", candidate], {
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
    env: process.env,
  });
  const [stdout, stderr, exitCode] = await Promise.all([
    new Response(child.stdout).text(),
    new Response(child.stderr).text(),
    child.exited,
  ]);
  if (exitCode !== 0) {
    throw new Error(`Distribution resource trial ${index + 1} failed: ${stderr}`);
  }
  trials.push(JSON.parse(stdout) as Trial);
}

const renderer = trials.map((trial) => trial.rendererReadyMs);
const initialized = trials.map((trial) => trial.fullyInitializedMs);
const rss = trials.map((trial) => trial.combinedIdleRssBytes);
const cpu = trials.map((trial) => trial.idleCpuPercent);
const clientCpu = trials.map((trial) => trial.clientIdleCpuPercent);
const runtimeCpu = trials.map((trial) => trial.runtimeIdleCpuPercent);
const evidence = {
  schemaVersion: 3,
  generatedAt: new Date().toISOString(),
  environment: {
    platform: process.platform,
    architecture: process.arch,
    bun: Bun.version,
    trials: trials.length,
    cpuSampleWindowMilliseconds: 10_000,
    isolation: "fresh headless OpenTUI renderer, SDK client and bundled jlink Runtime per trial",
  },
  summary: {
    rendererReadyP50Ms: median(renderer),
    rendererReadyMaxMs: Math.max(...renderer),
    fullyInitializedP50Ms: median(initialized),
    fullyInitializedMaxMs: Math.max(...initialized),
    combinedIdleRssP50Bytes: median(rss),
    combinedIdleRssMaxBytes: Math.max(...rss),
    clientIdleCpuP50Percent: median(clientCpu),
    clientIdleCpuMaxPercent: Math.max(...clientCpu),
    runtimeIdleCpuP50Percent: median(runtimeCpu),
    runtimeIdleCpuMaxPercent: Math.max(...runtimeCpu),
    idleCpuP50Percent: median(cpu),
    idleCpuMaxPercent: Math.max(...cpu),
  },
  trials,
};

const failures: string[] = [];
if (evidence.summary.rendererReadyMaxMs >= 800) {
  failures.push(`headless renderer ready max ${evidence.summary.rendererReadyMaxMs}ms must be <800ms`);
}
if (evidence.summary.combinedIdleRssMaxBytes >= 250 * 1_048_576) {
  failures.push(`combined idle RSS max ${evidence.summary.combinedIdleRssMaxBytes} must be <250MiB`);
}
if (evidence.summary.idleCpuP50Percent >= 1) {
  failures.push(`idle CPU p50 ${evidence.summary.idleCpuP50Percent}% must be <1%`);
}
console.log(JSON.stringify(evidence, null, 2));
if (failures.length > 0) {
  throw new Error(`Distribution resource gate failed:\n${failures.join("\n")}`);
}
console.log("Headless renderer + SDK client + jlink Runtime resource gate passed");

function median(values: readonly number[]): number {
  const ordered = [...values].sort((left, right) => left - right);
  return ordered[Math.floor(ordered.length / 2)] ?? 0;
}

interface Trial {
  readonly moduleLoadMs: number;
  readonly rendererSetupMs: number;
  readonly rendererReadyMs: number;
  readonly runtimeHandshakeMs: number;
  readonly fullyInitializedMs: number;
  readonly clientRssBytes: number;
  readonly javaRssBytes: number;
  readonly combinedIdleRssBytes: number;
  readonly cpuSampleWindowMilliseconds: number;
  readonly clientIdleCpuPercent: number;
  readonly runtimeIdleCpuPercent: number;
  readonly idleCpuPercent: number;
}
