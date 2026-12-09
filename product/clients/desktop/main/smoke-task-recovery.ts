import { requireNativeWindowsSmokeFixture } from "./smoke-native-windows.js";

const windowsSandboxRefusalCopy = new RegExp(
  "This task needs a command sandbox that native Windows cannot provide\\. "
    + "Use Plan mode to read the project, or run coding tasks on macOS or Linux with a supported sandbox\\."
    + "|此任务需要 Windows 原生版本尚未提供的命令沙箱。"
    + "可切换为规划模式阅读项目，或在支持沙箱的 macOS、Linux 上执行编码任务。",
  "u",
);

interface TaskRecoverySmokePort {
  readonly platform: string;
  readonly packaged: boolean;
  readonly environment: NodeJS.ProcessEnv;
  evaluate(script: string): Promise<unknown>;
  wait(probe: () => Promise<unknown>, label: string, timeoutMs?: number): Promise<void>;
  click(label: RegExp, action: string): Promise<void>;
  enterPrompt(text: string, action: string): Promise<void>;
  waitCopy(copy: RegExp, label: string, timeoutMs?: number): Promise<void>;
  waitText(text: string, timeoutMs?: number): Promise<void>;
  trace(phase: string): void;
  quit(): void;
}

/** Drive task-specific smoke actions through the real Renderer, not a second runtime. */
export function createTaskRecoverySmoke(port: TaskRecoverySmokePort) {
  const nativeWindows = port.platform === "win32" && port.packaged;

  async function selectFullAccess(): Promise<void> {
    if (!nativeWindows) return;
    requireNativeWindowsSmokeFixture(port.platform, port.environment);
    const selected = () => port.evaluate(`(() => {
      const trigger = [...document.querySelectorAll('[role="combobox"]')].find((candidate) =>
        /^(Choose task permissions|选择任务权限)$/u.test(candidate.getAttribute('aria-label') ?? ''));
      return trigger instanceof HTMLElement
        && /^(Full access|完全访问权限)/u.test(trigger.innerText.trim());
    })()`);
    if (!await selected()) {
      await port.click(/^(Choose task permissions|选择任务权限)$/u, "fixture explicit permission selection");
      await port.wait(() => port.evaluate(`(() => {
        const option = [...document.querySelectorAll('[role="option"]')].find((candidate) =>
          /^(Full access|完全访问权限)/u.test(candidate.textContent?.trim() ?? ''));
        if (!(option instanceof HTMLElement) || option.getAttribute('aria-disabled') === 'true') return false;
        option.click();
        return true;
      })()`), "fixture Full access option");
      await port.wait(selected, "fixture explicit Full access acknowledgement");
    }
    port.trace("windows-explicit-full-access");
  }

  async function verifyDefaultRefusal(generation: number): Promise<void> {
    if (!nativeWindows || generation !== 1) {
      throw new Error("Unexpected native Windows sandbox refusal scenario");
    }
    requireNativeWindowsSmokeFixture(port.platform, port.environment);
    await port.wait(() => port.evaluate(`(() => {
      const trigger = [...document.querySelectorAll('[role="combobox"]')].find((candidate) =>
        /^(Choose task permissions|选择任务权限)$/u.test(candidate.getAttribute('aria-label') ?? ''));
      return trigger instanceof HTMLElement
        && /^(Request approval|请求批准)/u.test(trigger.innerText.trim());
    })()`), "native Windows default approval policy");
    const prompt = "Verify unsupported native Windows sandbox admission.";
    await port.enterPrompt(prompt, "native Windows default task submission");
    await port.click(/^(Send|发送)$/u, "native Windows default task submission");
    await port.waitCopy(
      windowsSandboxRefusalCopy,
      "native Windows sandbox refusal",
    );
    await port.wait(() => port.evaluate(`(() => {
      const editor = document.querySelector('[data-composer-input="true"]');
      return editor instanceof HTMLElement && editor.innerText.trim() === ${JSON.stringify(prompt)}
        && document.querySelectorAll('[data-session-selected]').length === 0;
    })()`), "refused task retains draft without creating a Session");
    port.trace("windows-default-sandbox-refused");
    port.quit();
  }

  async function verifyRecoveryRefusal(): Promise<void> {
    if (!nativeWindows || port.environment.LONGO_DESKTOP_SMOKE !== "active-host-crash") {
      throw new Error("Unexpected native Windows Host recovery scenario");
    }
    requireNativeWindowsSmokeFixture(port.platform, port.environment);
    await port.waitCopy(windowsSandboxRefusalCopy, "native Windows recovery sandbox refusal");
    await port.wait(() => port.evaluate(`(() => {
      const sessions = [...document.querySelectorAll('[data-session-selected]')];
      const selected = document.querySelector('[data-session-selected="true"]');
      return sessions.length === 1 && selected instanceof HTMLElement
        && selected.dataset.sessionContinuation === 'RECOVERY'
        && (selected.dataset.sessionForkedFrom ?? '').length > 0
        && selected.dataset.sessionPhase === 'partial'
        && selected.dataset.sessionThreadState === 'needs-you'
        && document.querySelector('[data-context-status="running"]') === null;
    })()`), "refused Windows recovery retains its prepared Session without an active Run", 20_000);
    port.trace("windows-recovery-sandbox-refused");
    port.quit();
  }

  async function recoverActiveRenderer(generation: number, crash: () => void): Promise<void> {
    if (generation === 1) {
      await selectFullAccess();
      await port.enterPrompt(nativeWindows
        ? "Prove active Electron Renderer recovery with one bounded workspace inventory."
        : "Prove active Electron Renderer recovery with one bounded command.", "active task submission");
      await port.click(/^(Send|发送)$/u, "active task submission");
      port.trace("active-task-sent");
      await port.waitText("Streaming checkpoint before renderer recovery.");
      port.trace("active-stream-visible");
      port.trace("active-stream-crash-injected");
      crash();
      return;
    }
    if (generation === 2) {
      await port.waitText("Streaming checkpoint before renderer recovery.");
      port.trace("active-streaming-recovered");
      if (nativeWindows) {
        // Native Windows cannot provide the approval-gated command sandbox.
        // The explicitly selected fixture policy exercises a read-only tool.
        await port.waitText("Active Run recovered through streaming and read-only tool execution.", 20_000);
        await port.wait(() => port.evaluate(
          `document.querySelector('[data-approval-dock]') === null`,
        ), "read-only Windows tool settlement");
        port.trace("active-read-tool-recovered");
        port.trace("active-run-complete");
        port.quit();
        return;
      }
      await port.wait(() => port.evaluate(
        `document.querySelector('[data-approval-dock]') !== null`,
      ), "approval after streaming recovery");
      port.trace("active-approval-visible");
      port.trace("active-approval-crash-injected");
      crash();
      return;
    }
    if (generation === 3) {
      await port.wait(() => port.evaluate(
        `document.querySelector('[data-approval-dock]') !== null`,
      ), "approval recovery");
      port.trace("active-approval-recovered");
      await port.wait(() => port.evaluate(`(() => {
        const dock = document.querySelector('[data-approval-dock]');
        const allow = dock === null ? undefined : [...dock.querySelectorAll('button')]
          .find((button) => /^(Allow once|仅允许本次)$/u.test(button.textContent?.trim() ?? ''));
        if (!(allow instanceof HTMLButtonElement) || allow.disabled) return false;
        allow.click();
        return true;
      })()`), "approval decision");
      port.trace("active-approval-allowed");
      await port.wait(() => port.evaluate(
        `document.querySelector('[data-approval-dock]') === null`,
      ), "approval settlement");
      port.trace("active-tool-crash-injected");
      crash();
      return;
    }
    if (generation === 4) {
      await port.waitText("Active Run recovered through streaming, approval, and tool execution.", 20_000);
      port.trace("active-tool-recovered");
      port.trace("active-run-complete");
      port.quit();
      return;
    }
    throw new Error(`unexpected active Renderer generation ${String(generation)}`);
  }

  return { nativeWindows, selectFullAccess, verifyDefaultRefusal, verifyRecoveryRefusal, recoverActiveRenderer };
}
