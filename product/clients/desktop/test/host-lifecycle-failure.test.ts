import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";
import * as ts from "typescript";

function sourceFile(relative: string) {
  const path = new URL(relative, import.meta.url);
  const bytes = readFileSync(path);
  return {
    source: ts.createSourceFile(path.pathname, bytes.toString("utf8"), ts.ScriptTarget.Latest, true),
    path: path.pathname,
    sha256: createHash("sha256").update(bytes).digest("hex"),
  };
}

const main = sourceFile("../main/index.ts");
const ownership = sourceFile("../main/host-configuration-transition.ts");

function declaration(name: string, file = main, optional = false): string {
  const found = file.source.statements.filter(
    (node): node is ts.FunctionDeclaration => ts.isFunctionDeclaration(node) && node.name?.text === name,
  );
  assert.ok(found.length === 1 || (optional && found.length === 0), "Expected unique function: " + name);
  return found[0]?.getText(file.source).replace(/^export\s+/u, "") ?? "";
}

function stateDeclaration(name: string): string {
  const found = main.source.statements.filter((node): node is ts.VariableStatement =>
    ts.isVariableStatement(node) && node.declarationList.declarations.some(
      (item) => ts.isIdentifier(item.name) && item.name.text === name,
    ));
  assert.equal(found.length, 1, "Expected unique state declaration: " + name);
  const statement = found[0]!;
  assert.equal(statement.declarationList.declarations.length, 1);
  return statement.getText(main.source);
}

const actualState = [
  "javaHost", "javaHostRuntimePids", "javaHostEndpoints", "mainWindow", "activeWorkspace",
  "hostTransitioning", "desktopQuitting", "hostRestartInFlight", "hostLifecycleGeneration",
].map(stateDeclaration);
const actualFunctions = [
  declaration("stopHostOwner", ownership),
  // The helper is absent on the original source. Tests still invoke only the
  // actual launch/restart entry points; they supply no replacement catch logic.
  declaration("withHostCleanupFailure", main, true),
  declaration("launchJavaHost"),
  declaration("terminateOwnedJavaHost"),
  declaration("reportJavaHostStopFailure"),
  declaration("restartJavaHost"),
];
console.log(JSON.stringify({
  fixture: "actual-desktop-host-lifecycle-functions",
  inputs: [main, ownership].map(({ path, sha256 }) => ({ path, sha256 })),
  functions: ["stopHostOwner", "withHostCleanupFailure (when present)", "launchJavaHost",
    "terminateOwnedJavaHost", "reportJavaHostStopFailure", "restartJavaHost"],
}));

type Host = { readonly id: string };
type Window = { isDestroyed: () => boolean };
interface Entrypoints {
  launchJavaHost(workspace: string): Promise<unknown>;
  restartJavaHost(generation: number, workspace: string): Promise<void>;
  configure(window: Window, workspace: string): void;
  snapshot(): { owner: Host | undefined; inFlight: boolean };
}

function fixture(failures: {
  readonly startup?: Error;
  readonly renderer?: Error;
  readonly stop?: Error;
}) {
  const workspace = "/controlled/owned-workspace";
  const host: Host = { id: "controlled-host" };
  const calls: string[] = [];
  const scheduled: string[] = [];
  const diagnostics: Array<{ scope: string; detail: string }> = [];
  const dialogs: Array<{ title: string; detail: string }> = [];
  let api!: Entrypoints;
  const context = {
    Error, AggregateError,
    DESKTOP_SMOKE_MODE: "",
    JavaHostDiagnostics: class { render(): string { return ""; } },
    resolveJavaHostLaunch: () => ({ executable: "controlled-boundary", arguments: [] }),
    spawnJavaHost: async (_launch: unknown, requestedWorkspace: string): Promise<Host> => {
      assert.equal(requestedWorkspace, workspace);
      calls.push("spawn");
      return host;
    },
    waitForStartupFrame: async (owner: Host) => {
      assert.equal(owner, host);
      calls.push("startup-frame");
      if (failures.startup !== undefined) throw failures.startup;
      return { protocolVersion: 1, pid: 41, port: 41329, appProtocolSha256: "a".repeat(64),
        epoch: "e".repeat(22), capability: "c".repeat(43) };
    },
    observeJavaHost: (owner: Host): void => { assert.equal(owner, host); calls.push("observe"); },
    terminateJavaHostChild: async (owner: Host): Promise<void> => {
      assert.equal(owner, host);
      assert.equal(api.snapshot().owner, host);
      calls.push("physical-stop");
      if (failures.stop !== undefined) throw failures.stop;
    },
    currentRendererNavigationHint: () => ({ sessionId: "owned-session" }),
    loadJavaRenderer: async (_window: Window, launched: { child: Host }, sessionId?: string): Promise<void> => {
      assert.equal(launched.child, host);
      assert.equal(sessionId, "owned-session");
      calls.push("renderer");
      if (failures.renderer !== undefined) throw failures.renderer;
    },
    smokeTrace: (_event: string): void => undefined,
    scheduleJavaHostRestart: (detail: string): void => { scheduled.push(detail); },
    reportNativeDiagnostic: (scope: string, detail: string): void => { diagnostics.push({ scope, detail }); },
    desktopCopy: (key: string): string => key,
    dialog: { showErrorBox: (title: string, detail: string): void => { dialogs.push({ title, detail }); } },
    app: { quit: (): never => { throw new Error("Unexpected app.quit in a live-window case"); } },
  };
  // Actual state and actual functions share one lexical environment, exactly as
  // in main/index.ts. Only external effects and the initial owned window are
  // controlled; the fixture never assigns an expected cleanup outcome.
  const program = [
    "(() => {",
    ...actualState,
    ...actualFunctions,
    "return { launchJavaHost, restartJavaHost,",
    "configure(window, workspace) { mainWindow = window; activeWorkspace = workspace; },",
    "snapshot() { return { owner: javaHost, inFlight: hostRestartInFlight }; } };",
    "})()",
  ].join("\n");
  const compiled = ts.transpileModule(program, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
    reportDiagnostics: true,
  });
  assert.deepEqual(compiled.diagnostics ?? [], []);
  api = runInContext(compiled.outputText, createContext(context)) as Entrypoints;
  api.configure({ isDestroyed: () => false }, workspace);
  return { api, workspace, host, calls, scheduled, diagnostics, dialogs };
}

