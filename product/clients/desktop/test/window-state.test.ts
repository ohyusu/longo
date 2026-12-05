import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, test, type TestContext } from "node:test";
import {
  defaultDesktopWindowBounds,
  readDesktopWindowState,
  writeDesktopWindowState,
} from "../main/window-state.js";

function temporaryDirectory(t: TestContext): string {
  const root = mkdtempSync(join(tmpdir(), "longo-window-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  return root;
}

const display = Object.freeze({ x: 0, y: 0, width: 1512, height: 982 });

describe("Desktop window state", () => {
  test("round-trips bounded presentation state", (t) => {
    const file = join(temporaryDirectory(t), "state.json");
    const state = { x: 120, y: 90, width: 1280, height: 800, maximized: true };
    writeDesktopWindowState(file, state);
    assert.deepEqual(readDesktopWindowState(file, [display]), state);
    assert.equal(JSON.parse(readFileSync(file, "utf8")).version, 1);
    if (process.platform !== "win32") assert.equal(statSync(file).mode & 0o777, 0o600);
  });

  test("drops off-screen, malformed, oversized, and symlinked state", (t) => {
    const directory = temporaryDirectory(t);
    const file = join(directory, "state.json");
    writeFileSync(file, JSON.stringify({
      version: 1, x: 5000, y: 5000, width: 1280, height: 800, maximized: false,
    }));
    assert.equal(readDesktopWindowState(file, [display]), undefined);
    writeFileSync(file, "x".repeat(5_000));
    assert.equal(readDesktopWindowState(file, [display]), undefined);
    const target = join(directory, "target.json");
    writeFileSync(target, JSON.stringify({
      version: 1, x: 20, y: 20, width: 1200, height: 760, maximized: false,
    }));
    const link = join(directory, "link.json");
    symlinkSync(target, link);
    assert.equal(readDesktopWindowState(link, [display]), undefined);
  });

  test("requires a useful visible edge instead of a single stray pixel", (t) => {
    const file = join(temporaryDirectory(t), "state.json");
    writeDesktopWindowState(file, { x: 1450, y: 900, width: 1200, height: 760, maximized: false });
    assert.equal(readDesktopWindowState(file, [display]), undefined);
  });

  test("fits a valid saved window wholly inside the best current work area", (t) => {
    const file = join(temporaryDirectory(t), "state.json");
    writeDesktopWindowState(file, { x: 0, y: 0, width: 1440, height: 920, maximized: false });
    assert.deepEqual(readDesktopWindowState(file, [{ x: 0, y: 0, width: 1366, height: 728 }]), {
      x: 0,
      y: 0,
      width: 1366,
      height: 728,
      maximized: false,
    });

    writeDesktopWindowState(file, { x: 1100, y: 100, width: 1200, height: 760, maximized: true });
    assert.deepEqual(readDesktopWindowState(file, [display]), {
      x: 312,
      y: 100,
      width: 1200,
      height: 760,
      maximized: true,
    });
  });

  test("chooses the display with the largest useful overlap", (t) => {
    const file = join(temporaryDirectory(t), "state.json");
    writeDesktopWindowState(file, { x: 700, y: 80, width: 1200, height: 760, maximized: false });
    assert.deepEqual(readDesktopWindowState(file, [
      { x: 0, y: 0, width: 1024, height: 768 },
      { x: 1024, y: 0, width: 1280, height: 800 },
    ]), {
      x: 1024,
      y: 40,
      width: 1200,
      height: 760,
      maximized: false,
    });
  });

  test("centers a bounded default window inside the active work area", () => {
    assert.deepEqual(defaultDesktopWindowBounds({ x: 0, y: 0, width: 1366, height: 728 }), {
      x: 16,
      y: 16,
      width: 1334,
      height: 696,
    });
    assert.deepEqual(defaultDesktopWindowBounds({ x: -1920, y: 25, width: 1920, height: 1040 }), {
      x: -1680,
      y: 85,
      width: 1440,
      height: 920,
    });
  });
});
