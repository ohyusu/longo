/// <reference types="node" preserve="true" />
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { AppTransportClosed } from "./errors.js";

export interface TransportExit {
  readonly code: number | null;
  readonly signal: NodeJS.Signals | null;
}

export interface AppByteTransport {
  readonly readable: AsyncIterable<Uint8Array>;
  write(bytes: Uint8Array): Promise<void>;
  close(): Promise<TransportExit>;
}

export interface AppServerProcessOptions {
  readonly command: string;
  readonly args?: readonly string[];
  readonly cwd?: string;
  readonly env?: Readonly<Record<string, string>>;
  readonly gracefulExitMilliseconds?: number;
  readonly onDiagnostic?: (chunk: string) => void;
}

/**
 * Exact-argv, no-shell process supervisor. It owns process lifetime only;
 * Java owns semantic validation and writes for runs, approvals and task outcomes.
 */
export class AppServerProcessTransport implements AppByteTransport {
  readonly readable: AsyncIterable<Uint8Array>;
  readonly pid: number | undefined;
  readonly exit: Promise<TransportExit>;

  private readonly child: ChildProcessWithoutNullStreams;
  private readonly gracefulExitMilliseconds: number;
  private closePromise: Promise<TransportExit> | undefined;
  private stdinFailure: Error | undefined;

  constructor(options: AppServerProcessOptions) {
    if (options.command.length === 0) {
      throw new TypeError("command must not be empty");
    }
    const grace = options.gracefulExitMilliseconds ?? 5_000;
    if (!Number.isSafeInteger(grace) || grace < 1 || grace > 60_000) {
      throw new RangeError(
        "gracefulExitMilliseconds must be an integer in [1, 60000]",
      );
    }
    this.gracefulExitMilliseconds = grace;
    const spawnOptions: Parameters<typeof spawn>[2] = {
      shell: false,
      stdio: ["pipe", "pipe", "pipe"],
      env: options.env === undefined ? process.env : { ...options.env },
    };
    if (options.cwd !== undefined) {
      spawnOptions.cwd = options.cwd;
    }
    const spawned = spawn(
      options.command,
      [...(options.args ?? [])],
      spawnOptions,
    );
    if (spawned.stdin === null || spawned.stdout === null
      || spawned.stderr === null) {
      throw new AppTransportClosed(
        "App-server process did not expose all three stdio pipes",
      );
    }
    this.child = spawned as ChildProcessWithoutNullStreams;
    // A failed write reports through both its callback and an error event.
    // This transport owns the pipe for its entire lifetime, including close.
    this.child.stdin.on("error", (failure: Error) => {
      this.stdinFailure ??= failure;
    });
    this.pid = this.child.pid;
    this.readable = this.copyStdout(this.child);
    const diagnostic = options.onDiagnostic ?? (() => undefined);
    this.child.stderr.setEncoding("utf8");
    this.child.stderr.on("data", (chunk: string) => {
      try {
        // A void callback may return a promise. Observe it without holding the stderr reader.
        const result: unknown = diagnostic(chunk);
        if (result !== undefined) void Promise.resolve(result).catch(() => undefined);
      } catch {
        // Diagnostics must not interrupt the consumer or the remaining pipe drain.
      }
    });
    this.exit = new Promise<TransportExit>((resolve, reject) => {
      this.child.once("error", reject);
      this.child.once("exit", (code, signal) => resolve({ code, signal }));
    });
    // Spawn may fail before the consumer has installed its own exit handler.
    // Observe the rejection now and keep the original rejected promise for exit and close.
    void this.exit.catch(() => undefined);
  }

  async write(bytes: Uint8Array): Promise<void> {
    if (this.stdinFailure !== undefined) {
      throw this.stdinFailure;
    }
    if (this.child.stdin.destroyed || !this.child.stdin.writable) {
      throw new AppTransportClosed("App-server stdin is not writable");
    }
    await new Promise<void>((resolve, reject) => {
      this.child.stdin.write(bytes, (error) => {
        if (error === null || error === undefined) {
          resolve();
        } else {
          this.stdinFailure ??= error;
          reject(error);
        }
      });
    });
  }

  close(): Promise<TransportExit> {
    this.closePromise ??= this.closeOwnedProcess();
    return this.closePromise;
  }

  private async closeOwnedProcess(): Promise<TransportExit> {
    if (!this.child.stdin.destroyed) {
      this.child.stdin.end();
    }
    const graceful = await this.exitWithin(this.gracefulExitMilliseconds);
    if (graceful !== undefined) {
      return graceful;
    }
    this.child.kill("SIGTERM");
    const terminated = await this.exitWithin(1_000);
    if (terminated !== undefined) {
      return terminated;
    }
    this.child.kill("SIGKILL");
    return this.exit;
  }

  private async exitWithin(
    milliseconds: number,
  ): Promise<TransportExit | undefined> {
    let cancelTimer: () => void = () => {};
    try {
      return await Promise.race([
        this.exit,
        new Promise<undefined>((resolve) => {
          const timer = setTimeout(resolve, milliseconds);
          cancelTimer = () => clearTimeout(timer);
          const unref = (timer as unknown as { unref?: () => void }).unref;
          unref?.call(timer);
        }),
      ]);
    } finally {
      cancelTimer();
    }
  }

  private async *copyStdout(
    child: ChildProcessWithoutNullStreams,
  ): AsyncGenerator<Uint8Array> {
    for await (const chunk of child.stdout) {
      if (typeof chunk === "string") {
        yield new TextEncoder().encode(chunk);
      } else {
        yield Uint8Array.from(chunk as Uint8Array);
      }
    }
  }
}

export function spawnAppServer(
  options: AppServerProcessOptions,
): AppServerProcessTransport {
  return new AppServerProcessTransport(options);
}
