import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { runInNewContext } from "node:vm";
import { createTaskRecoverySmoke } from "../main/smoke-task-recovery.js";
import { PACKAGED_SMOKE_CREDENTIAL, WINDOWS_REFUSAL_MODE } from "../main/smoke-native-windows.js";

const root = "C:\\Temp\\longo-desktop-smoke.A1b2C3";
const environment = {
  LONGO_DESKTOP_SMOKE: "active-run-crash",
  LONGO_WORKSPACE: root + "\\workspace",
  LONGO_SESSION_DIRECTORY: root + "\\state\\sessions",
  LONGO_PRODUCT_STATE_FILE: root + "\\state\\ui.json",
  LONGO_BASE_URL: "http://127.0.0.1:54321/v1/",
  DEEPSEEK_API_KEY: PACKAGED_SMOKE_CREDENTIAL,
};

function fixture(platform: string, env = environment, packaged = true) {
  const events: string[] = [];
  const driver = createTaskRecoverySmoke({
    platform, packaged, environment: env,
    evaluate: async () => true,
    wait: async (probe, label) => { assert.equal(await probe(), true); events.push("wait:" + label); },
    click: async (_label, action) => { events.push("click:" + action); },
    enterPrompt: async (_text, action) => { events.push("prompt:" + action); },
    waitCopy: async (_copy, label) => { events.push("copy:" + label); },
    waitText: async (text) => { events.push("text:" + text); },
    trace: (phase) => { events.push(phase); },
    quit: () => { events.push("quit"); },
  });
  return { driver, events, crash: () => { events.push("crash"); } };
}

describe("Desktop task recovery smoke driver", () => {
  test("Windows default refusal verifies draft and Session boundary before reporting success", async () => {
    const { driver, events } = fixture("win32", { ...environment, LONGO_DESKTOP_SMOKE: WINDOWS_REFUSAL_MODE });
    await driver.verifyDefaultRefusal(1);
    assert.deepEqual(events, [
      "wait:native Windows default approval policy",
      "prompt:native Windows default task submission",
      "click:native Windows default task submission",
      "copy:native Windows sandbox refusal",
      "wait:refused task retains draft without creating a Session",
      "windows-default-sandbox-refused", "quit",
    ]);
  });

  test("Windows fixture selection fails before any UI action outside its guarded scope", async () => {
    const { driver, events, crash } = fixture("win32", { ...environment, DEEPSEEK_API_KEY: "real-key" });
    await assert.rejects(driver.recoverActiveRenderer(1, crash), /disposable workspace/u);
    assert.deepEqual(events, []);
    await assert.rejects(driver.verifyDefaultRefusal(2), /Unexpected native Windows/u);
  });

  test("Windows recovers streaming without inventing command approval receipts", async () => {
    const { driver, events, crash } = fixture("win32");
    await driver.recoverActiveRenderer(1, crash);
    await driver.recoverActiveRenderer(2, crash);
    assert.deepEqual(events.filter((event) => !/^(wait|click|prompt|text):/u.test(event)), [
      "windows-explicit-full-access", "active-task-sent", "active-stream-visible",
      "active-stream-crash-injected", "crash", "active-streaming-recovered",
      "active-read-tool-recovered", "active-run-complete", "quit",
    ]);
  });

  for (const platform of ["darwin", "linux"]) {
    test(platform + " retains all original approval and command recovery phases", async () => {
      const { driver, events, crash } = fixture(platform);
      for (let generation = 1; generation <= 4; generation++) await driver.recoverActiveRenderer(generation, crash);
      assert.deepEqual(events.filter((event) => !/^(wait|click|prompt|text):/u.test(event)), [
        "active-task-sent", "active-stream-visible", "active-stream-crash-injected", "crash",
        "active-streaming-recovered", "active-approval-visible", "active-approval-crash-injected", "crash",
        "active-approval-recovered", "active-approval-allowed", "active-tool-crash-injected", "crash",
        "active-tool-recovered", "active-run-complete", "quit",
      ]);
    });
  }

  test("unpackaged Windows does not select Full access for the fixture", async () => {
    const { driver, events } = fixture("win32", environment, false);
    await driver.selectFullAccess();
    assert.deepEqual(events, []);
  });
});

