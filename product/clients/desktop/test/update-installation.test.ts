import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";
import * as ts from "typescript";
import { DESKTOP_CHANNELS } from "../bridge/channels.js";

type Result = { supported: true; value: unknown } | { supported: false; reason: string };
type Handler = (event: unknown) => Promise<Result>;
type CheckResult = { isUpdateAvailable: boolean; updateInfo: { version: string } } | null;
const main = sourceFile("../main/index.ts");
const idle = sourceFile("../main/idle-host-shutdown.ts");

function sourceFile(relative: string): ts.SourceFile {
  const url = new URL(relative, import.meta.url);
  return ts.createSourceFile(url.pathname, readFileSync(url, "utf8"), ts.ScriptTarget.Latest, true);
}

function declaration(name: string, source = main): string {
  const found = source.statements.find((node) => ts.isFunctionDeclaration(node) && node.name?.text === name);
  assert.ok(found, `Missing first-party function: ${name}`);
  return found.getText(source).replace(/^export\s+/u, "");
}

function deferred(): { promise: Promise<void>; resolve: () => void; reject: (cause: Error) => void } {
  let resolve = (): void => undefined;
  let reject = (_cause: Error): void => undefined;
  const promise = new Promise<void>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, resolve, reject };
}

function fixture() {
  const handlers = new Map<string, Handler>();
  const calls: string[] = [];
  const download = deferred();
  const host = { id: "original-host" };
  const endpoint = { port: 41329, epoch: "original-epoch", capability: "unused-startup-canary" };
  const autoUpdater = Object.assign(new EventEmitter(), {
    checkForUpdates: async (): Promise<CheckResult> => {
      calls.push("check");
      return { isUpdateAvailable: false, updateInfo: { version: "3.0.0" } };
    },
    downloadUpdate: async (): Promise<void> => {
      calls.push("download");
      await download.promise;
      calls.push("downloaded");
    },
    quitAndInstall: (): void => { calls.push("install"); },
  });
  const ctx = {
    ipcMain: { on: () => undefined, handle: (channel: string, handler: Handler): void => { handlers.set(channel, handler); } },
    DESKTOP_CHANNELS,
    trustedSender: () => true,
    allowPrereleaseUpdates: () => false,
    app: { isPackaged: true, getVersion: () => "4.0.0" },
    updateAvailable: true,
    updateOperationInFlight: false,
    hostTransitioning: false,
    switchingWorkspace: false,
    hostRestartInFlight: false,
    desktopQuitting: false,
    javaHost: host as typeof host | undefined,
    javaHostEndpoints: new WeakMap([[host, endpoint]]),
    busy: false,
    updaterLoads: 0,
    loadDesktopModule: (name: string) => {
      assert.equal(name, "electron-updater");
      ctx.updaterLoads += 1;
      return { autoUpdater };
    },
    autoUpdater,
    supported: (value: unknown): Result => ({ supported: true, value }),
    unsupported: (reason: string): Result => ({ supported: false, reason }),
    cancelHostRestart: (): void => { calls.push("cancel-restart"); },
    terminateOwnedJavaHost: async (owner: object): Promise<void> => {
      assert.equal(owner, host);
      assert.equal(ctx.javaHost, owner);
      calls.push("physical-stop");
      ctx.javaHost = undefined;
    },
    scheduleJavaHostRestart: (): void => { calls.push("restart"); },
    mainWindow: { webContents: { session: {
      fetch: async (url: string, options: RequestInit): Promise<Response> => {
        calls.push("shutdown:" + new URL(url).pathname);
        assert.equal(url, "http://127.0.0.1:41329/_shutdown-if-idle");
        assert.equal(options.method, "POST");
        assert.equal(options.credentials, "include");
        assert.equal(options.redirect, "error");
        assert.deepEqual(options.headers, { Origin: "http://127.0.0.1:41329" });
        return new Response(null, {
          status: ctx.busy ? 409 : 204, headers: { "X-CompileFlow-Instance": endpoint.epoch },
        });
      },
    } } },
    Response, AbortSignal, setTimeout,
  };
  // Execute the actual IPC registration and lifecycle functions without starting
  // Electron. Only the updater, native process and authenticated HTTP effects are
  // fakes; no second copy of the installation decision exists in this test.
  const source = [
    declaration("requestIdleHostShutdown", idle),
    declaration("isVersion"),
    declaration("installAvailableUpdate"),
    "let configuredUpdater;",
    declaration("getDesktopUpdater"),
    declaration("registerDesktopBridge"),
    "registerDesktopBridge();",
  ].join("\n");
  const compiled = ts.transpileModule(source, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  }).outputText;
  runInContext(compiled, createContext(ctx));
  const invoke = (channel: string = DESKTOP_CHANNELS.restartToUpdate): Promise<Result> => {
    const handler = handlers.get(channel);
    assert.ok(handler);
    return handler({});
  };
  return { ctx, calls, download, host, endpoint, invoke };
}

