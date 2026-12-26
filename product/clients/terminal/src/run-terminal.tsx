import { createCliRenderer, SyntaxStyle } from "@opentui/core";
import { createRoot } from "@opentui/react";
import { LongoAppClient, spawnAppServer } from "@ohyusu/longo-app-client";
import { DEFAULT_CLIENT_CAPABILITIES } from "@ohyusu/longo-app-client";
import { TerminalApp } from "./app.js";
import type { TerminalArguments } from "./args.js";
import { resolveTerminalSessionId } from "./args.js";
import { TerminalController } from "./controller.js";
import type { TerminalDiagnostics } from "./diagnostics.js";

export async function runTerminal(
  args: TerminalArguments,
  diagnostics: TerminalDiagnostics,
  runtimeEnvironment: Readonly<Record<string, string>> | undefined,
): Promise<void> {
  const transport = spawnAppServer({
    command: args.runtimeCommand,
    args: args.runtimeArgs,
    cwd: args.runtimeCwd,
    ...(runtimeEnvironment === undefined ? {} : { env: runtimeEnvironment }),
    gracefulExitMilliseconds: 5_000,
    onDiagnostic: (chunk) => diagnostics.append(chunk),
  });
  let client: LongoAppClient | undefined;
  let controller: TerminalController | undefined;
  let renderer: Awaited<ReturnType<typeof createCliRenderer>> | undefined;
  let syntaxStyle: SyntaxStyle | undefined;
  let root: ReturnType<typeof createRoot> | undefined;
  let exit!: () => void;
  const exited = new Promise<void>((resolve) => { exit = resolve; });
  let stopping = false;
  const signalExit = (): void => {
    stopping = true;
    controller?.stopAcceptingInput();
    exit();
  };

  let failure: { cause: unknown } | undefined;
  try {
    client = new LongoAppClient(transport, {
      clientVersion: "longo-terminal/0.0.0",
      capabilities: { ...DEFAULT_CLIENT_CAPABILITIES, questionRequests: false },
      onDiagnostic: (message, cause) => {
        diagnostics.append(
          `${message}${cause === undefined ? "" : `: ${cause instanceof Error ? cause.message : String(cause)}`}\n`,
        );
      },
    });
    controller = new TerminalController(client, {
      actor: args.actor,
      sessionId: resolveTerminalSessionId(args.sessionId),
    });
    process.once("SIGTERM", signalExit);
    process.once("SIGHUP", signalExit);
    renderer = await createCliRenderer({ exitOnCtrlC: false });
    syntaxStyle = SyntaxStyle.fromStyles({
      keyword: { fg: "#c792ea", bold: true },
      string: { fg: "#c3e88d" },
      comment: { fg: "#697098", italic: true },
      function: { fg: "#82aaff" },
      type: { fg: "#ffcb6b" },
    });
    root = createRoot(renderer);
    root.render(
      <TerminalApp controller={controller} syntaxStyle={syntaxStyle} onExit={signalExit} />,
    );
    const active = controller;
    const startup = async () => {
      if (stopping) return;
      const ready = await active.initialize();
      if (stopping || !ready) return;
      if (args.continueSession && !await active.continueMostRecent(true)) return;
      if (stopping) return;
      if (args.resumeSession) { await active.openSessionPicker(); return; }
      if (args.prompt.length > 0) await active.start(args.prompt);
    };
    // Exit must not wait for an unanswered initialize, discovery or start RPC.
    await Promise.race([startup(), exited]);
    await exited;
  } catch (cause) {
    failure = { cause };
  } finally {
    process.removeListener("SIGTERM", signalExit);
    process.removeListener("SIGHUP", signalExit);
    // Release every owner, preserving the first failure for the user.
    for (const release of [
      () => (controller ?? client ?? transport).close(),
      () => root?.unmount(),
      () => renderer?.destroy(),
      () => syntaxStyle?.destroy(),
    ]) {
      try {
        await release();
      } catch (cause) {
        if (!failure) failure = { cause };
        else diagnostics.append(`Terminal cleanup failed: ${cause instanceof Error ? cause.message : String(cause)}\n`);
      }
    }
  }
  if (failure) throw failure.cause;
}