const refusalCopy = {
  en: "This task needs a command sandbox that native Windows cannot provide. Use Plan mode to read the project, or run coding tasks on macOS or Linux with a supported sandbox.",
  zh: "此任务需要 Windows 原生版本尚未提供的命令沙箱。可切换为规划模式阅读项目，或在支持沙箱的 macOS、Linux 上执行编码任务。",
};

function smokeUi(language: "en" | "zh" = "en") {
  const calls: string[] = [];
  const phases: string[] = [];
  const state = {
    menuOpen: false, sessionCount: 0, retainDraft: true, approvalVisible: false,
    copy: refusalCopy[language], text: "Streaming checkpoint before renderer recovery.", quits: 0, evaluations: 0,
    runningContext: false,
  };
  class Element {
    innerText = "";
    textContent = "";
    attributes: Record<string, string> = {};
    dataset: Record<string, string> = {};
    getAttribute(name: string) { return this.attributes[name] ?? null; }
    click() {}
  }
  const permission = new Element();
  permission.attributes["aria-label"] = language === "en" ? "Choose task permissions" : "选择任务权限";
  permission.innerText = language === "en" ? "Request approval" : "请求批准";
  const option = new Element();
  option.textContent = language === "en" ? "Full access" : "完全访问权限";
  option.click = () => {
    calls.push("select-full-access");
    permission.innerText = option.textContent;
  };
  const editor = new Element();
  const recoveryLeaf = new Element();
  recoveryLeaf.dataset = { sessionSelected: "true", sessionContinuation: "RECOVERY", sessionForkedFrom: "interrupted-root",
    sessionPhase: "partial", sessionThreadState: "needs-you" };
  const window = {
    webContents: {
      async executeJavaScript(script: string): Promise<unknown> {
        state.evaluations += 1;
        return runInNewContext(script, {
          HTMLElement: Element,
          document: {
            querySelectorAll: (selector: string) => {
              if (selector === '[role="combobox"]') return [permission];
              if (selector === '[role="option"]') return state.menuOpen ? [option] : [];
              if (selector === "[data-session-selected]") return Array.from({ length: state.sessionCount }, () => recoveryLeaf);
              throw new Error("Unexpected selector: " + selector);
            },
            querySelector: (selector: string) => {
              if (selector === '[data-composer-input="true"]') return editor;
              if (selector === "[data-approval-dock]") return state.approvalVisible ? new Element() : null;
              if (selector === '[data-session-selected="true"]') return state.sessionCount > 0
                && recoveryLeaf.dataset.sessionSelected === "true" ? recoveryLeaf : null;
              if (selector === '[data-context-status="running"]') return state.runningContext ? new Element() : null;
              throw new Error("Unexpected selector: " + selector);
            },
          },
        });
      },
    },
  };
  const port: Parameters<typeof createTaskRecoverySmoke>[0] = {
    platform: "win32", packaged: true,
    environment: { ...environment, LONGO_DESKTOP_SMOKE: WINDOWS_REFUSAL_MODE },
    evaluate: (script) => window.webContents.executeJavaScript(script),
    async enterPrompt(text) { calls.push("enter-prompt"); editor.innerText = text; },
    async click(label) {
      if (label.test(permission.attributes["aria-label"] ?? "")) {
        calls.push("open-permissions");
        state.menuOpen = true;
      } else {
        assert.match(language === "en" ? "Send" : "发送", label);
        calls.push("send");
        if (!state.retainDraft) editor.innerText = "";
      }
    },
    async wait(probe, label) { assert.equal(await probe(), true, label); },
    async waitCopy(copy) { assert.match(state.copy, copy); calls.push("refusal-visible"); },
    async waitText(text, timeoutMs) {
      assert.ok(state.text.split("\n").includes(text), text);
      if (timeoutMs !== undefined) assert.equal(timeoutMs, 20_000);
    },
    trace: (phase) => { phases.push(phase); },
    quit: () => { state.quits += 1; },
  };
  return { port, state, permission, option, editor, recoveryLeaf, calls, phases, crash: () => { calls.push("crash"); } };
}

const settleImmediate = () => new Promise<void>((resolve) => setImmediate(resolve));

function hostRecoveryUi(language: "en" | "zh" = "en") {
  const view = smokeUi(language);
  view.state.sessionCount = 1;
  return { ...view, port: { ...view.port,
    environment: { ...view.port.environment, LONGO_DESKTOP_SMOKE: "active-host-crash" } } };
}

