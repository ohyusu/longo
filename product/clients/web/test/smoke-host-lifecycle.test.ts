// @vitest-environment node
import { existsSync } from "node:fs";
import { mkdtemp, rm, writeFile, readFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { afterEach, expect, test, vi } from "vitest";
import {
  assertSmokePlatform,
  cleanupSmoke,
  smokeHostInvocation,
  startSmokeHost,
  type SmokeHost,
  type SmokeHostBudgets,
} from "../scripts/smoke-host-lifecycle.js";

const posixTest = process.platform === "darwin" || process.platform === "linux" ? test : test.skip;
const roots: string[] = [];
const owners: SmokeHost[] = [];
const ownerRoots = new Map<SmokeHost, string>();
const independentlyGone = new Set<SmokeHost>();
const budgets: SmokeHostBudgets = { startupMs: 1_000, gracefulStopMs: 100, forcedStopMs: 1_000 };

afterEach(async () => {
  vi.restoreAllMocks();
  const currentOwners = owners.splice(0);
  const currentRoots = roots.splice(0);
  const stopped = await Promise.allSettled(currentOwners.map((owner) =>
    independentlyGone.has(owner) ? Promise.resolve() : owner.stop()));
  const failures: unknown[] = [];
  const retained = new Set<string>();
  stopped.forEach((result, index) => {
    const owner = currentOwners[index]!;
    const root = ownerRoots.get(owner);
    ownerRoots.delete(owner);
    if (result.status === "rejected") {
      failures.push(result.reason);
      if (root !== undefined) retained.add(root);
      else currentRoots.forEach((path) => retained.add(path));
    }
  });
  independentlyGone.clear();
  const removed = await Promise.allSettled(currentRoots.filter((root) => !retained.has(root))
    .map((root) => rm(root, { recursive: true, force: true })));
  failures.push(...removed.flatMap((result) => result.status === "rejected" ? [result.reason as unknown] : []));
  if (failures.length > 0) {
    throw new AggregateError(failures, `Controlled cleanup failed; unproven fixtures retained: ${[...retained].join(", ")}`);
  }
});

async function newRoot(): Promise<string> {
  const root = await mkdtemp(join(tmpdir(), "compileflow-smoke-lifecycle-test-"));
  roots.push(root);
  return root;
}

async function fixture(body: string, overrides: Partial<SmokeHostBudgets> = {}) {
  const root = await newRoot();
  const executable = join(root, "fixture.mjs");
  await writeFile(executable, `
import { spawn } from "node:child_process";
import { existsSync, writeFileSync, appendFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { once } from "node:events";
const root = ${JSON.stringify(root)};
const frame = { protocolVersion: 1, appProtocolSha256: "c".repeat(64), pid: process.pid,
  port: 12345, epoch: "b".repeat(22), capability: "a".repeat(43) };
setTimeout(() => process.exit(90), 8_000);
setInterval(() => {}, 1_000);
${body}
`);
  const host = startSmokeHost({
    launch: { command: process.execPath, args: [executable] },
    cwd: root,
    environment: process.env,
    budgets: { ...budgets, ...overrides },
  });
  owners.push(host);
  ownerRoots.set(host, root);
  return { root, host };
}

async function eventually(predicate: () => boolean | Promise<boolean>, milliseconds = 2_000): Promise<void> {
  const deadline = performance.now() + milliseconds;
  while (!await predicate()) {
    if (performance.now() >= deadline) throw new Error("Controlled fixture observation timed out");
    await delay(10);
  }
}

function groupAbsent(group: number): boolean {
  try {
    process.kill(-group, 0);
    return false;
  } catch (failure) {
    if ((failure as NodeJS.ErrnoException).code === "ESRCH") return true;
    if ((failure as NodeJS.ErrnoException).code === "EPERM") return false;
    throw failure;
  }
}

function cleanup(root: string, host: SmokeHost | undefined) {
  return cleanupSmoke({ root, host, failure: undefined, closeBrowser: () => undefined,
    stopProvider: () => undefined, timeoutMs: 500 });
}

test("Windows standalone smoke is rejected by its explicit platform preflight", () => {
  expect(() => assertSmokePlatform("win32")).toThrow("Desktop packaged smoke");
});

posixTest("source, direct and product launchers receive the exact smoke owner in the supported argv position", () => {
  const owner = `--parent-pid=${String(process.pid)}`;
  expect(smokeHostInvocation({}).args).toEqual(["--no-open", "--startup-frame=json", owner]);
  expect(smokeHostInvocation({ LONGO_HOST_LAUNCHER: "/reviewed/foreground-host" })).toEqual({
    command: "/reviewed/foreground-host", args: ["--no-open", "--startup-frame=json", owner],
  });
  expect(smokeHostInvocation({ LONGO_PRODUCT_LAUNCHER: "/reviewed/compileflow" })).toEqual({
    command: "/reviewed/compileflow",
    args: ["code", "--web", "--no-open", "--runtime-arg", "--startup-frame=json", "--runtime-arg", owner],
  });
});

posixTest.each([
  ["zero", 0], ["not finite", Number.NaN], ["timer overflow", 2_147_483_648],
] as const)("invalid %s startup budget is rejected before a launcher can start", (_name, startupMs) => {
  expect(() => startSmokeHost({
    launch: { command: "/not-a-real-launcher", args: [] }, cwd: ".", environment: {},
    budgets: { ...budgets, startupMs },
  })).toThrow("Invalid startupMs timeout");
});

posixTest.each([
  ["malformed JSON", 'process.stdout.write(\'{"capability":"P042_PRIVATE_FRAME_MARKER",\\n\');', /invalid startup frame/u],
  ["invalid PID", 'process.stdout.write(JSON.stringify({ ...frame, pid: 0 }) + "\\n");', /invalid startup frame/u],
  ["invalid port", 'process.stdout.write(JSON.stringify({ ...frame, port: 65536 }) + "\\n");', /invalid startup frame/u],
  ["missing epoch", 'const { epoch, ...missing } = frame; process.stdout.write(JSON.stringify(missing) + "\\n");', /invalid startup frame/u],
  ["oversized raw UTF-8 without newline", 'process.stdout.write("é".repeat(2049));', /byte limit/u],
  ["EOF without frame", 'process.stdout.end();', /before its startup frame/u],
  ["exit before frame", 'process.exit(7);', /before its startup frame/u],
] as const)("startup rejects %s and settles owned cleanup", async (_name, body, message) => {
  const { host } = await fixture(body);
  const failure: unknown = await host.ready.then(() => undefined, (error: unknown) => error);
  expect(failure).toBeInstanceOf(Error);
  expect((failure as Error).message).toMatch(message);
  expect(String(failure)).not.toContain("P042_PRIVATE_FRAME_MARKER");
  expect((failure as Error).cause).toBeUndefined();
  await host.stop();
});

posixTest("silent startup settles by its local deadline and a stopped owner is idempotent", async () => {
  const { host } = await fixture("", { startupMs: 100 });
  const started = performance.now();
  await expect(host.ready).rejects.toThrow("startup timed out");
  expect(performance.now() - started).toBeLessThan(2_000);
  const first = host.stop();
  expect(host.stop("crash")).toBe(first);
  await first;
  const signal = vi.spyOn(process, "kill");
  await host.stop();
  expect(signal).not.toHaveBeenCalled();
});

posixTest("an immediate stop before readiness does not leave a newly spawned group", async () => {
  const { host } = await fixture("");
  await host.stop();
  await expect(host.ready).rejects.toThrow(/before its startup frame/u);
});

posixTest("output after the valid first frame remains drained without waiting for another newline", async () => {
  const { host, root } = await fixture(`
process.stdout.write(JSON.stringify(frame) + "\\n");
const block = Buffer.alloc(65_536, 120);
for (let index = 0; index < 64; index++) {
  if (!process.stdout.write(block)) await once(process.stdout, "drain");
}
writeFileSync(join(root, "drained"), "yes");
`);
  const ready = await host.ready;
  expect(ready.epoch).toBe("b".repeat(22));
  await eventually(() => existsSync(join(root, "drained")));
  await cleanup(root, host);
  expect(existsSync(root)).toBe(false);
});

posixTest("wrapper exit and an inner frame PID cannot replace owned group termination", async () => {
  const { host, root } = await fixture(`
const role = process.argv[2] ?? "wrapper";
appendFileSync(join(root, "members"), JSON.stringify({ role, pid: process.pid }) + "\\n");
if (role === "leaf") process.stdout.write(JSON.stringify(frame) + "\\n");
else spawn(process.execPath, [fileURLToPath(import.meta.url), role === "wrapper" ? "worker" : "leaf"], {
  shell: false, stdio: ["ignore", "inherit", "inherit"],
});
if (role === "wrapper") setInterval(() => {
  if (existsSync(join(root, "release-wrapper"))) process.exit(0);
}, 10);
`);
  const ready = await host.ready;
  const members = (await readFile(join(root, "members"), "utf8")).trim().split("\n")
    .map((line) => JSON.parse(line) as { role: string; pid: number });
  const wrapper = members.find((member) => member.role === "wrapper")!;
  expect(members).toHaveLength(3);
  expect(ready.pid).not.toBe(wrapper.pid);
  await writeFile(join(root, "release-wrapper"), "");
  await eventually(() => {
    try { process.kill(wrapper.pid, 0); return false; }
    catch (failure) { return (failure as NodeJS.ErrnoException).code === "ESRCH"; }
  });
  expect(groupAbsent(wrapper.pid)).toBe(false);
  await host.stop("crash");
  expect(groupAbsent(wrapper.pid)).toBe(true);
});

posixTest("fixture removal waits for graceful Host exit even after TERM was acknowledged", async () => {
  const { host, root } = await fixture(`
process.on("SIGTERM", () => writeFileSync(join(root, "term"), "seen"));
setInterval(() => { if (existsSync(join(root, "release"))) process.exit(0); }, 10);
process.stdout.write(JSON.stringify(frame) + "\\n");
`, { gracefulStopMs: 1_000 });
  const ready = await host.ready;
  const finished = cleanup(root, host);
  await eventually(() => existsSync(join(root, "term")));
  expect(existsSync(root)).toBe(true);
  expect(groupAbsent(ready.pid)).toBe(false);
  await writeFile(join(root, "release"), "");
  await finished;
  expect(groupAbsent(ready.pid)).toBe(true);
  expect(existsSync(root)).toBe(false);
});

posixTest("ignored TERM escalates and the actual group must disappear before stop resolves", async () => {
  const { host, root } = await fixture(`
process.on("SIGTERM", () => writeFileSync(join(root, "term"), "seen"));
process.stdout.write(JSON.stringify(frame) + "\\n");
`, { gracefulStopMs: 50 });
  const ready = await host.ready;
  await host.stop();
  expect(existsSync(join(root, "term"))).toBe(true);
  expect(groupAbsent(ready.pid)).toBe(true);
});

posixTest("EPERM observations stay unknown and retain the fixture when the finite stop budget expires", async () => {
  const { host, root } = await fixture(`
process.on("SIGTERM", () => {});
process.stdout.write(JSON.stringify(frame) + "\\n");
`, { gracefulStopMs: 30, forcedStopMs: 40 });
  const ready = await host.ready;
  const realKill = process.kill.bind(process);
  vi.spyOn(process, "kill").mockImplementation((pid, signal) => {
    if (pid === -ready.pid && signal === 0) throw Object.assign(new Error("unavailable process observation"), { code: "EPERM" });
    return realKill(pid, signal);
  });
  try {
    await expect(cleanup(root, host)).rejects.toThrow("Smoke cleanup failed");
    expect(existsSync(root)).toBe(true);
  } finally {
    vi.restoreAllMocks();
    // The fault-injected observer cannot grant deletion; independently require
    // real ESRCH after the helper's actual SIGKILL before removing this test root.
    await eventually(() => groupAbsent(ready.pid));
    independentlyGone.add(host);
  }
});

posixTest.each(["graceful", "crash"] as const)("a denied %s signal allows only bounded observation until the fixture exits itself", async (mode) => {
  const { host, root } = await fixture(`
process.stdout.write(JSON.stringify(frame) + "\\n");
setInterval(() => { if (existsSync(join(root, "release"))) process.exit(0); }, 10);
`, { gracefulStopMs: 1_000, forcedStopMs: 1_000 });
  const ready = await host.ready;
  const signal = mode === "crash" ? "SIGKILL" : "SIGTERM";
  const denied = Object.assign(new Error("controlled signal permission refusal"), { code: "EPERM" });
  const realKill = process.kill.bind(process);
  const kill = vi.spyOn(process, "kill").mockImplementation((pid, value) => {
    if (pid === -ready.pid && value === signal) throw denied;
    return realKill(pid, value);
  });
  try {
    const stopped = host.stop(mode);
    void stopped.catch(() => undefined);
    await eventually(() => kill.mock.calls.some(([pid, value]) => pid === -ready.pid && value === signal));
    await writeFile(join(root, "release"), "exit without another signal");
    await stopped;
    expect(groupAbsent(ready.pid)).toBe(true);
    expect(kill.mock.calls.filter(([pid, value]) => pid === -ready.pid && value !== 0))
      .toEqual([[-ready.pid, signal]]);
  } finally {
    vi.restoreAllMocks();
    await writeFile(join(root, "release"), "exit without another signal");
    await eventually(() => groupAbsent(ready.pid));
    independentlyGone.add(host);
  }
});

posixTest("a denied TERM that remains uncertain preserves its first error and fixture without escalating", async () => {
  const { host, root } = await fixture(`
process.stdout.write(JSON.stringify(frame) + "\\n");
setInterval(() => { if (existsSync(join(root, "release"))) process.exit(0); }, 10);
`, { gracefulStopMs: 40, forcedStopMs: 80 });
  const ready = await host.ready;
  const denied = Object.assign(new Error("controlled TERM permission refusal"), { code: "EPERM" });
  const realKill = process.kill.bind(process);
  const kill = vi.spyOn(process, "kill").mockImplementation((pid, signal) => {
    if (pid === -ready.pid && signal === "SIGTERM") throw denied;
    return realKill(pid, signal);
  });
  try {
    const failure: unknown = await cleanup(root, host).then(() => undefined, (error: unknown) => error);
    expect(failure).toBeInstanceOf(AggregateError);
    expect((failure as AggregateError).errors).toContain(denied);
    expect(existsSync(root)).toBe(true);
    expect(kill.mock.calls.filter(([pid, signal]) => pid === -ready.pid && signal !== 0))
      .toEqual([[-ready.pid, "SIGTERM"]]);
  } finally {
    vi.restoreAllMocks();
    await writeFile(join(root, "release"), "exit without another signal");
    await eventually(() => groupAbsent(ready.pid));
    independentlyGone.add(host);
  }
});

posixTest("a throwing stream close and stalled browser close do not skip Host stop or hide the scenario error", async () => {
  const { host, root } = await fixture('process.stdout.write(JSON.stringify(frame) + "\\n");');
  const ready = await host.ready;
  const primary = new Error("scenario failed");
  const stream = new Error("stream close failed");
  const providerStop = vi.fn();
  const failure: unknown = await cleanupSmoke({
    root, host, failure: { error: primary }, timeoutMs: 30,
    closeBrowser: () => new Promise<void>(() => {}),
    stopProvider: providerStop,
    closeStream: () => { throw stream; },
  }).then(() => undefined, (error: unknown) => error);
  expect(failure).toBeInstanceOf(AggregateError);
  expect((failure as AggregateError).errors).toContain(primary);
  expect((failure as AggregateError).errors).toContain(stream);
  expect((failure as AggregateError).errors.some((error: unknown) =>
    error instanceof Error && error.message === "Browser cleanup timed out")).toBe(true);
  expect(providerStop).toHaveBeenCalledOnce();
  expect(groupAbsent(ready.pid)).toBe(true);
  expect(existsSync(root)).toBe(true);
});

test("throw undefined remains a failed scenario after successful resource cleanup", async () => {
  const root = await newRoot();
  let rejected = false;
  try {
    await cleanupSmoke({ root, host: undefined, failure: { error: undefined }, closeBrowser: () => undefined,
      stopProvider: () => undefined, timeoutMs: 500 });
  } catch (failure) {
    rejected = true;
    expect(failure).toBeUndefined();
  }
  expect(rejected).toBe(true);
  expect(existsSync(root)).toBe(false);
});
