import { spawn } from "node:child_process";
import { rm } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import {
  JavaHostDiagnostics,
  parseStartupFrame,
  type JavaHostStartupFrame,
} from "../../desktop/main/startup-frame.js";

const MAX_STARTUP_FRAME_BYTES = 4_096;
const POLL_MS = 20;

export interface SmokeHostBudgets {
  readonly startupMs: number;
  readonly gracefulStopMs: number;
  readonly forcedStopMs: number;
}

// Source startup includes both cold Maven invocations before exec Java.
export const WEB_SMOKE_HOST_BUDGETS: SmokeHostBudgets = Object.freeze({
  startupMs: 10 * 60_000,
  gracefulStopMs: 5_000,
  forcedStopMs: 5_000,
});

export interface SmokeHostInvocation {
  readonly command: string;
  readonly args: readonly string[];
}

export interface SmokeHost {
  readonly ready: Promise<JavaHostStartupFrame>;
  stop(mode?: "graceful" | "crash"): Promise<void>;
  diagnostics(): string;
}

export interface SmokeFailure {
  readonly error: unknown;
}

export function assertSmokePlatform(platform: NodeJS.Platform = process.platform): void {
  if (platform !== "darwin" && platform !== "linux") {
    throw new Error(
      "These standalone Web smokes require POSIX process groups on macOS or Linux. "
      + "Windows product verification uses the existing Desktop packaged smoke.",
    );
  }
}

/**
 * Overrides must be reviewed foreground launchers whose descendants inherit the
 * group. Daemonizing/setsid wrappers are unsupported; escaped children cannot be
 * discovered by checking this group. The reviewed product launcher forwards each
 * runtime argument unchanged to its packaged Java launcher.
 */
export function smokeHostInvocation(environment: NodeJS.ProcessEnv = process.env): SmokeHostInvocation {
  assertSmokePlatform();
  const owner = `--parent-pid=${String(process.pid)}`;
  const direct = environment.LONGO_HOST_LAUNCHER?.trim();
  if (direct !== undefined && direct.length > 0) {
    return Object.freeze({ command: direct, args: Object.freeze(["--no-open", "--startup-frame=json", owner]) });
  }
  const product = environment.LONGO_PRODUCT_LAUNCHER?.trim();
  if (product !== undefined && product.length > 0) {
    return Object.freeze({
      command: product,
      args: Object.freeze(["code", "--web", "--no-open", "--runtime-arg", "--startup-frame=json", "--runtime-arg", owner]),
    });
  }
  const clientsRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
  return Object.freeze({
    command: resolve(clientsRoot, "../../scripts/run-source-web-host.sh"),
    args: Object.freeze(["--no-open", "--startup-frame=json", owner]),
  });
}

/**
 * Owns a new inherited POSIX group during explicit stop and a running finally.
 * No SIGINT/SIGTERM handlers are installed here; runner termination does not
 * promise cleanup. Java's parent watchdog separately protects the Java process
 * after startup, not the earlier Maven tree or arbitrary escaped descendants.
 * The frame PID is protocol data, never the authority for a signal.
 */