test("loads and configures the platform updater once on the first packaged update action", async () => {
  const f = fixture();
  assert.equal(f.ctx.updaterLoads, 0);
  f.ctx.app.isPackaged = false;
  assert.equal((await f.invoke(DESKTOP_CHANNELS.checkUpdate)).supported, false);
  assert.equal(f.ctx.updaterLoads, 0);

  f.ctx.app.isPackaged = true;
  assert.equal((await f.invoke(DESKTOP_CHANNELS.checkUpdate)).supported, true);
  assert.equal((await f.invoke(DESKTOP_CHANNELS.checkUpdate)).supported, true);
  assert.equal(f.ctx.updaterLoads, 1);
  assert.equal(f.ctx.autoUpdater.listenerCount("update-available"), 1);
  assert.equal(f.ctx.autoUpdater.listenerCount("update-not-available"), 1);
});

for (const [available, remoteVersion, expectedVersion] of [
  [false, "3.0.0", "4.0.0"],
  [false, "5.0.0", "4.0.0"],
  [true, "5.0.0", "5.0.0"],
] as const) {
  test(`updater policy owns availability: ${available}/${remoteVersion}`, async () => {
    const f = fixture();
    f.ctx.autoUpdater.checkForUpdates = async () => ({
      isUpdateAvailable: available, updateInfo: { version: remoteVersion },
    });
    const result = await f.invoke(DESKTOP_CHANNELS.checkUpdate);
    assert.equal(result.supported, true);
    if (result.supported) assert.deepEqual(result.value, { available, version: expectedVersion });
    assert.equal(f.ctx.updateAvailable, available);
  });
}

test("a task admitted during download blocks installation at the original Java boundary", async () => {
  const f = fixture();
  const pending = f.invoke();
  assert.deepEqual(f.calls, ["download"]);
  assert.equal(f.ctx.hostTransitioning, false);
  f.ctx.busy = true;
  f.download.resolve();
  assert.deepEqual(await pending, { supported: false, reason: "desktop.productRestartBusy" });
  assert.deepEqual(f.calls, ["download", "downloaded", "cancel-restart", "shutdown:/_shutdown-if-idle"]);
  assert.equal(f.ctx.javaHost, f.host);
  assert.equal(f.ctx.hostTransitioning, false);
  assert.equal(f.ctx.updateOperationInFlight, false);
});

test("exact idle admission precedes physical stop and installer handoff", async () => {
  const f = fixture();
  const pending = f.invoke();
  f.download.resolve();
  assert.equal((await pending).supported, true);
  assert.deepEqual(f.calls, [
    "download", "downloaded", "cancel-restart", "shutdown:/_shutdown-if-idle", "physical-stop", "install",
  ]);
  assert.equal(f.ctx.javaHost, undefined);
  assert.equal(f.ctx.hostTransitioning, true);
  assert.equal(f.ctx.updateOperationInFlight, true);
  // macOS may still be waiting for the native updater after the call returns.
  assert.equal(f.calls.includes("restart"), false);
  assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartBusy" });
});

for (const [status, epoch] of [[204, "stale-epoch"], [503, "original-epoch"]] as const) {
  test(`no installer or physical stop without an exact permit: ${status}/${epoch}`, async () => {
    const f = fixture();
    f.download.resolve();
    f.ctx.mainWindow.webContents.session.fetch = async () => new Response(null, {
      status, headers: { "X-CompileFlow-Instance": epoch },
    });
    assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartUnavailable" });
    assert.equal(f.ctx.javaHost, f.host);
    assert.deepEqual(f.calls, ["download", "downloaded", "cancel-restart"]);
    assert.equal(f.ctx.hostTransitioning, false);
  });
}

