import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createContext, runInContext, runInNewContext } from "node:vm";
import * as ts from "typescript";
import { smokeStartupNavigationMetrics, smokeStartupObservationExpression, smokeStartupReadyExpression } from "../main/smoke-diagnostics.js";
import { WINDOWS_REFUSAL_MODE } from "../main/smoke-native-windows.js";

const source = ts.createSourceFile("index.ts", readFileSync(new URL("../main/index.ts", import.meta.url), "utf8"),
  ts.ScriptTarget.Latest, true);
let titleHandler: ts.Expression | undefined;
function findTitleHandler(node: ts.Node): void {
  if (ts.isCallExpression(node) && node.expression.getText(source) === "ipcMain.handle"
    && node.arguments[0]?.getText(source) === "DESKTOP_CHANNELS.setWindowTitle") titleHandler = node.arguments[1];
  ts.forEachChild(node, findTitleHandler);
}
findTitleHandler(source);
assert.ok(titleHandler, "The actual Desktop title IPC must be exercised");
const entry = ts.transpile(`globalThis.handleTitle = ${titleHandler.getText(source)};`, { target: ts.ScriptTarget.ES2022 });

function fixture() {
  class Element {
    dataset: { productStateReady?: string } = { productStateReady: "false" };
    visibility = "hidden";
    boxes = 1;
    sessionControl = false;
    getClientRects() { return Array.from({ length: this.boxes }, () => ({})); }
    querySelector() { return this.sessionControl ? {} : null; }
  }
  const main = new Element();
  let mounted = false;
  let navigationTimingAvailable = true;
  const evaluate = (expression: string) => runInNewContext(expression, {
    HTMLElement: Element,
    document: { querySelector: () => mounted ? main : null },
    getComputedStyle: (element: Element) => ({ visibility: element.visibility }),
    performance: {
      getEntriesByType: () => {
        if (!navigationTimingAvailable) throw new Error("Navigation timing unavailable");
        return [{ responseEnd: 50, domInteractive: 120, domContentLoadedEventEnd: 150, loadEventEnd: 0 }];
      },
      now: () => 345,
    },
  });
  const sample = () => evaluate(smokeStartupReadyExpression) as boolean;
  const pending: Array<{ probe: () => Promise<unknown>; resolve: () => void; reject: (error: Error) => void }> = [];
  const metrics: string[] = [];
  const traces: string[] = [];
  let quit = 0;
  let settledDeadlines = 0;
  const sender = { executeJavaScript: async (expression: string) => evaluate(expression), isDestroyed: () => false };
  const event = { sender, senderFrame: { url: "http://127.0.0.1:19001/" } };
  const context = createContext({
    URL, Promise, Error,
    trustedSender: () => true,
    isBoundedText: (value: unknown) => typeof value === "string",
    supported: (value: unknown) => ({ supported: true, value }),
    unsupported: (reason: string) => ({ supported: false, reason }),
    mainWindow: { webContents: sender, setTitle: () => undefined, isDestroyed: () => false },
    activeRendererOrigin: "http://127.0.0.1:19001",
    smokeRendererGeneration: 0,
    smokeRendererReadyIdentities: new Set<string>(),
    smokeRendererReadyCount: 0,
    DESKTOP_SMOKE: true,
    DESKTOP_SMOKE_MODE: "1",
    WINDOWS_REFUSAL_MODE,
    smokeStartupNavigationMetrics, smokeStartupObservationExpression,
    isRecord: (value: unknown) => value !== null && typeof value === "object" && !Array.isArray(value),
    waitForSmokeRenderer: (probe: () => Promise<unknown>) => new Promise<void>((resolve, reject) => {
      pending.push({ probe, resolve, reject });
    }),
    clearSmokeRendererDeadline: () => { settledDeadlines++; },
    smokeTrace: (value: string) => traces.push(value),
    smokeMetric: (name: string) => metrics.push(name),
    smokeProcessStartedAt: 0,
    performance: { now: () => 1234 },
    boundedDiagnostic: (value: string) => value,
    process: { exitCode: 0 },
    app: { quit: () => { quit++; } },
    setImmediate: (callback: () => void) => callback(),
  });
  runInContext(entry, context);
  return {
    main, sample, context, event, pending, metrics, traces,
    mount() { mounted = true; },
    omitNavigationTiming() { navigationTimingAvailable = false; },
    invoke: () => context.handleTitle(event, "Longo Code") as Promise<unknown>,
    counts: () => ({ quit, settledDeadlines }),
  };
}

