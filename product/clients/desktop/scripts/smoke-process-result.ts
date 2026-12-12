import type { ChildProcessByStdio } from "node:child_process";
import type { Readable } from "node:stream";

export interface AppResult {
  readonly code: number | null;
  readonly signal: NodeJS.Signals | null;
  readonly output: string;
}

/** Keep initial-launch timings with explicit clock origins, without copying native diagnostics into the summary. */
export function startupMetricSummary(output: string): string {
  const metric = /^\[desktop-perf\] ((?:startup-(?:app-ready|workspace-ready|configuration-ready|surface-ready|java-host-ready|renderer-loaded)|renderer-navigation-(?:response-end|dom-interactive|dom-content-loaded|load-end|visible)|cold-start)-ms=[0-9]+(?:\.[0-9]+)?)$/u;
  return output.split(/\r?\n/u).flatMap((line) => {
    const match = metric.exec(line);
    return match?.[1] === undefined ? [] : [match[1]];
  }).join(" ");
}

export function collectSmokeProcessResult(
  child: ChildProcessByStdio<null, Readable, Readable>,
  timeoutMs: number,
  maxOutputBytes: number,
  onOutput?: (output: string) => void,
  cleanupTimeoutMs = 7_000,
): Promise<AppResult> {
  return new Promise((resolvePromise, rejectPromise) => {
    const chunks: Buffer[] = [];
    let outputBytes = 0;
    let settled = false;
    let failure: Error | undefined;
    let cleanupTimeout: ReturnType<typeof setTimeout> | undefined;
    const cleanupFailures: unknown[] = [];
    const output = () => Buffer.concat(chunks).toString("utf8");
    const finish = (code: number | null, signal: NodeJS.Signals | null) => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      clearTimeout(cleanupTimeout);
      if (cleanupFailures.length > 0) {
        rejectPromise(new AggregateError(
          failure === undefined ? cleanupFailures : [failure, ...cleanupFailures],
          (failure?.message ?? "Packaged Desktop smoke cleanup failed") + "\n" + output(),
          { cause: failure ?? cleanupFailures[0] },
        ));
      } else if (failure !== undefined) {
        rejectPromise(new Error(failure.message + "\n" + output(), { cause: failure }));
      } else {
        resolvePromise({ code, signal, output: output() });
      }
    };
    const destroyPipes = () => {
      for (const pipe of [child.stdout, child.stderr]) {
        try { pipe.destroy(); } catch (cause) { cleanupFailures.push(cause); }
      }
    };
    const armCleanupDeadline = () => {
      if (settled || cleanupTimeout !== undefined) return;
      cleanupTimeout = setTimeout(() => {
        if (settled) return;
        cleanupFailures.push(new Error("Packaged Desktop child or output cleanup did not settle"));
        destroyPipes();
        try { child.unref(); } catch (cause) { cleanupFailures.push(cause); }
        finish(null, null);
      }, cleanupTimeoutMs);
    };
    const stop = (cause: Error) => {
      if (settled || failure !== undefined) return;
      failure = cause;
      clearTimeout(timeout);
      armCleanupDeadline();
      destroyPipes();
      try {
        if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
      } catch (cleanupFailure) {
        cleanupFailures.push(cleanupFailure);
      }
    };
    const append = (chunk: Buffer) => {
      if (settled || failure !== undefined) return;
      outputBytes += chunk.length;
      if (outputBytes > maxOutputBytes) {
        stop(new Error("Packaged Desktop smoke output exceeded its bound"));
        return;
      }
      chunks.push(chunk);
      try {
        onOutput?.(output());
      } catch (cause) {
        stop(cause instanceof Error ? cause : new Error("Packaged Desktop output callback failed", { cause }));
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
    // The exact process exit and both owned output pipes must settle before
    // the next packaged launch can use its evidence.
    child.once("close", (code, signal) => finish(code, signal));
    const timeout = setTimeout(() => {
      stop(new Error(`Packaged Desktop did not complete its smoke lifecycle within ${String(timeoutMs)}ms`));
    }, timeoutMs);
  });
}
