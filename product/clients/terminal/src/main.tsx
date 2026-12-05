import {
  parseTerminalArguments,
  TERMINAL_USAGE,
  TerminalHelp,
} from "./args.js";
import { TerminalDiagnostics } from "./diagnostics.js";
import {
  parseTerminalProductCommand,
  prepareProductEnvironment,
  runProductManagementCommand,
} from "./product-onboarding.js";

async function main(diagnostics: TerminalDiagnostics): Promise<void> {
  const command = parseTerminalProductCommand(process.argv.slice(2));
  if (command.kind !== "run") {
    const result = await runProductManagementCommand(command);
    if (result !== 0) process.exitCode = result;
    return;
  }
  let args;
  try {
    args = parseTerminalArguments(command.argv);
  } catch (cause) {
    if (cause instanceof TerminalHelp) {
      process.stdout.write(`${TERMINAL_USAGE}\n`);
      return;
    }
    throw cause;
  }
  if (args.web) {
    const { runWeb } = await import("./run-web.js");
    const runtimeEnvironment = args.bundledRuntime
      ? await prepareProductEnvironment({
        interactive: process.env.LONGO_DESKTOP_LAUNCH !== "1",
      })
      : undefined;
    await runWeb(args, diagnostics, runtimeEnvironment);
    return;
  }
  if (!process.stdin.isTTY || !process.stdout.isTTY) {
    throw new Error("Longo terminal requires an interactive TTY; use the Java headless CLI in CI");
  }
  const runtimeEnvironment = args.bundledRuntime
    ? await prepareProductEnvironment({ interactive: true })
    : undefined;
  const { runTerminal } = await import("./run-terminal.js");
  await runTerminal(args, diagnostics, runtimeEnvironment);
}

const diagnostics = new TerminalDiagnostics();
await main(diagnostics).catch((cause: unknown) => {
  process.stderr.write(diagnostics.renderFailure(
    cause,
    process.env.LONGO_TERMINAL_DEBUG === "1",
  ));
  process.exitCode = 1;
});
