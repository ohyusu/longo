import { mock } from "bun:test";
import { DEFAULT_CLIENT_CAPABILITIES } from "@ohyusu/longo-app-client";
import { TerminalDiagnostics } from "../src/diagnostics.js";

const phase = process.argv[2];
const closed = { transport: 0, client: 0, controller: 0, root: 0, renderer: 0, style: 0 };
function fail(at: string): void { if (phase === at) throw new Error(at); }
const transport = { async close() { closed.transport++; } };
class Client {
  constructor() { fail("client"); }
  async close() { closed.client++; await transport.close(); }
}
let requestExit!: () => void;
let started = 0;
class Controller {
  constructor(private readonly client: Client) { fail("controller"); }
  stopAcceptingInput() {}
  async initialize() { fail("initialize"); return true; }
  async continueMostRecent() {
    if (phase === "exit-before-selection") { requestExit(); await Promise.resolve(); }
    if (phase === "superseded") { setTimeout(requestExit, 1); return false; }
    return true;
  }
  async start() {
    started++;
    if (phase === "start-and-close") throw new Error("start failed");
    requestExit();
  }
  async close() {
    closed.controller++;
    await this.client.close();
    if (phase === "start-and-close") throw new Error("cleanup failed");
    fail("close");
  }
}
mock.module("@ohyusu/longo-app-client", () => ({
  spawnAppServer: () => transport, LongoAppClient: Client, DEFAULT_CLIENT_CAPABILITIES,
}));
mock.module("../src/controller.js", () => ({ TerminalController: Controller }));
mock.module("../src/app.js", () => ({ TerminalApp: () => null }));
mock.module("@opentui/core", () => ({
  createCliRenderer: async () => {
    fail("renderer");
    return { destroy() { closed.renderer++; fail("destroy"); } };
  },
  SyntaxStyle: { fromStyles() {
    fail("style");
    return { destroy() { closed.style++; } };
  } },
}));
mock.module("@opentui/react", () => ({
  createRoot() {
    fail("root");
    return {
      render(element: { props: { onExit(): void } }) {
        fail("render");
        requestExit = element.props.onExit;
        if (!["exit-before-selection", "normal", "superseded"].includes(phase!)) setTimeout(requestExit, 1);
      },
      unmount() { closed.root++; fail("unmount"); },
    };
  },
}));

const { runTerminal } = await import("../src/run-terminal.js");
let failure = "";
try {
  await runTerminal({
    runtimeCommand: "fixture", runtimeArgs: [], runtimeCwd: process.cwd(),
    prompt: ["exit-before-selection", "normal", "superseded", "start-and-close"].includes(phase!) ? "never send after exit" : "", actor: "test", sessionId: "session-fixture",
    bundledRuntime: false, continueSession: ["exit-before-selection", "normal", "superseded"].includes(phase!), resumeSession: false, web: false, noOpen: false,
  }, new TerminalDiagnostics(), undefined);
} catch (error) { failure = error instanceof Error ? error.message : String(error); }
process.stdout.write(JSON.stringify({ closed, failure, started }));
