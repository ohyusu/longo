import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { desktopWindowChrome } from "../main/window-chrome.js";

describe("Desktop window chrome", () => {
  test("integrates the macOS traffic lights into the Product header", () => {
    assert.deepEqual(desktopWindowChrome("darwin", true), {
      backgroundColor: "#111318",
      titleBarStyle: "hiddenInset",
      trafficLightPosition: { x: 15, y: 18 },
    });
  });

  test("retains native system chrome on Windows and Linux", () => {
    assert.deepEqual(desktopWindowChrome("win32", true), { backgroundColor: "#111318" });
    assert.deepEqual(desktopWindowChrome("linux", true), { backgroundColor: "#111318" });
  });

  test("matches the operating-system light palette before Product preferences hydrate", () => {
    assert.deepEqual(desktopWindowChrome("darwin", false), {
      backgroundColor: "#f5f5f3",
      titleBarStyle: "hiddenInset",
      trafficLightPosition: { x: 15, y: 18 },
    });
    assert.deepEqual(desktopWindowChrome("win32", false), { backgroundColor: "#f5f5f3" });
  });
});