export function startSmokeHost(options: {
  readonly launch: SmokeHostInvocation;
  readonly cwd: string;
  readonly environment: NodeJS.ProcessEnv;
  readonly budgets: SmokeHostBudgets;
}): SmokeHost {
  assertSmokePlatform();
  for (const name of ["startupMs", "gracefulStopMs", "forcedStopMs"] as const) {
    requireTimeout(options.budgets[name], name);
  }
  const child = spawn(options.launch.command, [...options.launch.args], {
    cwd: options.cwd,
    env: options.environment,
    shell: false,
    detached: true,
    windowsHide: true,
    stdio: ["pipe", "pipe", "pipe"],
  });
  const diagnostics = new JavaHostDiagnostics();
  let group: number | undefined;
  let groupGone = false;
  let stopPromise: Promise<void> | undefined;
  let acceptSpawn!: (created: boolean) => void;
  const spawned = new Promise<boolean>((resolvePromise) => { acceptSpawn = resolvePromise; });
  child.once("spawn", () => {
    group = child.pid;
    acceptSpawn(true);
  });
  let settled = false;
  let frameBytes = Buffer.alloc(0);
  let timer: ReturnType<typeof setTimeout> | undefined;
  let acceptReady!: (frame: JavaHostStartupFrame) => void;
  let rejectReady!: (failure: Error) => void;
  const pendingReady = new Promise<JavaHostStartupFrame>((resolvePromise, rejectPromise) => {
    acceptReady = resolvePromise;
    rejectReady = rejectPromise;
  });
  const finish = (failure?: Error, frame?: JavaHostStartupFrame): void => {
    if (settled) return;
    settled = true;
    clearTimeout(timer);
    frameBytes = Buffer.alloc(0);
    child.stdout.off("data", onData);
    child.stdout.off("end", onEnd);
    child.off("exit", onExit);
    // Continue consuming output after the one protocol frame without retaining it.
    child.stdout.resume();
    if (failure !== undefined) rejectReady(failure);
    else acceptReady(frame!);
  };
  const onData = (chunk: Buffer): void => {
    if (settled) return;
    const lf = chunk.indexOf(10);
    const cr = chunk.indexOf(13);
    const newline = lf < 0 ? cr : cr < 0 ? lf : Math.min(lf, cr);
    const prefix = newline < 0 ? chunk : chunk.subarray(0, newline);
    if (frameBytes.length + prefix.length > MAX_STARTUP_FRAME_BYTES) {
      finish(new Error("Smoke Host startup frame exceeds its byte limit"));
      return;
    }
    frameBytes = Buffer.concat([frameBytes, prefix]);
    if (newline < 0) return;
    try {
      finish(undefined, parseStartupFrame(frameBytes.toString("utf8")));
    } catch {
      // JSON.parse can include input fragments in its message/cause.
      finish(new Error("Smoke Host emitted an invalid startup frame"));
    }
  };
  const onEnd = (): void => finish(new Error("Smoke Host output ended before its startup frame"));
  const onReadError = (): void => finish(new Error("Smoke Host startup output failed"));
  const onExit = (): void => finish(new Error("Smoke Host exited before its startup frame"));
  child.on("error", () => {
    acceptSpawn(false);
    finish(new Error("Smoke Host failed to start"));
  });
  child.stdout.once("end", onEnd);
  child.stdout.on("error", onReadError);
  child.stdout.on("data", onData);
  child.once("exit", onExit);
  child.stderr.on("data", (chunk: Buffer) => diagnostics.append(chunk));
  child.stderr.once("end", () => diagnostics.finish());
  child.stderr.on("error", onReadError);
  timer = setTimeout(() => finish(new Error("Smoke Host startup timed out")), options.budgets.startupMs);

  function absent(): boolean {
    if (groupGone) return true;
    try {
      process.kill(-group!, 0);
      return false;
    } catch (failure) {
      const code = (failure as NodeJS.ErrnoException).code;
      if (code === "ESRCH") { groupGone = true; return true; }
      if (code === "EPERM") return false; // Unknown, never proof of absence.
      throw failure;
    }
  }

  function signal(value: "SIGTERM" | "SIGKILL"): SmokeFailure | undefined {
    if (groupGone) return undefined;
    try {
      process.kill(-group!, value);
    } catch (failure) {
      const code = (failure as NodeJS.ErrnoException).code;
      if (code === "ESRCH") { groupGone = true; return undefined; }
      if (code === "EPERM") return { error: failure };
      throw failure;
    }
    return undefined;
  }

  async function waitForAbsence(milliseconds: number): Promise<boolean> {
    const deadline = performance.now() + milliseconds;
    while (!absent()) {
      const remaining = deadline - performance.now();
      if (remaining <= 0) return false;
      await delay(Math.min(POLL_MS, remaining));
    }
    return true;
  }

  function stop(mode: "graceful" | "crash" = "graceful"): Promise<void> {
    if (stopPromise !== undefined) return stopPromise;
    stopPromise = (async () => {
      try {
        const created = await bounded(() => spawned, options.budgets.gracefulStopMs, "Host spawn ownership");
        if (!created) return; // Spawn failed before there was an owned process.
        if (group === undefined || !Number.isSafeInteger(group) || group < 1) {
          throw new Error("Smoke Host has no valid owned process group");
        }
        if (absent()) return;
        const refusal = signal(mode === "crash" ? "SIGKILL" : "SIGTERM");
        if (await waitForAbsence(mode === "crash" ? options.budgets.forcedStopMs : options.budgets.gracefulStopMs)) return;
        // Permission uncertainty permits observation, never a retry or escalation.
        if (refusal !== undefined) throw refusal.error;
        if (mode !== "crash") {
          const forceRefusal = signal("SIGKILL");
          if (await waitForAbsence(options.budgets.forcedStopMs)) return;
          if (forceRefusal !== undefined) throw forceRefusal.error;
        }
        throw new Error("Smoke Host process-group exit could not be confirmed");
      } finally {
        finish(new Error("Smoke Host stopped before its startup frame"));
        child.stdin.destroy();
        child.stdout.destroy();
        child.stderr.destroy();
        child.unref();
      }
    })();
    return stopPromise;
  }

  const ready = pendingReady.catch(async (failure: unknown) => {
    try {
      await stop();
    } catch (cleanupFailure) {
      throw new AggregateError([failure, cleanupFailure], "Smoke Host startup and cleanup failed");
    }
    throw failure;
  });
  // The owner may be stopped before the caller starts waiting for readiness.
  void ready.catch(() => undefined);
  return Object.freeze({ ready, stop, diagnostics: () => diagnostics.render() });
}

