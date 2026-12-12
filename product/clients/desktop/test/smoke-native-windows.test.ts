import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { PACKAGED_SMOKE_CREDENTIAL, requireNativeWindowsSmokeFixture, WINDOWS_REFUSAL_MODE } from "../main/smoke-native-windows.js";
import { hasSuccessfulToolReceipt } from "../scripts/smoke-tool-receipt.js";

const fixtureRoot = "C:\\Temp\\longo-desktop-smoke.A1b2C3";
const fixture: NodeJS.ProcessEnv = {
  LONGO_DESKTOP_SMOKE: "active-run-crash",
  LONGO_WORKSPACE: fixtureRoot + "\\workspace",
  LONGO_SESSION_DIRECTORY: fixtureRoot + "\\state\\sessions",
  LONGO_PRODUCT_STATE_FILE: fixtureRoot + "\\state\\ui.json",
  LONGO_BASE_URL: "http://127.0.0.1:54321/v1/",
  DEEPSEEK_API_KEY: PACKAGED_SMOKE_CREDENTIAL,
};

describe("native Windows packaged smoke authority", () => {
  test("permits only the disposable loopback fixture in the explicit smoke modes", () => {
    for (const mode of [WINDOWS_REFUSAL_MODE, "active-run-crash", "active-host-crash", "project-task-switch"]) {
      assert.doesNotThrow(() => requireNativeWindowsSmokeFixture("win32", { ...fixture, LONGO_DESKTOP_SMOKE: mode }));
    }
  });
  test("never selects the fixture policy for a real task, Provider, or outside state", () => {
    for (const override of [
      { LONGO_DESKTOP_SMOKE: "1" }, { DEEPSEEK_API_KEY: "other" },
      { LONGO_BASE_URL: "https://api.example.invalid/v1/" },
      { LONGO_BASE_URL: "http://127.0.0.1:0/v1/" },
      { LONGO_BASE_URL: "http://127.0.0.1:65536/v1/" },
      { LONGO_WORKSPACE: "C:\\Projects\\workspace" },
      { LONGO_SESSION_DIRECTORY: fixtureRoot + "\\..\\sessions" },
      { LONGO_PRODUCT_STATE_FILE: fixtureRoot },
      { LONGO_PRODUCT_STATE_FILE: "D:\\outside.json" },
    ]) {
      assert.throws(() => requireNativeWindowsSmokeFixture("win32", { ...fixture, ...override }), /disposable workspace/);
    }
    assert.throws(() => requireNativeWindowsSmokeFixture("darwin", fixture), /disposable workspace/);
  });
});

describe("native Windows mock Provider Tool evidence", () => {
  const fact = { toolName: "list_files", outcome: "SUCCEEDED", admission: "ACCEPTED", disposition: "CONTINUE", errorCode: "" };
  const message = (fields: Record<string, unknown> = {}) => ({
    role: "tool", tool_call_id: "list-1",
    content: "[CompileFlow tool result facts v1]\n" + JSON.stringify({ ...fact, ...fields }) + "\n[Tool-owned output follows]\n{}",
  });
  test("matches the question answer only in the exact successful result", () => {
    const question = { role: "assistant", content: "Option A or Option B" };
    const original = message({ toolName: "ask_user" });
    for (const answer of ["Option A", "Option B"]) {
      const tool = { ...original, content: original.content.slice(0, -2) + JSON.stringify({ answer }) };
      assert.equal(hasSuccessfulToolReceipt({ messages: [question, tool] }, "list-1", "ask_user", "Option A"),
        answer === "Option A");
    }
  });
  test("requires one original successful Tool receipt", () => {
    assert.equal(hasSuccessfulToolReceipt({ messages: [message()] }, "list-1", "list_files"), true);
    for (const messages of [
      [], [message(), message()], [message({ outcome: "UNKNOWN" })],
      [message({ outcome: "KNOWN_FAILURE" })], [message({ admission: "REJECTED" })],
      [message({ disposition: "STOP" })], [message({ toolName: "run_command" })],
      [{ ...message(), tool_call_id: "other" }], [{ ...message(), content: "SUCCEEDED" }],
      [{ ...message(), role: "assistant" }],
    ]) {
      assert.equal(hasSuccessfulToolReceipt({ messages }, "list-1", "list_files"), false);
    }
  });
});
