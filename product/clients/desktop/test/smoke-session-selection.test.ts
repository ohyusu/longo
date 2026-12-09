import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { runInNewContext } from "node:vm";
import { smokeProjectTaskRestorationExpression, smokeSessionSelectionExpression } from "../main/smoke-session-selection.js";

test("foreground timing requires native and Renderer focus before starting the measurement", () => {
  const source = readFileSync(new URL("../main/smoke-renderer-performance.ts", import.meta.url), "utf8");
  const start = source.indexOf("async function measureSmokeSessionSelection(");
  const measurement = source.indexOf("smokeSessionSelectionExpression(targetSessionId, action)", start);
  const precondition = source.slice(start, measurement);
  assert.match(precondition, /window\.webContents\.focus\(\)/u);
  assert.match(precondition, /window\.isFocused\(\)/u);
  assert.match(precondition, /document\.visibilityState === 'visible' && document\.hasFocus\(\)/u);
  assert.doesNotMatch(precondition, /setBackgroundThrottling|setAlwaysOnTop/u);
});

function renderer() {
  let now = 0;
  let id = 0;
  const timers = new Map<number, { callback: () => void; delay: number }>();
  const frames = new Map<number, () => void>();
  class Element {}
  class Button extends Element {
    disabled = false;
    click() { row.dataset.sessionSelected = "true"; }
  }
  const button = new Button();
  const row = Object.assign(new Element(), {
    dataset: { sessionId: "task-1", sessionSelected: "false", sessionSwitching: "false" },
    querySelector: () => button,
  });
  const pending: Promise<number> = runInNewContext(smokeSessionSelectionExpression("task-1", "select task"), {
    HTMLElement: Element,
    HTMLButtonElement: Button,
    document: { querySelectorAll: () => [row], visibilityState: "hidden", hasFocus: () => true },
    performance: { now: () => now },
    window: {
      setTimeout: (callback: () => void, delay: number) => { timers.set(++id, { callback, delay }); return id; },
      clearTimeout: (key: number) => timers.delete(key),
    },
    requestAnimationFrame: (callback: () => void) => { frames.set(++id, callback); return id; },
    cancelAnimationFrame: (key: number) => frames.delete(key),
  });
  return {
    pending, row, timers, frames,
    frame() {
      const entry = frames.entries().next().value;
      assert.ok(entry);
      frames.delete(entry[0]);
      now += 8;
      entry[1]();
    },
    timer(delay: number) {
      const entry = [...timers.entries()].find(([, timer]) => timer.delay === delay);
      assert.ok(entry);
      timers.delete(entry[0]);
      now += delay;
      entry[1].callback();
    },
  };
}

test("a selected hidden row without a frame fails rather than fabricating a 15-second paint", async () => {
  const view = renderer();
  assert.equal(view.row.dataset.sessionSelected, "true");
  const failure = assert.rejects(view.pending, /did not paint.*"selected":true,"visibility":"hidden"/u);
  view.timer(15000);
  await failure;
  assert.equal(view.frames.size, 0);
  assert.equal(view.timers.size, 0);
});

test("selection timing resolves only after a frame and its following task", async () => {
  const view = renderer();
  view.frame();
  view.timer(0);
  assert.equal(await view.pending, 8);
  assert.equal(view.frames.size, 0);
  assert.equal(view.timers.size, 0);
});

test("a changed selection after rAF must wait for the next matching frame", async () => {
  const view = renderer();
  view.frame();
  view.row.dataset.sessionSwitching = "true";
  view.timer(0);
  assert.equal(view.frames.size, 1);
  view.row.dataset.sessionSwitching = "false";
  view.frame();
  view.timer(0);
  assert.equal(await view.pending, 16);
});

function restoredProjectView() {
  const answer = "Cross-project task resume is verified.";
  class Shadow {
    textContent = answer;
    querySelectorAll() { return []; }
  }
  const markdown = new Shadow();
  class Element {
    innerText = "";
    dataset = { sessionId: "task-1", sessionSwitching: "false" };
    querySelectorAll(selector: string) {
      return selector === "*" ? [{ shadowRoot: markdown }] : [];
    }
  }
  const row = new Element();
  const rows: Element[] = [];
  const timeline = new Element();
  const body = Object.assign(new Element(), { innerText: answer });
  const location = { href: "http://localhost/?session=task-1" };
  const expression = smokeProjectTaskRestorationExpression("task-1", answer);
  const sample = () => runInNewContext(expression, {
    URL, location, HTMLElement: Element, ShadowRoot: Shadow,
    document: {
      body,
      querySelector: (selector: string) => selector === '[role="log"][data-timeline-scroll]' ? timeline : null,
      querySelectorAll: (selector: string) => selector === '[data-session-selected="true"]' ? rows : [],
    },
  });
  return { rows, row, location, markdown, sample };
}

test("restoration waits for the deferred rail even when the target answer is already rendered", () => {
  const view = restoredProjectView();
  assert.equal(view.sample(), "selected row missing");
  view.rows.push(view.row);
  assert.equal(view.sample(), "restored");
});

test("restoration requires the exact route and exactly one settled selected task", () => {
  const view = restoredProjectView();
  view.rows.push(view.row);
  view.location.href = "http://localhost/";
  assert.equal(view.sample(), "route missing");
  view.location.href = "http://localhost/?session=task-2";
  assert.equal(view.sample(), "different route");
  view.location.href = "http://localhost/?session=task-1";
  view.row.dataset.sessionId = "task-2";
  assert.equal(view.sample(), "different selected row");
  view.row.dataset.sessionId = "task-1";
  view.row.dataset.sessionSwitching = "true";
  assert.equal(view.sample(), "selection unsettled");
  view.row.dataset.sessionSwitching = "false";
  view.rows.push(view.row);
  assert.equal(view.sample(), "multiple selected rows");
});

test("the matching answer must appear inside the restored timeline, including its open Markdown root", () => {
  const view = restoredProjectView();
  view.rows.push(view.row);
  assert.equal(view.sample(), "restored");
  view.markdown.textContent = "A different answer";
  assert.equal(view.sample(), "transcript answer missing");
});
