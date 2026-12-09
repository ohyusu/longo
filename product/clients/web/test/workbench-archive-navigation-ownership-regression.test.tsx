import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import type { ComponentProps, ReactNode } from "react";
import type { ComposerPanel } from "@/product/composer/composer-panel";
import { Workbench } from "@/product/shell/workbench";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Keep the actual Workbench, SessionRail, archived search, command registry,
// history actions and fixture projection. Only unrelated presentation is quiet.
vi.mock("@/foundation/timeline/agent-timeline", () => ({
  AgentTimeline: <T extends { kind: string; sessionVersion?: number },>({ items, renderRow }: {
    items: readonly T[]; renderRow: (row: T) => ReactNode;
  }) => {
    const committed = items.find(row => row.kind === "assistant" && row.sessionVersion !== undefined);
    return <div data-testid="committed-turn">{committed && renderRow(committed)}</div>;
  },
}));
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

test.each(["open", "select another task", "draft save fails"] as const)(
  "forking from the task menu respects navigation when %s", async (nextAction) => {
    const runtime = await createAppRuntime({ host: "browser" });
    const initial = runtime.projection.getSnapshot();
    const source = initial.sessions.find(item => item.continuation === "NORMAL" && item.phase === "completed")!;
    const other = initial.sessions.find(item => item.id !== source.id)!;
    expect(await runtime.actions.selectSession(source.id)).toBe(true);
    const receipt = gate();
    const forkSession = vi.fn(async (id: string, version?: number) => {
      await receipt.promise;
      return runtime.actions.forkSession!(id, version);
    });
    const saveProductState = vi.fn(async (...args: Parameters<typeof runtime.actions.saveProductState>) =>
      nextAction === "draft save fails" ? undefined : runtime.actions.saveProductState(...args));
    const actions = { ...runtime.actions, forkSession, saveProductState };
    render(<ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
    </ProjectionProvider>);
    await waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true"));
    await waitFor(() => expect(row(source.id)).toBeDefined());
    const menu = await within(row(source.id)).findByRole("button", { name: /任务操作|Task actions/iu });
    await userEvent.click(menu);
    await userEvent.click(await screen.findByRole("menuitem", { name: /创建任务分支|Branch task/iu }));
    expect(forkSession).toHaveBeenCalledTimes(1);
    if (nextAction === "select another task") {
      selectRow(other.id);
      await waitFor(() => expect(runtime.projection.getSnapshot().selectedSessionId).toBe(other.id));
    } else {
      fireEvent.click(screen.getByRole("button", { name: "Edit test draft" }));
    }
    await act(async () => { receipt.resolve(true); await forkSession.mock.results[0]!.value; });
    const branch = runtime.projection.getSnapshot().sessions.find(item => item.forkedFromSessionId === source.id)!;
    expect(branch).toBeDefined();
    const visible = nextAction === "open" ? branch.id : nextAction === "select another task" ? other.id : source.id;
    await waitFor(() => expect(runtime.projection.getSnapshot().selectedSessionId).toBe(visible));
    expect(new URL(window.location.href).searchParams.get("session")).toBe(visible);
    if (nextAction !== "select another task") {
      expect(saveProductState.mock.calls.some(([state]) => state.sessionId === source.id
        && state.draft.parts.some(part => part.type === "text" && part.text.startsWith("one")))).toBe(true);
    }
  }, 10_000,
);


test.each([false, true])("the committed turn uses the Host's historical fork capability (%s)", async supported => {
  const runtime = await createAppRuntime({ host: "browser" });
  const source = runtime.projection.getSnapshot().selectedSessionId;
  const forkSession = vi.fn(runtime.actions.forkSession!);
  const actions = { ...runtime.actions, forkSession, sessionHistoricalFork: supported };
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
  </ProjectionProvider>);
  const turn = await waitFor(() =>
    within(screen.getByTestId("committed-turn")).getByRole("article"));
  const name = /从这里创建任务分支|Branch task from here/iu;
  if (supported) {
    await userEvent.click(within(turn).getByRole("button", { name }));
    expect(forkSession).toHaveBeenCalledExactlyOnceWith(source, 6);
    await waitFor(() => expect(new URL(window.location.href).searchParams.get("session"))
      .toBe(runtime.projection.getSnapshot().sessions.find(item => item.forkedFromSessionId === source)?.id));
  } else {
    expect(within(turn).queryByRole("button", { name })).toBeNull();
  }
});