test("a lost shutdown response never authorizes forced stop or installation", async () => {
  const f = fixture();
  f.download.resolve();
  f.ctx.mainWindow.webContents.session.fetch = async () => { throw new Error("response lost"); };
  assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartUnavailable" });
  assert.equal(f.ctx.javaHost, f.host);
  assert.deepEqual(f.calls, ["download", "downloaded", "cancel-restart"]);
});

for (const firstStatus of [503, undefined]) {
  test("uncertain shutdown restores only the original workspace after completion " + firstStatus, async () => {
    const f = fixture();
    f.download.resolve();
    const paths: string[] = [];
    f.ctx.mainWindow.webContents.session.fetch = async (url: string) => {
      paths.push(new URL(url).pathname);
      if (paths.length === 1 && firstStatus === undefined) throw new Error("lost response");
      const status = paths.length === 1 ? firstStatus ?? 503 : paths.length === 2 ? 202 : 204;
      return new Response(null, { status, headers: { "X-CompileFlow-Instance": f.endpoint.epoch } });
    };
    assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartUnavailable" });
    assert.deepEqual(paths, ["/_shutdown-if-idle", "/_idle-shutdown-status", "/_idle-shutdown-status"]);
    assert.deepEqual(f.calls, ["download", "downloaded", "cancel-restart", "physical-stop", "restart"]);
  });
}

test("a permit from an old owner cannot stop a replacement owner", async () => {
  const f = fixture();
  const replacement = { id: "replacement-host" };
  f.download.resolve();
  f.ctx.mainWindow.webContents.session.fetch = async () => {
    f.ctx.javaHost = replacement;
    return new Response(null, { status: 204, headers: { "X-CompileFlow-Instance": f.endpoint.epoch } });
  };
  assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartBusy" });
  assert.equal(f.ctx.javaHost, replacement);
  assert.deepEqual(f.calls, ["download", "downloaded", "cancel-restart"]);
});

test("a sibling lifecycle transition started during download retains its ownership", async () => {
  const f = fixture();
  const pending = f.invoke();
  f.ctx.hostTransitioning = true;
  f.download.resolve();
  assert.deepEqual(await pending, { supported: false, reason: "desktop.productRestartBusy" });
  assert.deepEqual(f.calls, ["download", "downloaded"]);
  assert.equal(f.ctx.hostTransitioning, true);
  assert.equal(f.ctx.updateOperationInFlight, false);
});

test("an unproven physical stop prevents installation and replacement", async () => {
  const f = fixture();
  f.download.resolve();
  f.ctx.terminateOwnedJavaHost = async () => { throw new Error("old process remains alive"); };
  assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.updateInstallFailed" });
  assert.equal(f.ctx.javaHost, f.host);
  assert.deepEqual(f.calls, ["download", "downloaded", "cancel-restart", "shutdown:/_shutdown-if-idle"]);
  assert.equal(f.ctx.hostTransitioning, false);
});

test("download failure releases only its own install attempt", async () => {
  const f = fixture();
  const pending = f.invoke();
  f.download.reject(new Error("download unavailable"));
  assert.deepEqual(await pending, { supported: false, reason: "desktop.updateInstallFailed" });
  assert.deepEqual(f.calls, ["download"]);
  assert.equal(f.ctx.javaHost, f.host);
  assert.equal(f.ctx.updateOperationInFlight, false);
});

test("a second install or check is rejected while installation is pending", async () => {
  const f = fixture();
  const pending = f.invoke();
  assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartBusy" });
  assert.deepEqual(await f.invoke(DESKTOP_CHANNELS.checkUpdate),
    { supported: false, reason: "desktop.productRestartBusy" });
  assert.deepEqual(f.calls, ["download"]);
  f.ctx.busy = true;
  f.download.resolve();
  await pending;
});