test("the title IPC waits for a mounted, hydrated, visible workbench before recording startup or quitting", async () => {
  const view = fixture();
  const first = view.invoke();
  const duplicate = view.invoke();
  assert.equal(view.metrics.length, 0);
  assert.equal(view.counts().quit, 0);
  assert.equal(view.pending.length, 1);
  assert.equal(await view.pending[0]!.probe(), false);
  view.mount();
  assert.equal(await view.pending[0]!.probe(), false);
  view.main.dataset.productStateReady = "true";
  assert.equal(await view.pending[0]!.probe(), false);
  view.main.visibility = "visible";
  assert.equal(await view.pending[0]!.probe(), true);
  view.pending[0]!.resolve();
  await Promise.all([first, duplicate]);
  assert.deepEqual(view.metrics, ["cold-start-ms", "renderer-navigation-response-end-ms",
    "renderer-navigation-dom-interactive-ms", "renderer-navigation-dom-content-loaded-ms", "renderer-navigation-visible-ms"]);
  assert.equal(view.context.smokeRendererReadyCount, 1);
  assert.deepEqual(view.counts(), { quit: 1, settledDeadlines: 1 });
});

test("unavailable navigation timing does not turn visible readiness into a false failure", async () => {
  const view = fixture();
  view.mount();
  view.main.dataset.productStateReady = "true";
  view.main.visibility = "visible";
  view.omitNavigationTiming();
  const ready = view.invoke();
  assert.equal(await view.pending[0]!.probe(), true);
  view.pending[0]!.resolve();
  await ready;
  assert.deepEqual(view.metrics, ["cold-start-ms"]);
  assert.equal(view.counts().quit, 1);
});

test("a replaced Host makes its pending probe inert and preserves the new deadline", async () => {
  const view = fixture();
  const previous = view.invoke();
  view.context.activeRendererOrigin = "http://127.0.0.1:19002";
  assert.equal(await view.pending[0]!.probe(), true);
  view.pending[0]!.resolve();
  await previous;
  assert.equal(view.context.smokeRendererReadyCount, 0);
  assert.deepEqual(view.counts(), { quit: 0, settledDeadlines: 0 });
});

test("a crashed Renderer cannot fail its replacement when the previous request rejects", async () => {
  const view = fixture();
  const previous = view.invoke();
  view.context.smokeRendererGeneration += 1;
  view.pending[0]!.reject(new Error("old execution context destroyed"));
  await previous;
  assert.equal(view.context.process.exitCode, 0);
  assert.equal(view.counts().quit, 0);
  assert.equal(view.metrics.length, 0);
});

test("an unreadied current Renderer fails startup and retains its diagnostic", async () => {
  const view = fixture();
  const pending = view.invoke();
  view.pending[0]!.reject(new Error("visible product startup did not become ready"));
  await pending;
  assert.equal(view.context.process.exitCode, 1);
  assert.equal(view.counts().quit, 1);
  assert.equal(view.metrics.length, 0);
  assert.equal(view.counts().settledDeadlines, 0);
  assert.match(view.traces[0]!, /renderer-startup-failed:visible product startup/u);
});

test("closing the window invalidates its pending readiness request", async () => {
  const view = fixture();
  const previous = view.invoke();
  view.context.mainWindow.isDestroyed = () => true;
  assert.equal(await view.pending[0]!.probe(), true);
  view.pending[0]!.resolve();
  await previous;
  assert.equal(view.metrics.length, 0);
  assert.deepEqual(view.counts(), { quit: 0, settledDeadlines: 0 });
});

test("the Session control surface is admitted and a root without layout boxes is still pending", () => {
  const view = fixture();
  view.mount();
  delete view.main.dataset.productStateReady;
  view.main.visibility = "visible";
  assert.equal(view.sample(), false, "A visible startup shell, failure surface or empty main is pending");
  view.main.sessionControl = true;
  assert.equal(view.sample(), true);
  view.main.boxes = 0;
  assert.equal(view.sample(), false);
});
