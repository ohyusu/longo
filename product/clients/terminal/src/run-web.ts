import { spawn } from "node:child_process";
import type { TerminalArguments } from "./args.js";
import type { TerminalDiagnostics } from "./diagnostics.js";

/** Runs the Java Web Host as the foreground product process without a shell. */
export async function runWeb(
  args: TerminalArguments,
  diagnostics: TerminalDiagnostics,
  runtimeEnvironment?: Readonly<Record<string, string>>,
): Promise<void> {
  const environment = runtimeEnvironment === undefined
    ? { ...process.env }
    : { ...runtimeEnvironment };
  if (environment.LONGO_CREDENTIAL_STATE === "missing-v1") {
    // Credential absence is a hard boundary. Remove every provider key,
    // including empty strings, before the child is started.
    delete environment.DEEPSEEK_API_KEY;
    delete environment.OPENAI_API_KEY;
    delete environment.OPENAI_COMPATIBLE_API_KEY;
    delete environment.ZHIPU_API_KEY;
    delete environment.ANTHROPIC_API_KEY;
  }
  const child = spawn(
    args.runtimeCommand,
    [...args.runtimeArgs, ...(args.noOpen ? ["--no-open"] : [])],
    {
      cwd: args.runtimeCwd,
      env: environment,
      shell: false,
      stdio: "inherit",
    },
  );
  const forwardSignal = (signal: NodeJS.Signals): void => {
    if (child.exitCode === null && child.signalCode === null) child.kill(signal);
  };
  const onInterrupt = (): void => forwardSignal("SIGINT");
  const onTerminate = (): void => forwardSignal("SIGTERM");
  const onHangup = (): void => forwardSignal("SIGHUP");
  process.once("SIGINT", onInterrupt);
  process.once("SIGTERM", onTerminate);
  process.once("SIGHUP", onHangup);
  let result: { code: number | null; signal: NodeJS.Signals | null };
  try {
    result = await new Promise((resolve, reject) => {
      child.once("error", reject);
      child.once("exit", (code, signal) => resolve({ code, signal }));
    });
  } finally {
    process.removeListener("SIGINT", onInterrupt);
    process.removeListener("SIGTERM", onTerminate);
    process.removeListener("SIGHUP", onHangup);
  }
  if (isExpectedWebExit(result)) return;
  if (result.signal === null) {
    throw new Error(`Longo Web Host exited with code ${result.code ?? "unknown"}`);
  }
  diagnostics.append(`Longo Web Host exited after ${result.signal}\n`);
  throw new Error(`Longo Web Host exited after ${result.signal}`);
}

export function isExpectedWebExit(
  result: Readonly<{ code: number | null; signal: NodeJS.Signals | null }>,
): boolean {
  if (result.signal === "SIGINT" || result.signal === "SIGTERM"
    || result.signal === "SIGHUP") return true;
  return result.signal === null
    && (result.code === 0 || result.code === 129
      || result.code === 130 || result.code === 143);
}
