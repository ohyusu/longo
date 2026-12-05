import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { writeSessionNavigation } from "@/app/navigation/session-navigation";
import { Workbench } from "@/product/shell/workbench";
import { ProjectionProvider } from "@/projection/react/projection-context";
import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Keep the real TaskBriefBar, dialog, Workbench and browser-history listener.
vi.mock("@/foundation/timeline/agent-timeline", () => ({ AgentTimeline: () => <div /> }));
vi.mock("@/product/composer/composer-panel", () => ({ ComposerPanel: () => <div /> }));
vi.mock("@/product/shell/run-usage-summary", () => ({ RunUsageSummary: () => <div /> }));
vi.mock("@/product/review/review-panel", () => ({ ReviewPanel: () => <div /> }));

const outstanding = new Set<() => void>();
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
  await act(async () => { for (const settle of outstanding) settle(); outstanding.clear(); });
  vi.unstubAllGlobals();
  window.history.replaceState(null, "", "/");
});

test.each([false, true])("late original goal save cannot close a newer goal editor (ABA=%s)", async (returnToA) => {
  const runtime = await createAppRuntime({ host: "browser" });
  const sessionA = runtime.projection.getSnapshot().selectedSessionId;
  const sessionB = "session-previous";
  expect(sessionA).not.toBe(sessionB);
  const settlements: (() => void)[] = [];
  const updateTaskBrief = vi.fn((_brief: ProjectionSnapshot["taskBrief"]) => new Promise<boolean>((resolve) => {
    const settle = () => { outstanding.delete(settle); resolve(true); };
    settlements.push(settle);
    outstanding.add(settle);
  }));
  render(<ProjectionProvider store={runtime.projection}>
    <Workbench platform={resolvePlatformBridge()} actions={{ ...runtime.actions, updateTaskBrief }} notices={runtime.notices} />
  </ProjectionProvider>);
  const ready = async (sessionId: string) => waitFor(() => {
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(sessionId);
    expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
    expect(runtime.projection.getSnapshot().taskBrief.revision).toBeGreaterThan(0);
  });
  const historySelect = async (sessionId: string) => {
    await act(async () => {
      writeSessionNavigation(sessionId, "replace");
      window.dispatchEvent(new PopStateEvent("popstate"));
    });
    await ready(sessionId);
  };
  const openGoal = async () => {
    fireEvent.click(await screen.findByRole("button", { name: /^查看目标$|^View goal$/u }));
    return screen.findByRole("dialog", { name: /^编辑目标$|^Edit goal$/u });
  };
  const save = (dialog: HTMLElement) => within(dialog).getByRole("button", { name: /^保存目标$|^Save goal$|^正在保存…$|^Saving…$/u }) as HTMLButtonElement;

  await ready(sessionA);
  const originalDialog = await openGoal();
  fireEvent.change(within(originalDialog).getByRole("textbox", { name: /^目标$|^Objective$/u }),
    { target: { value: "Original A goal awaiting receipt" } });
  fireEvent.click(save(originalDialog));
  await waitFor(() => expect(updateTaskBrief).toHaveBeenCalledTimes(1));
  expect(updateTaskBrief.mock.calls[0]![0].sessionId).toBe(sessionA);
  await historySelect(sessionB);
  expect(screen.queryByRole("dialog")).toBeNull();
  if (returnToA) await historySelect(sessionA);
  const currentSession = returnToA ? sessionA : sessionB;
  const currentDialog = await openGoal();
  fireEvent.change(within(currentDialog).getByRole("textbox", { name: /^目标$|^Objective$/u }),
    { target: { value: "Current independently edited goal" } });
  fireEvent.click(save(currentDialog));
  await waitFor(() => expect(updateTaskBrief).toHaveBeenCalledTimes(2));
  expect(updateTaskBrief.mock.calls[1]![0].sessionId).toBe(currentSession);

  await act(async () => settlements[0]!());
  expect(screen.getByRole("dialog")).toBe(currentDialog);
  expect((within(currentDialog).getByRole("textbox", { name: /^目标$|^Objective$/u }) as HTMLTextAreaElement).value)
    .toBe("Current independently edited goal");
  expect(save(currentDialog).disabled).toBe(true);
  await act(async () => settlements[1]!());
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  expect(updateTaskBrief).toHaveBeenCalledTimes(2);
}, 10_000);
