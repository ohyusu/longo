import type { BrowserWindow, ProcessMetric } from "electron";
import { smokeSessionSelectionExpression } from "./smoke-session-selection.js";

export async function measureSmokeSessionSelection(
  targetSessionId: string,
  action: string,
  currentWindow: () => BrowserWindow | undefined,
  waitForRenderer: (probe: () => Promise<unknown>, label: string, timeoutMs: number) => Promise<void>,
): Promise<number> {
  // Foreground interaction latency cannot be measured in an occluded page.
  // Establish visibility before starting the clock, never substitute a timer
  // for a frame or change the shipping app's background scheduling policy.
  const window = currentWindow();
  if (window === undefined) throw new Error(`${action} has no active Renderer`);
  window.show();
  window.focus();
  window.webContents.focus();
  await waitForRenderer(async () => window.isFocused() && await window.webContents.executeJavaScript(
    "document.visibilityState === 'visible' && document.hasFocus()",
  ), `${action} requires a visible Desktop window`, 5_000);
  process.stdout.write(`[desktop-probe] selection:start:${action}\n`);
  const visibleWindow = currentWindow();
  if (visibleWindow !== undefined) {
    process.stdout.write(`[desktop-probe] window:${JSON.stringify({
      visible: visibleWindow.isVisible(), minimized: visibleWindow.isMinimized(),
      focused: visibleWindow.isFocused(),
      throttling: visibleWindow.webContents.backgroundThrottling,
    })}\n`);
  }
  const execution = currentWindow()?.webContents.executeJavaScript(
    smokeSessionSelectionExpression(targetSessionId, action),
  );
  if (execution === undefined) throw new Error(`${action} has no active Renderer`);
  let watchdog: ReturnType<typeof setTimeout> | undefined;
  const measured: unknown = await Promise.race([
    execution,
    new Promise<never>((_, reject) => {
      watchdog = setTimeout(() => reject(new Error(`${action} Renderer selection watchdog expired`)), 20_000);
    }),
  ]).finally(() => {
    if (watchdog !== undefined) clearTimeout(watchdog);
  });
  if (typeof measured !== "number" || !Number.isFinite(measured) || measured < 0) {
    throw new Error(`${action} returned invalid Renderer timing evidence`);
  }
  process.stdout.write(`[desktop-probe] selection:complete:${action}\n`);
  return measured;
}

export async function installSmokeLongTaskObserver(window: BrowserWindow): Promise<void> {
  const installed = await window.webContents.executeJavaScript(`(() => {
    if (!('PerformanceObserver' in window)) return false;
    window.__longoSmokeLongTasks = [];
    const supported = PerformanceObserver.supportedEntryTypes?.includes('longtask') === true;
    if (!supported) return false;
    window.__longoSmokeLongTaskObserver?.disconnect();
    window.__longoSmokeLongTaskObserver = new PerformanceObserver((list) => {
      for (const entry of list.getEntries()) window.__longoSmokeLongTasks.push(entry.duration);
    });
    window.__longoSmokeLongTaskObserver.observe({ type: 'longtask', buffered: true });
    return true;
  })()`);
  if (installed !== true) throw new Error("Chromium Long Tasks API is unavailable in the Desktop Renderer");
}

export async function resetSmokeLongTasks(window: BrowserWindow): Promise<void> {
  const reset = await window.webContents.executeJavaScript(`(() => {
    if (!Array.isArray(window.__longoSmokeLongTasks)) return false;
    window.__longoSmokeLongTaskObserver.takeRecords();
    window.__longoSmokeLongTasks.length = 0;
    return true;
  })()`);
  if (reset !== true) throw new Error("Desktop Renderer Long Task evidence was not initialized");
}

export async function readSmokeLongTasks(window: BrowserWindow): Promise<readonly number[]> {
  const durations: unknown = await window.webContents.executeJavaScript(`(() =>
    Array.isArray(window.__longoSmokeLongTasks)
      ? window.__longoSmokeLongTasks.concat(window.__longoSmokeLongTaskObserver.takeRecords().map((entry) => entry.duration))
      : null
  )()`);
  if (!Array.isArray(durations) || !durations.every((duration) => typeof duration === "number")) {
    throw new Error("Desktop Renderer Long Task evidence is invalid");
  }
  return durations;
}

export async function recordSmokeMemory(
  window: BrowserWindow,
  metrics: readonly ProcessMetric[],
  metric: (name: string, value: number) => void,
  phase = "",
): Promise<void> {
  const rendererPid = window.webContents.getOSProcessId();
  const renderer = metrics.find((metric) => metric.pid === rendererPid);
  if (renderer === undefined) throw new Error("Desktop Renderer memory evidence is unavailable");
  const rendererHeap: unknown = await window.webContents.executeJavaScript(`(() => {
    const memory = performance.memory;
    return memory && Number.isFinite(memory.usedJSHeapSize) && Number.isFinite(memory.totalJSHeapSize)
      ? {
          used: memory.usedJSHeapSize,
          total: memory.totalJSHeapSize,
          domNodes: document.getElementsByTagName('*').length,
        }
      : null;
  })()`);
  if (rendererHeap === null || typeof rendererHeap !== "object"
      || !("used" in rendererHeap) || typeof rendererHeap.used !== "number"
      || !("total" in rendererHeap) || typeof rendererHeap.total !== "number"
      || !("domNodes" in rendererHeap) || typeof rendererHeap.domNodes !== "number") {
    throw new Error("Desktop Renderer heap evidence is unavailable");
  }
  let totalWorkingSetKilobytes = 0;
  for (const metric of metrics) {
    totalWorkingSetKilobytes += metric.memory.workingSetSize;
  }
  const prefix = phase.length === 0 ? "" : `memory-${phase}-`;
  metric(`${prefix}app-working-set-mb`, totalWorkingSetKilobytes / 1_024);
  metric(`${prefix}renderer-working-set-mb`, renderer.memory.workingSetSize / 1_024);
  metric(`${prefix}renderer-used-js-heap-mb`, rendererHeap.used / (1_024 * 1_024));
  metric(`${prefix}renderer-total-js-heap-mb`, rendererHeap.total / (1_024 * 1_024));
  metric(`${prefix}renderer-dom-nodes`, rendererHeap.domNodes);
}