test.each([true, false])("archiving the selected task waits for draft persistence (%s)", async saved => {
  const runtime = await createAppRuntime({ host: "browser" });
  const source = runtime.projection.getSnapshot().selectedSessionId;
  const archiveSession = vi.fn(runtime.actions.archiveSession!);
  const calls: string[] = [];
  const saveProductState = vi.fn(async (...args: Parameters<typeof runtime.actions.saveProductState>) => {
    calls.push("save");
    return saved ? runtime.actions.saveProductState(...args) : undefined;
  });
  const actions = { ...runtime.actions, saveProductState, archiveSession: async (id: string, archived: boolean) => {
    calls.push("archive");
    return archiveSession(id, archived);
  } };
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
  </ProjectionProvider>);
  await waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true"));
  const menu = await waitFor(() => within(row(source)).getByRole("button", { name: /任务操作|Task actions/iu }));
  fireEvent.click(screen.getByRole("button", { name: "Edit test draft" }));
  await userEvent.click(menu);
  await userEvent.click(await screen.findByRole("menuitem", { name: /归档任务|Archive task/iu }));
  await waitFor(() => expect(calls.length).toBeGreaterThan(0));
  if (saved) {
    await waitFor(() => expect(runtime.projection.getSnapshot().selectedSessionId).not.toBe(source));
    expect(calls.slice(0, 2)).toEqual(["save", "archive"]);
    const retained = await runtime.actions.loadProductState(source);
    expect(retained.draft.parts).toEqual([{ type: "text", text: "one" }]);
    expect(new URL(window.location.href).searchParams.get("session")).toBe(runtime.projection.getSnapshot().selectedSessionId);
  } else {
    expect(archiveSession).not.toHaveBeenCalled();
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(source);
    expect(new URL(window.location.href).searchParams.get("session")).toBe(source);
  }
});


test.each([
  { operation: "archive", last: false }, { operation: "archive", last: true },
  { operation: "delete", last: false }, { operation: "delete", last: true },
] as const)("$operation of the visible task updates its address (last task: $last)", async ({ operation, last }) => {
  const runtime = await createAppRuntime({ host: "browser" });
  const source = runtime.projection.getSnapshot().selectedSessionId;
  if (last) runtime.projection.applyAuthoritative(current => ({
    ...current, sessions: current.sessions.filter(session => session.id === source),
  }));
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={runtime.actions} notices={runtime.notices} />
  </ProjectionProvider>);
  await waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true"));
  await userEvent.click(await waitFor(() => within(row(source)).getByRole("button", { name: /任务操作|Task actions/iu })));
  await userEvent.click(await screen.findByRole("menuitem", { name:
    operation === "archive" ? /归档任务|Archive task/iu : /删除任务|Delete task/iu,
  }));
  if (operation === "delete") {
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(within(dialog).getByRole("button", { name: /永久删除|Delete permanently/iu }));
  }
  await waitFor(() => expect(runtime.projection.getSnapshot().selectedSessionId).not.toBe(source));
  const selected = runtime.projection.getSnapshot().selectedSessionId;
  expect(new URL(window.location.href).searchParams.get("session")).toBe(selected || null);
  expect(new URL(window.location.href).searchParams.get("fixture")).toBe("changes-ready");
});

test("a late archive does not replace a later task address", async () => {
  const runtime = await createAppRuntime({ host: "browser" });
  const source = runtime.projection.getSnapshot().selectedSessionId;
  const later = runtime.projection.getSnapshot().sessions.find(session => session.id !== source)!;
  const receipt = gate();
  const archiveSession = vi.fn(async (id: string, archived: boolean) => {
    await receipt.promise;
    return runtime.actions.archiveSession!(id, archived);
  });
  const actions = { ...runtime.actions, archiveSession };
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
  </ProjectionProvider>);
  await waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true"));
  await userEvent.click(await waitFor(() => within(row(source)).getByRole("button", { name: /任务操作|Task actions/iu })));
  await userEvent.click(await screen.findByRole("menuitem", { name: /归档任务|Archive task/iu }));
  await waitFor(() => expect(archiveSession).toHaveBeenCalledOnce());
  selectRow(later.id);
  await waitFor(() => expect(runtime.projection.getSnapshot().selectedSessionId).toBe(later.id));
  const address = window.location.href;
  await act(async () => { receipt.resolve(true); await archiveSession.mock.results[0]!.value; });
  expect(window.location.href).toBe(address);
  expect(runtime.projection.getSnapshot().selectedSessionId).toBe(later.id);
});

test("a failed newer navigation keeps the accepted archive fallback address", async () => {
  const runtime = await createAppRuntime({ host: "browser" });
  const source = runtime.projection.getSnapshot().selectedSessionId;
  const later = runtime.projection.getSnapshot().sessions.find(session => session.id !== source)!;
  const receipt = gate();
  const opening = gate();
  const archiveSession = vi.fn(async (id: string, archived: boolean) => {
    await receipt.promise;
    return runtime.actions.archiveSession!(id, archived);
  });
  const selectSession = vi.fn(async () => opening.promise);
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={{ ...runtime.actions, archiveSession, selectSession }}
      notices={runtime.notices} />
  </ProjectionProvider>);
  await waitFor(() => expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true"));
  await userEvent.click(await waitFor(() => within(row(source)).getByRole("button", { name: /任务操作|Task actions/iu })));
  await userEvent.click(await screen.findByRole("menuitem", { name: /归档任务|Archive task/iu }));
  await waitFor(() => expect(archiveSession).toHaveBeenCalledOnce());
  selectRow(later.id);
  await waitFor(() => expect(selectSession).toHaveBeenCalledOnce());
  await act(async () => { receipt.resolve(true); await archiveSession.mock.results[0]!.value; });
  expect(runtime.projection.getSnapshot().selectedSessionId).toBe(later.id);
  await act(async () => { opening.resolve(false); await selectSession.mock.results[0]!.value; });
  expect(new URL(window.location.href).searchParams.get("session")).toBe(later.id);
});
