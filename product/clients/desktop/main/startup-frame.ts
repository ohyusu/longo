import type { ChildProcessWithoutNullStreams } from "node:child_process";
import { StringDecoder } from "node:string_decoder";

const MAX_STARTUP_FRAME_CHARACTERS = 4_096;
const STARTUP_TIMEOUT_MS = 20_000;
const MAX_DIAGNOSTIC_CHARACTERS = 16_384;

export interface JavaHostStartupFrame {
  readonly protocolVersion: 1;
  readonly appProtocolSha256: string;
  readonly pid: number;
  readonly port: number;
  readonly epoch: string;
  readonly capability: string;
}

/** Drains the Host stderr pipe while retaining only a bounded, display-safe tail. */
export class JavaHostDiagnostics {
  private readonly decoder = new StringDecoder("utf8");
  private tail = "";

  append(chunk: Uint8Array): void {
    this.retain(this.decoder.write(chunk));
  }

  finish(): void {
    this.retain(this.decoder.end());
  }

  render(): string {
    return sanitize(this.tail).trim();
  }

  private retain(text: string): void {
    this.tail = (this.tail + text).slice(-MAX_DIAGNOSTIC_CHARACTERS);
  }
}

export function parseStartupFrame(line: string): JavaHostStartupFrame {
  if (line.length === 0 || line.length > MAX_STARTUP_FRAME_CHARACTERS) {
    throw new Error("Java Host startup frame is empty or oversized");
  }
  let value: unknown;
  try {
    value = JSON.parse(line) as unknown;
  } catch {
    // Native parser errors may quote the frame, which contains a bootstrap capability.
    throw new Error("Java Host startup frame is not valid JSON");
  }
  if (!isRecord(value) || Object.keys(value).sort().join(",")
    !== "appProtocolSha256,capability,epoch,pid,port,protocolVersion"
    || value.protocolVersion !== 1
    || typeof value.pid !== "number"
    || !Number.isSafeInteger(value.pid) || value.pid < 1
    || typeof value.port !== "number"
    || !Number.isSafeInteger(value.port) || value.port < 1 || value.port > 65_535
    || typeof value.epoch !== "string"
    || !/^[A-Za-z0-9_-]{22}$/u.test(value.epoch)
    || typeof value.appProtocolSha256 !== "string"
    || !/^[a-f0-9]{64}$/u.test(value.appProtocolSha256)
    || typeof value.capability !== "string"
    || !/^[A-Za-z0-9_-]{43}$/u.test(value.capability)) {
    throw new Error("Java Host startup frame has an invalid shape");
  }
  return Object.freeze({
    protocolVersion: 1,
    appProtocolSha256: value.appProtocolSha256,
    pid: value.pid,
    port: value.port,
    epoch: value.epoch,
    capability: value.capability,
  });
}

export function waitForStartupFrame(
  child: ChildProcessWithoutNullStreams,
  diagnostics = new JavaHostDiagnostics(),
): Promise<JavaHostStartupFrame> {
  child.stderr.on("data", (chunk: Buffer) => diagnostics.append(chunk));
  child.stderr.once("end", () => diagnostics.finish());
  return new Promise((resolve, reject) => {
    const decoder = new StringDecoder("utf8");
    let line = "";
    let settled = false;
    const timeout = setTimeout(() => finish(new Error("Java Host startup frame timed out")), STARTUP_TIMEOUT_MS);
    const finish = (error?: Error, frame?: JavaHostStartupFrame) => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      child.stdout.off("data", onData);
      child.stdout.off("end", onEnd);
      child.stdout.off("error", onReadError);
      child.off("exit", onExit);
      child.off("error", onError);
      line = "";
      // The Host protocol owns exactly one frame. Drain later output without retaining it.
      child.stdout.resume();
      if (error !== undefined) reject(error);
      else resolve(frame!);
    };
    const completeLine = () => {
      try {
        finish(undefined, parseStartupFrame(line));
      } catch (cause) {
        finish(cause instanceof Error ? cause : new Error("Invalid Java Host startup frame"));
      }
    };
    const accept = (text: string) => {
      if (settled) return;
      const newline = text.search(/[\r\n]/u);
      const prefix = newline < 0 ? text : text.slice(0, newline);
      if (line.length + prefix.length > MAX_STARTUP_FRAME_CHARACTERS) {
        finish(new Error("Java Host startup frame is empty or oversized"));
        return;
      }
      line += prefix;
      if (newline >= 0) completeLine();
    };
    const onData = (chunk: Buffer) => accept(decoder.write(chunk));
    const onEnd = () => {
      accept(decoder.end());
      if (!settled) completeLine();
    };
    const onReadError = (cause: Error) => {
      finish(new Error(`Java Host startup output failed: ${sanitize(cause.message)}`));
    };
    const onExit = (code: number | null) => {
      const detail = diagnostics.render();
      finish(new Error(
        `Java Host exited before startup (code ${String(code)})`
          + (detail.length === 0 ? "" : `: ${detail}`),
      ));
    };
    const onError = (cause: Error) => {
      const detail = diagnostics.render();
      finish(new Error(
        `Java Host failed to start: ${sanitize(cause.message)}`
          + (detail.length === 0 ? "" : `: ${detail}`),
      ));
    };
    child.once("exit", onExit);
    child.once("error", onError);
    child.stdout.once("error", onReadError);
    child.stdout.once("end", onEnd);
    child.stdout.on("data", onData);
  });
}

function sanitize(value: string): string {
  return value.replace(
    /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F-\u009F\u2028\u2029]/gu,
    "�",
  );
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
