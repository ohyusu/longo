import assert from "node:assert/strict";
import { mkdtempSync, rmSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, test, type TestContext } from "node:test";
import {
  readNativeLocalePreference,
  writeNativeLocalePreference,
} from "../main/native-locale-state.js";

function temporaryDirectory(t: TestContext): string {
  const root = mkdtempSync(join(tmpdir(), "longo-native-locale-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  return root;
}

describe("Desktop cold-start product language", () => {
  test("remembers an explicit product language before Renderer hydration", (t) => {
    const root = temporaryDirectory(t);
    const state = join(root, "state", "native-locale.json");

    writeNativeLocalePreference(state, "zh-CN");

    assert.equal(readNativeLocalePreference(state, "en-US"), "zh-CN");
  });

  test("keeps the system-language preference dynamic across restarts", (t) => {
    const root = temporaryDirectory(t);
    const state = join(root, "native-locale.json");
    writeNativeLocalePreference(state, "");

    assert.equal(readNativeLocalePreference(state, "zh-Hant-TW"), "zh-CN");
    assert.equal(readNativeLocalePreference(state, "en-GB"), "en-US");
  });

  test("ignores malformed, future, oversized, and symlinked state", (t) => {
    const root = temporaryDirectory(t);
    const state = join(root, "native-locale.json");
    writeFileSync(state, '{"version":2,"localePreference":"zh-CN"}\n', "utf8");
    assert.equal(readNativeLocalePreference(state, "en-US"), "en-US");

    writeFileSync(state, "x".repeat(1_025), "utf8");
    assert.equal(readNativeLocalePreference(state, "zh-CN"), "zh-CN");

    const target = join(root, "target.json");
    writeFileSync(target, '{"version":1,"localePreference":"zh-CN"}\n', "utf8");
    const link = join(root, "linked.json");
    symlinkSync(target, link);
    assert.equal(readNativeLocalePreference(link, "en-US"), "en-US");
  });

  test("writes owner-private bounded state", (t) => {
    const root = temporaryDirectory(t);
    const state = join(root, "nested", "native-locale.json");
    writeNativeLocalePreference(state, "en-US");
    if (process.platform !== "win32") {
      assert.equal(statSync(state).mode & 0o777, 0o600);
    }
    assert.equal(readNativeLocalePreference(state, "zh-CN"), "en-US");
  });
});
