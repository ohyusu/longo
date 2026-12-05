import { mock } from "bun:test";
import { LongoAppClient, DEFAULT_CLIENT_CAPABILITIES } from "@ohyusu/longo-app-client";
import type { AppByteTransport } from "@ohyusu/longo-app-client";
import { TerminalDiagnostics } from "../src/diagnostics.js";

let finish!: () => void;
const ended = new Promise<void>((resolve) => { finish = resolve; });
let frame: unknown;
const stopped = new Error("Fixture stops after the outgoing initialize frame");
const transport: AppByteTransport = {
  readable: (async function* () { await ended; })(),
  async write(bytes) {
    frame = JSON.parse(new TextDecoder().decode(bytes));
    throw stopped;
  },
  async close() { finish(); return { code: 0, signal: null }; },
};
class Controller {
  constructor(private readonly client: LongoAppClient) {}
  async initialize() { await this.client.initialize(); }
  async close() { await this.client.close(); }
}
mock.module("@ohyusu/longo-app-client", () => ({
  spawnAppServer: () => transport, LongoAppClient, DEFAULT_CLIENT_CAPABILITIES,
}));
mock.module("../src/controller.js", () => ({ TerminalController: Controller }));
mock.module("../src/app.js", () => ({ TerminalApp: () => null }));
mock.module("@opentui/core", () => ({
  createCliRenderer: async () => ({ destroy() {} }),
  SyntaxStyle: { fromStyles: () => ({ destroy() {} }) },
}));
mock.module("@opentui/react", () => ({
  createRoot: () => ({ render() {}, unmount() {} }),
}));

const { runTerminal } = await import("../src/run-terminal.js");
try {
  await runTerminal({
    runtimeCommand: "fixture", runtimeArgs: [], runtimeCwd: process.cwd(),
    prompt: "", actor: "test", sessionId: "session-fixture",
    bundledRuntime: false, continueSession: false, resumeSession: false, web: false, noOpen: false,
  }, new TerminalDiagnostics(), undefined);
} catch (failure) {
  if (failure !== stopped && (!(failure instanceof Error) || failure.cause !== stopped)) throw failure;
}
process.stdout.write(JSON.stringify(frame));
