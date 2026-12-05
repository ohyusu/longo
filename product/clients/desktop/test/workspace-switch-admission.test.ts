import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import ts from "typescript";

// Execute the actual replacement boundary with process/window I/O isolated.
// This exercises every caller of switchWorkspace without starting Electron.
const source = readFileSync(new URL("../main/index.ts", import.meta.url), "utf8");
const boundary = source.slice(source.indexOf("async function switchWorkspace("), source.indexOf("async function restartProduct("));
const compiled = ts.transpileModule(boundary, { compilerOptions: { target: ts.ScriptTarget.ESNext } }).outputText;
function fixture(busy: boolean, replacement: boolean) {
  const trace: string[] = [];
  const host = {};
  const create = new Function("trace", "host", "busy", "replacement", `
    const developmentRenderer = undefined;
    let switchingWorkspace = false, hostTransitioning = false, hostRestartInFlight = false, desktopQuitting = false;
    let activeWorkspace = "A", javaHost = host, hostRestartFailureTimes = [];
    const javaHostEndpoints = new Map([[host, {epoch:"A"}]]);
    const canonicalWorkspaceDirectory = (path) => path;
    const sendWorkspaceTransition = (state) => trace.push(state.status);
    const cancelHostRestart = () => {};
    const currentRendererNavigationHint = () => undefined;
    const mainWindow = {webContents:{session:{fetch(){}}}};
    const requestIdleHostShutdown = async () => {
      trace.push("permit");
      await Promise.resolve();
      if (replacement) javaHost = {};
      return busy ? {supported:false,reason:"desktop.productRestartBusy"} : {supported:true};
    };
    const terminateJavaHost = async () => { trace.push("terminate"); javaHost = undefined; };
    const launchJavaHost = async () => { trace.push("launch"); javaHost = {}; return javaHost; };
    const loadJavaRenderer = async () => { trace.push("renderer"); };
    const rememberRecentWorkspace = () => {};
    const desktopCopy = (key) => key;
    const dialog = { showMessageBox: async () => {} };
    const scheduleJavaHostRestart = () => trace.push("restart");
    ${compiled}
    return { run:switchWorkspace, state:()=>({switchingWorkspace,hostTransitioning,activeWorkspace,javaHost}) };
  `);
  return { trace, host, ...create(trace, host, busy, replacement) };
}

for (const reason of ["active", "waiting-approval", "authority-replaced"]) test(`workspace replacement preserves Host on ${reason}`, async () => {
  const f = fixture(reason !== "authority-replaced", reason === "authority-replaced");
  assert.equal(await f.run("B"), false);
  assert.deepEqual(f.trace, ["started", "permit", "failed"]);
  assert.equal(f.state().activeWorkspace, "A");
  assert.equal(f.state().hostTransitioning, false);
  assert.equal(f.state().switchingWorkspace, false);
  if (reason !== "authority-replaced") assert.equal(f.state().javaHost, f.host);
});

test("idle owned Host replacement obtains permission before terminating", async () => {
  const f = fixture(false, false);
  assert.equal(await f.run("B"), true);
  assert.deepEqual(f.trace, ["started", "permit", "terminate", "launch", "renderer"]);
  assert.equal(f.state().activeWorkspace, "B");
});