/** Each fixed smoke resource is attempted even when another close throws/hangs. */
export async function cleanupSmoke(options: {
  readonly root: string;
  readonly host: SmokeHost | undefined;
  readonly failure: SmokeFailure | undefined;
  readonly closeBrowser: () => unknown;
  readonly stopProvider: () => unknown;
  readonly closeStream?: () => unknown;
  readonly timeoutMs: number;
}): Promise<void> {
  requireTimeout(options.timeoutMs, "cleanup");
  const results = await Promise.allSettled([
    Promise.resolve().then(() => options.host?.stop()),
    bounded(options.closeBrowser, options.timeoutMs, "Browser cleanup"),
    bounded(options.stopProvider, options.timeoutMs, "Provider cleanup"),
    bounded(() => options.closeStream?.(), options.timeoutMs, "Stream cleanup"),
  ]);
  const failures = results.flatMap((result) => result.status === "rejected" ? [result.reason as unknown] : []);
  if (failures.length === 0) {
    try {
      await bounded(() => rm(options.root, { recursive: true, force: true }), options.timeoutMs, "Fixture removal");
    } catch (failure) {
      failures.push(failure);
    }
  }
  if (failures.length > 0) {
    throw new AggregateError(
      [...(options.failure === undefined ? [] : [options.failure.error]), ...failures],
      `Smoke cleanup failed; fixture removal is incomplete at ${options.root}`,
    );
  }
  if (options.failure !== undefined) throw options.failure.error;
}

function requireTimeout(value: number, name: string): void {
  if (!Number.isSafeInteger(value) || value < 1 || value > 2_147_483_647) {
    throw new Error(`Invalid ${name} timeout`);
  }
}

async function bounded<T>(action: () => T | PromiseLike<T>, milliseconds: number, label: string): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      Promise.resolve().then(action),
      new Promise<never>((_resolve, reject) => {
        timer = setTimeout(() => reject(new Error(`${label} timed out`)), milliseconds);
      }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}
