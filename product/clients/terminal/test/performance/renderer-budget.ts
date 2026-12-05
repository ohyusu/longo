import { fileURLToPath } from "node:url";

if (Bun.version !== "1.3.14") {
  throw new Error("Renderer budget requires Bun 1.3.14");
}

const TRIALS = 3;
const TIMEOUT_MS = 120_000;
const probe = fileURLToPath(new URL("./renderer-probe.ts", import.meta.url));

async function measure(): Promise<Record<string, unknown>> {
  const child = Bun.spawn([process.execPath, "run", probe], {
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
  });
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    child.kill("SIGKILL");
  }, TIMEOUT_MS);
  try {
    const [stdout, stderr, code] = await Promise.all([
      new Response(child.stdout).text(),
      new Response(child.stderr).text(),
      child.exited,
    ]);
    if (timedOut || code !== 0) {
      throw new Error("Renderer probe " + (timedOut ? "timed out" : "failed: " + code) + ": " + stderr.slice(-4096));    }
    return object(JSON.parse(stdout), "renderer probe");
  } finally {
    clearTimeout(timer);
  }
}

function object(value: unknown, name: string): Record<string, unknown> {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new Error("Invalid " + name + " evidence");  }
  return value as Record<string, unknown>;
}

function metric(value: unknown, name: string): number {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0) {
    throw new Error("Invalid renderer metric: " + name);  }
  return value;
}

function latency(value: unknown, name: string, count: number): number {
  const row = object(value, name);
  if (row.samples !== count) {
    throw new Error("Incomplete renderer workload: " + name);  }
  const p50 = metric(row.p50Ms, name + ".p50Ms");
  const p95 = metric(row.p95Ms, name + ".p95Ms");
  const max = metric(row.maxMs, name + ".maxMs");
  if (p50 > p95 || p95 > max) {
    throw new Error("Invalid renderer quantiles: " + name);  }
  return p95;
}

function median(values: readonly number[]): number {
  const selected = [...values].sort((a, b) => a - b)[Math.floor(values.length / 2)];
  if (values.length !== TRIALS || selected === undefined) {
    throw new Error("Incomplete renderer trials");
  }
  return selected;
}

const trials = [];
for (let index = 0; index < TRIALS; index++) {
  const row = await measure();
  // Validate all metrics, including workloads reported but not assigned a budget.
  const moduleLoadMs = metric(row.moduleLoadMs, "moduleLoadMs");
  const startupMs = metric(row.startupMs, "startupMs");
  const coldRendererReadyMs = metric(row.coldRendererReadyMs, "coldRendererReadyMs");
  if (Math.abs(moduleLoadMs + startupMs - coldRendererReadyMs) > 0.001) {
    throw new Error("Renderer startup evidence is inconsistent");
  }
  const rssIdleBytes = metric(row.rssIdleBytes, "rssIdleBytes");
  const rssPeakBytes = metric(row.rssPeakBytes, "rssPeakBytes");
  if (rssIdleBytes <= 0 || rssPeakBytes < rssIdleBytes) {
    throw new Error("Renderer memory evidence is inconsistent");
  }
  trials.push({
    moduleLoadMs,
    startupMs,
    coldRendererReadyMs,
    rssIdleBytes,
    idleCpuPercent: metric(row.idleCpuPercent, "idleCpuPercent"),
    transcriptInitialMs: metric(row.transcriptInitialMs, "transcriptInitialMs"),
    transcriptSteadyP95Ms: latency(row.transcriptSteady, "transcriptSteady", 300),
    diffInitialMs: metric(row.diffInitialMs, "diffInitialMs"),
    markdownStreamingP95Ms: latency(row.markdownStreaming, "markdownStreaming", 400),
    resizeP95Ms: latency(row.resize, "resize", 90),
    rssPeakBytes,
  });
}

const checks = [
  ["Cold renderer ready (ms)", median(trials.map(row => row.coldRendererReadyMs)), 800],
  ["Idle CPU (%)", median(trials.map(row => row.idleCpuPercent)), 1],
  ["Idle RSS (MiB)", median(trials.map(row => row.rssIdleBytes / 1_048_576)), 192],
  ["Steady transcript p95 (ms)", median(trials.map(row => row.transcriptSteadyP95Ms)), 16],
  ["Streaming Markdown p95 (ms)", median(trials.map(row => row.markdownStreamingP95Ms)), 16],
  ["Resize p95 (ms)", median(trials.map(row => row.resizeP95Ms)), 16],
] as const;
console.log(JSON.stringify({
  schemaVersion: 1,
  environment: {
    platform: process.platform,
    architecture: process.arch,
    bun: Bun.version,
    width: 120,
    height: 40,
    transcriptLines: 100_000,
    diffLines: 5_000,
    streamingUpdates: 400,
    steadyFrames: 300,
  },
  trials,
  checks: checks.map(([name, actual, maximumExclusive]) => ({
    name, actual, maximumExclusive, passed: actual < maximumExclusive,
  })),
}, null, 2));
const failures = checks.filter(([, actual, maximum]) => actual >= maximum);
if (failures.length > 0) {
  throw new Error("Renderer budget failed: " + failures.map(([name]) => name).join(", "));
}
console.log("Renderer budget passed");
