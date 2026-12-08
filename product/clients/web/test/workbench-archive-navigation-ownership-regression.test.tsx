import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import type { ComponentProps } from "react";
import type { ComposerPanel } from "@/product/composer/composer-panel";
import { Workbench } from "@/product/shell/workbench";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Keep the actual Workbench, SessionRail, archived search, command registry,
// history actions and fixture projection. Only unrelated presentation is quiet.
vi.mock("@/foundation/timeline/agent-timeline", () => ({ AgentTimeline: () => <div /> }));
vi.mock("@/product/composer/composer-panel", () => ({
  ComposerPanel: ({ draft, onDraftChange }: ComponentProps<typeof ComposerPanel>) => (
    <button onClick={() => onDraftChange({
      ...draft, parts: [{ type: "text", text: draft.parts.length === 0 ? "one" : "one more" }],
    })}>Edit test draft</button>
  ),
}));
const { railRenders } = vi.hoisted(() => ({ railRenders: vi.fn() }));
vi.mock("@/product/session/session-rail", async (importOriginal) => {
  const module = await importOriginal<typeof import("@/product/session/session-rail")>();
  return { ...module, SessionRail: (props: ComponentProps<typeof module.SessionRail>) => {
    railRenders();
    return <module.SessionRail {...props} />;
  } };
});
vi.mock("@/product/review/review-panel", () => ({ ReviewPanel: () => <div /> }));
vi.mock("@/product/shell/run-usage-summary", () => ({ RunUsageSummary: () => <div /> }));

interface Gate {
  readonly promise: Promise<boolean>;
  readonly resolve: (accepted: boolean) => void;
}
const pending = new Set<Gate>();
function gate(): Gate {
  let accept!: (accepted: boolean) => void;
  const promise = new Promise<boolean>((resolve) => { accept = resolve; });
  const result: Gate = {
    promise,
    resolve(accepted) { pending.delete(result); accept(accepted); },
  };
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
  await act(async () => { for (const read of [...pending]) read.resolve(false); });
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState(null, "", "/");
});

function archiveToggle(): HTMLButtonElement {
  const button = document.querySelector<HTMLButtonElement>("[data-session-chrome] button[aria-pressed]");
  expect(button).not.toBeNull();
  return button!;
}
function row(sessionId: string): HTMLElement {
  const element = [...document.querySelectorAll<HTMLElement>("[data-session-id]")]
    .find((candidate) => candidate.dataset.sessionId === sessionId);
  expect(element).toBeDefined();
  return element!;
}
function selectRow(sessionId: string): void {
  fireEvent.click(row(sessionId).querySelector<HTMLButtonElement>("button")!);
}

async function setup(options: { readonly pendingSelection?: Gate } = {}) {
  const runtime = await createAppRuntime({ host: "browser" });
  const initial = runtime.projection.getSnapshot();
  const restored = initial.sessions.find((session) => session.id === initial.selectedSessionId)!;
  const later = initial.sessions.find((session) => session.id !== restored.id)!;
  expect(restored).toBeDefined();
  expect(later).toBeDefined();
  // Construct the fixture through its real actions; the test begins on a fresh task.
  expect(await runtime.actions.archiveSession!(restored.id, true)).toBe(true);
  runtime.actions.newSession();
  const restore = gate();
  const archiveSession = vi.fn(async (sessionId: string, archived: boolean) => {
    expect([sessionId, archived]).toEqual([restored.id, false]);
    if (!await restore.promise) return false;
    return runtime.actions.archiveSession!(sessionId, archived);
  });
  const selectSession = vi.fn(async (sessionId: string) => {
    if (options.pendingSelection !== undefined && sessionId === later.id) {
      return options.pendingSelection.promise;
    }
    return runtime.actions.selectSession(sessionId);
  });
  const newSession = vi.fn(() => runtime.actions.newSession());
  const saveProductState = vi.fn(runtime.actions.saveProductState);
  const actions = { ...runtime.actions, archiveSession, selectSession, newSession, saveProductState };
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
  </ProjectionProvider>);
  await waitFor(() => {
    expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
    expect(document.querySelector("[data-session-chrome] button[aria-pressed]")).not.toBeNull();
  });
  expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");

  async function beginRestore(entry: "row" | "search" = "row") {
    expect(archiveToggle().getAttribute("aria-pressed")).toBe("false");
    fireEvent.click(archiveToggle());
    if (entry === "search") {
      fireEvent.click(document.querySelector<HTMLButtonElement>(
        "[data-session-chrome] button[aria-expanded]",
      )!);
      fireEvent.change(screen.getByRole("textbox"), { target: { value: restored.title } });
      fireEvent.click(await screen.findByRole("option", {
        name: (name) => name.includes(restored.title),
      }));
    } else selectRow(restored.id);
    await waitFor(() => expect(archiveSession).toHaveBeenCalledExactlyOnceWith(restored.id, false));
  }
  async function finishRestore(accepted: boolean) {
    await act(async () => {
      restore.resolve(accepted);
      await archiveSession.mock.results[0]!.value;
    });
  }
  function newTask() {
    fireEvent.click(within(archiveToggle().closest("aside")!).getByRole("button", {
      name: /新任务|New task/iu,
    }));
  }
  return { saveProductState, runtime, restored, later, restore, archiveSession, selectSession, newSession,
    beginRestore, finishRestore, newTask };
}

