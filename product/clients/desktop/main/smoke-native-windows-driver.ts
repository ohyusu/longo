import type { App, BrowserWindow } from "electron";
import { boundedDiagnostic } from "./smoke-diagnostics.js";
import { requireNativeWindowsSmokeFixture } from "./smoke-native-windows.js";

interface NativeWindowsSmokeDependencies {
  readonly app: Pick<App, "isPackaged" | "quit">;
  readonly currentWindow: () => BrowserWindow | undefined;
  readonly smokeTrace: (phase: string) => void;
  readonly clickSmokeButton: (label: RegExp, action: string) => Promise<void>;
  readonly enterSmokePrompt: (text: string, action: string) => Promise<void>;
  readonly waitForSmokeRenderer: (
    probe: () => Promise<unknown>, label: string | (() => string), timeoutMs?: number,
  ) => Promise<void>;
  readonly waitForSmokeCopy: (copy: RegExp, label: string, timeoutMs?: number) => Promise<void>;
  readonly waitForSmokeText: (text: string, timeoutMs?: number) => Promise<void>;
}

/** Packaged Windows fixture steps; ordinary task policy stays with the Host. */
export function createNativeWindowsSmokeDriver({
  app, currentWindow, smokeTrace, clickSmokeButton, enterSmokePrompt,
  waitForSmokeRenderer, waitForSmokeCopy, waitForSmokeText,
}: NativeWindowsSmokeDependencies) {
  function isPackagedWindows(): boolean {
    return process.platform === "win32" && app.isPackaged;
  }

  async function selectFullAccess(): Promise<void> {
    if (!isPackagedWindows()) return;
    requireNativeWindowsSmokeFixture(process.platform, process.env);
    const selected = () => currentWindow()?.webContents.executeJavaScript(`(() => {
    const trigger = [...document.querySelectorAll('[role="combobox"]')].find((candidate) =>
      /^(Choose task permissions|选择任务权限)$/u.test(candidate.getAttribute('aria-label') ?? ''));
    return trigger instanceof HTMLElement
      && /^(Full access|完全访问权限)/u.test(trigger.innerText.trim());
  })()`) ?? Promise.resolve(false);
    if (!await selected()) {
      await clickSmokeButton(/^(Choose task permissions|选择任务权限)$/u, "fixture explicit permission selection");
      await waitForSmokeRenderer(() => currentWindow()?.webContents.executeJavaScript(`(() => {
      const option = [...document.querySelectorAll('[role="option"]')].find((candidate) =>
        /^(Full access|完全访问权限)/u.test(candidate.textContent?.trim() ?? ''));
      if (!(option instanceof HTMLElement) || option.getAttribute('aria-disabled') === 'true') return false;
      option.click();
      return true;
    })()`) ?? Promise.resolve(false), "fixture Full access option");
      await waitForSmokeRenderer(selected, "fixture explicit Full access acknowledgement");
    }
    smokeTrace("windows-explicit-full-access");
  }

  async function runSandboxRefusal(generation: number): Promise<void> {
    if (!isPackagedWindows() || generation !== 1) {
      throw new Error("Unexpected native Windows sandbox refusal scenario");
    }
    requireNativeWindowsSmokeFixture(process.platform, process.env);
    const window = currentWindow();
    if (window === undefined || window.isDestroyed()) throw new Error("Windows refusal smoke has no Renderer");
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const trigger = [...document.querySelectorAll('[role="combobox"]')].find((candidate) =>
      /^(Choose task permissions|选择任务权限)$/u.test(candidate.getAttribute('aria-label') ?? ''));
    return trigger instanceof HTMLElement
      && /^(Request approval|请求批准)/u.test(trigger.innerText.trim());
  })()`), "native Windows default approval policy");
    const prompt = "Verify unsupported native Windows sandbox admission.";
    await enterSmokePrompt(prompt, "native Windows default task submission");
    await clickSmokeButton(/^(Send|发送)$/u, "native Windows default task submission");
    await waitForSmokeCopy(
      /(?:This task requires a local command sandbox\. The native Windows host does not provide one\.|此任务需要本地命令沙箱，Windows 原生版本暂不支持。)/u,
      "native Windows sandbox refusal",
    );
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(`(() => {
    const editor = document.querySelector('[data-composer-input="true"]');
    return editor instanceof HTMLElement && editor.innerText.trim() === ${JSON.stringify(prompt)}
      && document.querySelectorAll('[data-session-selected]').length === 0;
  })()`), "refused task retains draft without creating a Session");
    smokeTrace("windows-default-sandbox-refused");
    setImmediate(() => app.quit());
  }

  function driveSandboxRefusal(generation: number): Promise<void> {
    return runSandboxRefusal(generation).catch((cause: unknown) => {
      smokeTrace(`windows-sandbox-refusal-failed:${boundedDiagnostic(
        cause instanceof Error ? cause.message : String(cause),
      )}`);
      process.exitCode = 1;
      app.quit();
    });
  }

  async function finishReadOnlyRecovery(window: BrowserWindow): Promise<void> {
    // Native Windows cannot provide the approval-gated command sandbox.
    // The explicitly selected fixture policy exercises a read-only tool.
    await waitForSmokeText("Active Run recovered through streaming and read-only tool execution.", 20_000);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
      `document.querySelector('[data-approval-dock]') === null`,
    ), "read-only Windows tool settlement");
    smokeTrace("active-read-tool-recovered");
    smokeTrace("active-run-complete");
    setImmediate(() => app.quit());
  }

  async function waitForHostPatchSettlement(window: BrowserWindow): Promise<void> {
    await waitForSmokeText("Streaming checkpoint before Java Host recovery.", 20_000);
    await waitForSmokeRenderer(() => window.webContents.executeJavaScript(
      `document.querySelector('[data-approval-dock]') === null`,
    ), "native Windows explicit Full access patch settlement");
    smokeTrace("active-host-patch-full-access-settled");
  }

  return { isPackagedWindows, selectFullAccess, driveSandboxRefusal, finishReadOnlyRecovery, waitForHostPatchSettlement };
}
