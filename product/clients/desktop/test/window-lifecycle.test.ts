import assert from "node:assert/strict";
import test from "node:test";
import {
  desktopWindowCloseAction,
  desktopWindowReadyAction,
  shouldQuitAfterAllWindowsClosed,
} from "../main/window-lifecycle.js";

test("shows the real product window for users and visual daily acceptance", () => {
  assert.equal(desktopWindowReadyAction(false, ""), "show");
  assert.equal(desktopWindowReadyAction(true, "daily-workflow"), "show");
});

test("keeps lifecycle and crash smokes headless", () => {
  assert.equal(desktopWindowReadyAction(true, "renderer-crash"), "keep-hidden");
  assert.equal(desktopWindowReadyAction(true, "host-restart"), "keep-hidden");
  assert.equal(desktopWindowReadyAction(true, "window-geometry"), "keep-hidden");
  assert.equal(desktopWindowReadyAction(true, "1"), "keep-hidden");
});

test("keeps the macOS product connection alive when the user closes its window", () => {
  assert.equal(desktopWindowCloseAction("darwin", false), "hide");
  assert.equal(shouldQuitAfterAllWindowsClosed("darwin"), false);
});

test("never prevents an explicit macOS quit", () => {
  assert.equal(desktopWindowCloseAction("darwin", true), "close");
});

test("uses the native close-and-quit lifecycle on Windows and Linux", () => {
  assert.equal(desktopWindowCloseAction("win32", false), "close");
  assert.equal(desktopWindowCloseAction("linux", false), "close");
  assert.equal(shouldQuitAfterAllWindowsClosed("win32"), true);
  assert.equal(shouldQuitAfterAllWindowsClosed("linux"), true);
});