test.each(["row", "search"] as const)(
  "the current archived %s restore still opens its exact task",
  async (entry) => {
    const app = await setup();
    await app.beginRestore(entry);
    expect(app.selectSession).not.toHaveBeenCalled();
    await app.finishRestore(true);
    await waitFor(() => expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe(app.restored.id));
    expect(app.selectSession).toHaveBeenCalledExactlyOnceWith(app.restored.id);
    expect(archiveToggle().getAttribute("aria-pressed")).toBe("false");
    expect(row(app.restored.id).dataset.sessionSwitching).toBe("false");
  }, 10_000,
);

test("a late restore cannot replace a later task selected through the real rail", async () => {
  const app = await setup();
  await app.beginRestore();
  fireEvent.click(archiveToggle());
  selectRow(app.later.id);
  await waitFor(() => expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe(app.later.id));
  const laterLocation = window.location.href;
  await app.finishRestore(true);
  await waitFor(() => expect(row(app.restored.id).dataset.sessionSwitching).toBe("false"));
  expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe(app.later.id);
  expect(app.selectSession.mock.calls.map(([id]) => id)).toEqual([app.later.id]);
  expect(window.location.href).toBe(laterLocation);
}, 10_000);

test("a new-task click supersedes restore even while the selected task id stays empty", async () => {
  const app = await setup();
  await app.beginRestore();
  app.newTask();
  await waitFor(() => expect(app.newSession).toHaveBeenCalledTimes(1));
  expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe("");
  const laterLocation = window.location.href;
  await app.finishRestore(true);
  expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe("");
  expect(app.selectSession).not.toHaveBeenCalled();
  expect(window.location.href).toBe(laterLocation);
  if (archiveToggle().getAttribute("aria-pressed") === "true") fireEvent.click(archiveToggle());
  expect(row(app.restored.id).dataset.sessionSwitching).toBe("false");
}, 10_000);

test("a failed restore releases the transition it took over from an older pending selection", async () => {
  const selection = gate();
  const app = await setup({ pendingSelection: selection });
  selectRow(app.later.id);
  await waitFor(() => expect(app.selectSession).toHaveBeenCalledExactlyOnceWith(app.later.id));
  expect(row(app.later.id).dataset.sessionSwitching).toBe("true");
  await app.beginRestore();
  await app.finishRestore(false);
  expect(row(app.restored.id).querySelector("button")!.getAttribute("aria-busy")).toBe("false");
  fireEvent.click(archiveToggle());
  expect(row(app.later.id).dataset.sessionSwitching).toBe("false");
  expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe("");
  await act(async () => { selection.resolve(false); await selection.promise; });
  expect(row(app.later.id).dataset.sessionSwitching).toBe("false");
  expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe("");
}, 10_000);


test("typing keeps the task directory stable and navigation saves the latest draft", async () => {
  const app = await setup();
  const rendered = railRenders.mock.calls.length;
  const edit = screen.getByRole("button", { name: "Edit test draft" });
  fireEvent.click(edit);
  fireEvent.click(edit);
  expect(railRenders.mock.calls.length).toBe(rendered);
  selectRow(app.later.id);
  await waitFor(() => expect(app.selectSession).toHaveBeenCalledWith(app.later.id));
  expect(app.saveProductState.mock.calls.some(([state]) =>
    state.sessionId === "" && state.draft.parts.some((part) =>
      part.type === "text" && part.text === "one more"))).toBe(true);
});

test("a history entry for an unavailable task keeps the address on the visible task", async () => {
  const app = await setup();
  window.history.replaceState(null, "", "/?fixture=changes-ready&session=removed-task");
  selectRow(app.later.id);
  await waitFor(() => expect(new URL(window.location.href).searchParams.get("session")).toBe(app.later.id));
  await act(async () => {
    const popped = new Promise<void>(resolve => window.addEventListener("popstate", () => resolve(), { once: true }));
    window.history.back();
    await popped;
  });
  await waitFor(() => expect(app.selectSession).toHaveBeenCalledWith("removed-task"));
  expect(app.runtime.projection.getSnapshot().selectedSessionId).toBe(app.later.id);
  expect(new URL(window.location.href).searchParams.get("session")).toBe(app.later.id);
  expect(new URL(window.location.href).searchParams.get("fixture")).toBe("changes-ready");
});