for (const synchronous of [true, false]) {
  test(`updater error ${synchronous ? "during" : "after"} handoff releases the stopped Host for recovery`, async () => {
    const f = fixture();
    f.download.resolve();
    if (synchronous) f.ctx.autoUpdater.quitAndInstall = () => {
      f.calls.push("install");
      f.ctx.autoUpdater.emit("error", new Error("installer declined"));
    };
    const result = await f.invoke();
    if (synchronous) assert.deepEqual(result, { supported: false, reason: "desktop.updateInstallFailed" });
    else {
      assert.equal(result.supported, true);
      assert.equal(f.ctx.hostTransitioning, true);
      f.ctx.autoUpdater.emit("error", new Error("native update failed"));
    }
    assert.equal(f.ctx.hostTransitioning, false);
    assert.equal(f.ctx.updateOperationInFlight, false);
    assert.equal(f.ctx.autoUpdater.listenerCount("error"), 0);
    assert.equal(f.calls.filter((call) => call === "restart").length, 1);
  });
}

test("revalidates the selected update after a downloaded candidate was blocked by busy work", async () => {
  const f = fixture();
  let offeredVersion = "5.0.0";
  let selectedVersion = "";
  let downloadedVersion = "";
  let installedVersion = "";
  f.ctx.autoUpdater.checkForUpdates = async () => {
    selectedVersion = offeredVersion;
    f.ctx.autoUpdater.emit("update-available", { version: selectedVersion });
    return { isUpdateAvailable: true, updateInfo: { version: selectedVersion } };
  };
  // The real updater's download entry validates cached identity against its
  // current selection; quitAndInstall uses the already downloaded candidate.
  f.ctx.autoUpdater.downloadUpdate = async () => {
    downloadedVersion = selectedVersion;
    f.ctx.autoUpdater.emit("update-downloaded", { version: downloadedVersion });
  };
  f.ctx.autoUpdater.quitAndInstall = () => { installedVersion = downloadedVersion; };
  assert.deepEqual(await f.invoke(DESKTOP_CHANNELS.checkUpdate),
    { supported: true, value: { available: true, version: "5.0.0" } });
  f.ctx.busy = true;
  assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartBusy" });
  assert.equal(downloadedVersion, "5.0.0");
  assert.equal(installedVersion, "");
  assert.equal(f.ctx.javaHost, f.host);

  offeredVersion = "6.0.0";
  assert.deepEqual(await f.invoke(DESKTOP_CHANNELS.checkUpdate),
    { supported: true, value: { available: true, version: "6.0.0" } });
  f.ctx.busy = false;
  assert.equal((await f.invoke()).supported, true);
  assert.equal(installedVersion, "6.0.0");
});

test("a pending update check excludes installation until its candidate is settled", async () => {
  const f = fixture();
  const check = deferred();
  f.download.resolve();
  f.ctx.autoUpdater.checkForUpdates = async () => {
    f.calls.push("check");
    await check.promise;
    return { isUpdateAvailable: true, updateInfo: { version: "5.0.0" } };
  };
  const pending = f.invoke(DESKTOP_CHANNELS.checkUpdate);
  try {
    assert.deepEqual(await f.invoke(), { supported: false, reason: "desktop.productRestartBusy" });
    assert.deepEqual(f.calls, ["check"]);
    assert.equal(f.ctx.javaHost, f.host);
  } finally {
    check.resolve();
    await pending;
  }
  assert.equal((await f.invoke()).supported, true);
});

for (const failure of ["rejected", "invalid"] as const) {
  test(`a ${failure} update check releases the operation before another installation`, async () => {
    const f = fixture();
    f.ctx.autoUpdater.checkForUpdates = async () => {
      if (failure === "rejected") throw new Error("Update service unavailable");
      return { isUpdateAvailable: true, updateInfo: { version: "not a version" } };
    };
    assert.deepEqual(await f.invoke(DESKTOP_CHANNELS.checkUpdate), {
      supported: false,
      reason: failure === "rejected" ? "desktop.updateCheckFailed" : "desktop.updateVersionInvalid",
    });
    const pending = f.invoke();
    f.download.resolve();
    assert.equal((await pending).supported, true);
  });
}