describe("Desktop task recovery Renderer conditions", () => {
  test("ordinary platforms and source Windows retain the command submission without a permission change", async () => {
    for (const target of [{ platform: "darwin", packaged: true }, { platform: "win32", packaged: false }]) {
      const view = smokeUi();
      const smoke = createTaskRecoverySmoke({ ...view.port, ...target });
      await smoke.selectFullAccess();
      assert.deepEqual(view.calls, []);
      assert.equal(view.state.evaluations, 0);
      await smoke.recoverActiveRenderer(1, view.crash);
      assert.equal(view.editor.innerText, "Prove active Electron Renderer recovery with one bounded command.");
      assert.equal(view.permission.innerText, "Request approval");
      assert.deepEqual(view.calls, ["enter-prompt", "send", "crash"]);
      assert.deepEqual(view.phases, ["active-task-sent", "active-stream-visible", "active-stream-crash-injected"]);
    }
  });

  test("invalid fixtures and refusal generations fail before evaluating the Renderer", async () => {
    const view = smokeUi();
    const smoke = createTaskRecoverySmoke({
      ...view.port, environment: { ...environment, DEEPSEEK_API_KEY: "real-key-must-not-be-used" },
    });
    await assert.rejects(smoke.selectFullAccess(), /disposable workspace/u);
    await assert.rejects(smoke.verifyDefaultRefusal(1), /disposable workspace/u);
    await assert.rejects(createTaskRecoverySmoke(view.port).verifyDefaultRefusal(2), /Unexpected/u);
    assert.deepEqual(view.calls, []);
    assert.deepEqual(view.phases, []);
    assert.equal(view.state.evaluations, 0);
    assert.equal(view.state.quits, 0);
  });

  test("Full access requires an enabled real DOM option and its acknowledgement in both locales", async () => {
    for (const language of ["en", "zh"] as const) {
      const view = smokeUi(language);
      const smoke = createTaskRecoverySmoke(view.port);
      await smoke.recoverActiveRenderer(1, view.crash);
      assert.equal(view.permission.innerText, view.option.textContent);
      assert.equal(view.editor.innerText, "Prove active Electron Renderer recovery with one bounded workspace inventory.");
      assert.deepEqual(view.calls, ["open-permissions", "select-full-access", "enter-prompt", "send", "crash"]);
      assert.equal(view.phases[0], "windows-explicit-full-access");
      await smoke.selectFullAccess();
      assert.equal(view.calls.filter((call) => call === "select-full-access").length, 1);
    }
    const disabled = smokeUi();
    disabled.option.attributes["aria-disabled"] = "true";
    await assert.rejects(createTaskRecoverySmoke(disabled.port).selectFullAccess(), /Full access option/u);
    assert.equal(disabled.permission.innerText, "Request approval");
    assert.deepEqual(disabled.phases, []);
  });

  test("default refusal requires full localized Plan guidance and retained draft without selecting Full access", async () => {
    for (const language of ["en", "zh"] as const) {
      const view = smokeUi(language);
      await createTaskRecoverySmoke(view.port).verifyDefaultRefusal(1);
      await settleImmediate();
      assert.equal(view.editor.innerText, "Verify unsupported native Windows sandbox admission.");
      assert.deepEqual(view.calls, ["enter-prompt", "send", "refusal-visible"]);
      assert.deepEqual(view.phases, ["windows-default-sandbox-refused"]);
      assert.equal(view.state.quits, 1);
      assert.equal(view.permission.innerText, language === "en" ? "Request approval" : "请求批准");
    }
  });

  test("old or incomplete guidance, lost drafts and created Sessions cannot produce refusal success", async () => {
    for (const override of [
      { copy: "This task requires a local command sandbox. The native Windows host does not provide one." },
      { copy: "此任务需要本地命令沙箱，Windows 原生版本暂不支持。" },
      { copy: "This task needs a command sandbox that native Windows cannot provide." },
      { copy: "此任务需要 Windows 原生版本尚未提供的命令沙箱。" },
      { retainDraft: false }, { sessionCount: 1 },
    ]) {
      const view = smokeUi();
      Object.assign(view.state, override);
      await assert.rejects(createTaskRecoverySmoke(view.port).verifyDefaultRefusal(1));
      await settleImmediate();
      assert.deepEqual(view.phases, []);
      assert.equal(view.state.quits, 0);
    }
  });

  test("Windows read-tool completion requires an absent approval dock before reporting success", async () => {
    const text = "Streaming checkpoint before renderer recovery.\nActive Run recovered through streaming and read-only tool execution.";
    const blocked = smokeUi();
    blocked.state.text = text;
    blocked.state.approvalVisible = true;
    await assert.rejects(
      createTaskRecoverySmoke(blocked.port).recoverActiveRenderer(2, blocked.crash),
      /read-only Windows tool settlement/u,
    );
    assert.deepEqual(blocked.phases, ["active-streaming-recovered"]);
    assert.equal(blocked.state.quits, 0);
    const settled = smokeUi();
    settled.state.text = text;
    await createTaskRecoverySmoke(settled.port).recoverActiveRenderer(2, settled.crash);
    await settleImmediate();
    assert.deepEqual(settled.phases, ["active-streaming-recovered", "active-read-tool-recovered", "active-run-complete"]);
    assert.equal(settled.state.quits, 1);
    assert.deepEqual(settled.calls, []);
  });

  test("Windows Host recovery refusal retains the published leaf and qualifies no active Run in both locales", async () => {
    for (const language of ["en", "zh"] as const) {
      const view = hostRecoveryUi(language);
      const before = { ...view.recoveryLeaf.dataset };
      await createTaskRecoverySmoke(view.port).verifyRecoveryRefusal();
      assert.deepEqual(view.phases, ["windows-recovery-sandbox-refused"]);
      assert.deepEqual(view.recoveryLeaf.dataset, before);
      assert.equal(view.state.sessionCount, 1);
      assert.equal(view.state.quits, 1);
      assert.deepEqual(view.calls, ["refusal-visible"]);
    }
  });

  test("Windows Host recovery cannot quit before the refusal copy is observed", async () => {
    const view = hostRecoveryUi();
    let reveal!: () => void;
    const proof = new Promise<void>((resolve) => { reveal = resolve; });
    const pending = createTaskRecoverySmoke({ ...view.port, waitCopy: async (...args) => {
      await proof;
      await view.port.waitCopy(...args);
    } }).verifyRecoveryRefusal();
    await settleImmediate();
    assert.deepEqual(view.phases, []);
    assert.equal(view.state.quits, 0);
    reveal();
    await pending;
    assert.deepEqual(view.phases, ["windows-recovery-sandbox-refused"]);
    assert.equal(view.state.quits, 1);
  });

  test("a Windows refusal cannot qualify a missing, consumed or active recovery leaf", async () => {
    const mutations: Array<(view: ReturnType<typeof hostRecoveryUi>) => void> = [
      (view) => { view.state.sessionCount = 0; }, (view) => { view.state.sessionCount = 2; },
      (view) => { view.state.runningContext = true; }, (view) => { view.state.copy = "Recovery continuation is active."; },
      ...["running", "cancelling", "waiting-for-approval", "waiting-for-question"].map((phase) =>
        (view: ReturnType<typeof hostRecoveryUi>) => { view.recoveryLeaf.dataset.sessionPhase = phase; }),
      (view) => { view.recoveryLeaf.dataset.sessionContinuation = "NORMAL"; },
      (view) => { view.recoveryLeaf.dataset.sessionForkedFrom = ""; },
      (view) => { view.recoveryLeaf.dataset.sessionSelected = "false"; },
      (view) => { view.recoveryLeaf.dataset.sessionThreadState = "running"; },
    ];
    for (const mutate of mutations) {
      const view = hostRecoveryUi();
      mutate(view);
      await assert.rejects(createTaskRecoverySmoke(view.port).verifyRecoveryRefusal());
      assert.deepEqual(view.phases, []);
      assert.equal(view.state.quits, 0);
    }
  });

  test("Host recovery refusal is limited to the guarded packaged Windows fixture", async () => {
    const view = hostRecoveryUi();
    for (const override of [
      { platform: "darwin" }, { platform: "linux" }, { packaged: false },
      { environment: { ...view.port.environment, LONGO_DESKTOP_SMOKE: WINDOWS_REFUSAL_MODE } },
      { environment: { ...view.port.environment, DEEPSEEK_API_KEY: "real-key" } },
    ]) {
      await assert.rejects(createTaskRecoverySmoke({ ...view.port, ...override }).verifyRecoveryRefusal());
    }
    assert.deepEqual(view.calls, []);
    assert.deepEqual(view.phases, []);
    assert.equal(view.state.quits, 0);
    assert.equal(view.state.evaluations, 0);
  });
});
