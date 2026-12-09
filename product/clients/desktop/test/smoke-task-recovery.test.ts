import assert from "node:assert/strict";
import { describe, test } from "node:test";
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