test("launch preserves startup failure and unconfirmed physical cleanup together", async () => {
  const primary = new Error("startup frame timed out");
  const cleanup = new Error("previous Host process tree has not stopped");
  const f = fixture({ startup: primary, stop: cleanup });
  await assert.rejects(f.api.launchJavaHost(f.workspace), (failure: unknown) => {
    assert.ok(failure instanceof AggregateError);
    assert.equal(failure.cause, primary);
    assert.deepEqual(failure.errors, [primary, cleanup]);
    assert.ok(failure.message.includes(primary.message));
    assert.ok(failure.message.includes(cleanup.message));
    return true;
  });
  assert.equal(f.api.snapshot().owner, f.host);
  assert.deepEqual(f.calls, ["spawn", "startup-frame", "physical-stop"]);
  assert.deepEqual(f.scheduled, []);
});

test("launch rethrows the original startup failure after confirmed cleanup", async () => {
  const primary = new Error("startup output failed");
  const f = fixture({ startup: primary });
  await assert.rejects(f.api.launchJavaHost(f.workspace), (failure: unknown) => failure === primary);
  assert.equal(f.api.snapshot().owner, undefined);
  assert.deepEqual(f.calls, ["spawn", "startup-frame", "physical-stop"]);
  assert.deepEqual(f.scheduled, []);
});

test("restart displays both failures and retains the unresolved owner without scheduling another", async () => {
  const primary = new Error("Renderer resumption failed");
  const cleanup = new Error("previous Host process tree has not stopped");
  const f = fixture({ renderer: primary, stop: cleanup });
  await f.api.restartJavaHost(0, f.workspace);
  assert.equal(f.api.snapshot().owner, f.host);
  assert.equal(f.api.snapshot().inFlight, false);
  assert.deepEqual(f.calls, ["spawn", "startup-frame", "observe", "renderer", "physical-stop"]);
  assert.deepEqual(f.scheduled, []);
  assert.equal(f.dialogs.length, 1);
  assert.equal(f.diagnostics.length, 1);
  assert.equal(f.diagnostics[0]!.scope, "host-stop");
  assert.equal(f.diagnostics[0]!.detail, f.dialogs[0]!.detail);
  assert.ok(f.dialogs[0]!.detail.includes(primary.message));
  assert.ok(f.dialogs[0]!.detail.includes(cleanup.message));
});

test("restart schedules the original failure only after confirmed owner cleanup", async () => {
  const primary = new Error("Renderer resumption failed");
  const f = fixture({ renderer: primary });
  await f.api.restartJavaHost(0, f.workspace);
  assert.equal(f.api.snapshot().owner, undefined);
  assert.equal(f.api.snapshot().inFlight, false);
  assert.deepEqual(f.calls, ["spawn", "startup-frame", "observe", "renderer", "physical-stop"]);
  assert.deepEqual(f.scheduled, [primary.message]);
  assert.deepEqual(f.diagnostics, []);
  assert.deepEqual(f.dialogs, []);
});
