import { spawn } from "node:child_process";

interface BoundedCommandResult {
  readonly exitCode: number;
  readonly stdout: string;
  readonly stderr: string;
}

/** Owns one management child and its pipes; it does not own a wrapper's descendants. */
export function runBoundedCommand(
  executable: string,
  arguments_: readonly string[],
  input?: string,
  environment: NodeJS.ProcessEnv = process.env,
  timeoutMilliseconds = 15_000,
): Promise<BoundedCommandResult> {
  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawn(executable, arguments_, {
      shell: false,
      windowsHide: true,
      stdio: ["pipe", "pipe", "pipe"],
      env: environment,
    });
    const stdout: Buffer[] = [];
    const stderr: Buffer[] = [];
    let outputBytes = 0;
    let diagnosticBytes = 0;
    let settled = false;
    let firstFailure: Error | undefined;
    let cleanupTimeout: ReturnType<typeof setTimeout> | undefined;
    const timeout = setTimeout(() => {
      fail(new Error("Product management command timed out"));
    }, timeoutMilliseconds);

    function fail(cause: Error): void {
      if (settled || firstFailure !== undefined) return;
      firstFailure = cause;
      clearTimeout(timeout);
      cleanupTimeout = setTimeout(() => {
        if (settled) return;
        settled = true;
        rejectPromise(new AggregateError([
          cause,
          new Error("Product management child cleanup did not settle"),
        ], cause.message, { cause }));
      }, 2_000);
      // No output is authoritative after failure. Close our pipe ends even if
      // an unowned wrapper descendant inherited the other ends.
      child.stdin.destroy();
      child.stdout.destroy();
      child.stderr.destroy();
      try {
        child.kill("SIGKILL");
      } catch {
        // Observed close still settles cleanup; its deadline retains the first cause.
      }
    }

    child.stdout.on("data", (chunk: Buffer) => {
      if (firstFailure !== undefined) return;
      outputBytes += chunk.length;
      if (outputBytes > 65_536) {
        fail(new Error("Product management output exceeded its bound"));
      } else {
        stdout.push(chunk);
      }
    });
    child.stderr.on("data", (chunk: Buffer) => {
      if (firstFailure !== undefined) return;
      diagnosticBytes += chunk.length;
      if (diagnosticBytes > 65_536) {
        fail(new Error("Product management diagnostics exceeded their bound"));
      } else {
        stderr.push(chunk);
      }
    });
    child.once("error", fail);
    child.stdin.on("error", fail);
    child.stdout.on("error", fail);
    child.stderr.on("error", fail);
    // exit does not establish that stdout/stderr have finished. close observes
    // both the exact child's exit and the end of its owned pipe handles.
    child.once("close", (code) => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      if (cleanupTimeout !== undefined) clearTimeout(cleanupTimeout);
      if (firstFailure !== undefined) {
        rejectPromise(firstFailure);
      } else {
        resolvePromise({
          exitCode: code ?? 1,
          stdout: Buffer.concat(stdout).toString("utf8"),
          stderr: Buffer.concat(stderr).toString("utf8"),
        });
      }
    });
    child.stdin.end(input);
  });
}
