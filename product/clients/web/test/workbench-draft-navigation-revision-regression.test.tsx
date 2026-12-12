import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import type { ComponentProps } from "react";
import type { ComposerPanel } from "@/product/composer/composer-panel";
import { Workbench } from "@/product/shell/workbench";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Keep the Workbench, task navigation, draft recovery and Product State writes.
// Only unrelated presentation and the rich-text editor are replaced.
vi.mock("@/foundation/timeline/agent-timeline", () => ({ AgentTimeline: () => <div /> }));
vi.mock("@/product/composer/composer-panel", () => ({
  ComposerPanel: ({ draft, onDraftChange }: ComponentProps<typeof ComposerPanel>) => (
    <textarea
      aria-label="Task draft"
      value={draft.parts.map(part => part.type === "text" ? part.text : "").join("")}
      onChange={event => onDraftChange({
        ...draft, parts: [{ type: "text", text: event.target.value }],
      })}
    />
  ),
}));
vi.mock("@/product/review/review-panel", () => ({ ReviewPanel: () => <div /> }));
vi.mock("@/product/shell/run-usage-summary", () => ({ RunUsageSummary: () => <div /> }));

interface Gate {
  readonly promise: Promise<void>;
  readonly resolve: () => void;
}
const pending = new Set<Gate>();
function gate(): Gate {
  let resolve!: () => void;
  const promise = new Promise<void>(accept => { resolve = accept; });
  const result = { promise, resolve() { pending.delete(result); resolve(); } };
  pending.add(result);
  return result;
}

beforeEach(() => {
  window.history.replaceState(null, "", "/?fixture=changes-ready");
  window.sessionStorage.clear();
  vi.stubGlobal("matchMedia", vi.fn(() => ({
    matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn(),
  })));
  vi.stubGlobal("ResizeObserver", class {
    observe() {}
    unobserve() {}
    disconnect() {}
  });
});
afterEach(async () => {
  cleanup();
  await act(async () => { for (const operation of [...pending]) operation.resolve(); });
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState(null, "", "/");
});

function taskButton(sessionId: string): HTMLButtonElement {
  const row = [...document.querySelectorAll<HTMLElement>("[data-session-id]")]
    .find(candidate => candidate.dataset.sessionId === sessionId);
  expect(row).toBeDefined();
  const button = row!.querySelector<HTMLButtonElement>("button");
  expect(button).not.toBeNull();
  return button!;
}

test("retains an edit made after navigation saves the draft while the next task is opening", async () => {
  const runtime = await createAppRuntime({ host: "browser" });
  const source = runtime.projection.getSnapshot().selectedSessionId;
  const target = runtime.projection.getSnapshot().sessions.find(session => session.id !== source)!.id;
  const opening = gate();
  const started = gate();
  const selectSession = vi.fn(async (sessionId: string) => {
    if (sessionId === target) {
      started.resolve();
      await opening.promise;
    }
    return runtime.actions.selectSession(sessionId);
  });
  const saveProductState = vi.fn(runtime.actions.saveProductState);
  const actions = { ...runtime.actions, selectSession, saveProductState };
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
  </ProjectionProvider>);
  await waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true"));
  await waitFor(() => expect(taskButton(target)).toBeDefined());
  vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });

  fireEvent.change(screen.getByRole("textbox", { name: "Task draft" }), { target: { value: "first edit" } });
  await act(async () => {
    fireEvent.click(taskButton(target));
    await started.promise;
  });
  // The navigation boundary has committed the first draft, but the original
  // task remains editable until its replacement's history arrives.
  expect(saveProductState).toHaveBeenCalledOnce();
  expect(runtime.projection.getSnapshot().selectedSessionId).toBe(source);
  expect((await runtime.actions.loadProductState(source)).draft.parts)
    .toEqual([{ type: "text", text: "first edit" }]);
  fireEvent.change(screen.getByRole("textbox", { name: "Task draft" }), { target: { value: "later edit" } });
  await act(async () => {
    opening.resolve();
    await selectSession.mock.results[0]!.value;
  });
  expect(runtime.projection.getSnapshot().selectedSessionId).toBe(target);

  // No 350 ms debounce has elapsed: returning must recover the edit from the
  // correct durable revision, rather than discard it as an outdated draft.
  await act(async () => {
    fireEvent.click(taskButton(source));
  });
  expect(runtime.projection.getSnapshot().selectedSessionId).toBe(source);
  expect((screen.getByRole("textbox", { name: "Task draft" }) as HTMLTextAreaElement).value)
    .toBe("later edit");
});
test("an acknowledged autosave must leave a later edit recoverable on remount", async () => {
  const runtime = await createAppRuntime({ host: "browser" });
  const source = runtime.projection.getSnapshot().selectedSessionId;
  const firstSave = gate();
  const saveProductState = vi.fn(async (...args: Parameters<typeof runtime.actions.saveProductState>) => {
    await firstSave.promise;
    return await runtime.actions.saveProductState(...args);
  });
  const actions = { ...runtime.actions, saveProductState };
  const mountWorkbench = () => render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
  </ProjectionProvider>);
  const isReady = () => waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true"));
  const input = () => screen.getByRole("textbox", {name: "Task draft"}) as HTMLTextAreaElement;
  const original = mountWorkbench();
  await isReady();
  vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
  fireEvent.change(input(), { target: {value: "first edit"} });
  await act(async () => { await vi.advanceTimersByTimeAsync(351); });
  expect(saveProductState).toHaveBeenCalledTimes(1);
  fireEvent.change(input(), { target: {value: "later edit"} });
  await act(async () => {
    firstSave.resolve();
    await saveProductState.mock.results[0]!.value;
  });
  expect(input().value).toBe("later edit");
  expect((await runtime.actions.loadProductState(source)).draft.parts).toEqual([{type: "text", text: "first edit"}]);
  original.unmount();
  vi.useRealTimers();
  mountWorkbench();
  await isReady();
  expect(input().value).toBe("later edit");
});
