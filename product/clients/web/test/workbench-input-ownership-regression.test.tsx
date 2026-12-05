import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { writeSessionNavigation } from "@/app/navigation/session-navigation";
import { Workbench } from "@/product/shell/workbench";
import type { ComposerPanel } from "@/product/composer/composer-panel";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { createEmptyPromptDraft } from "@ohyusu/longo-app-client/prompt";
import type { SessionInputMutationResult } from "@ohyusu/longo-app-client/client";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import type { ComponentProps } from "react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Keep the actual input dock, callbacks, notice store, projection and browser navigation.
vi.mock("@/foundation/timeline/agent-timeline", () => ({ AgentTimeline: () => <div /> }));
vi.mock("@/product/shell/run-usage-summary", () => ({ RunUsageSummary: () => <div /> }));
vi.mock("@/product/review/review-panel", () => ({ ReviewPanel: () => <div /> }));
vi.mock("@/product/composer/composer-panel", () => ({
  ComposerPanel: (props: ComponentProps<typeof ComposerPanel>) => (
    props.editingInput === undefined ? <div /> :
      <button onClick={() => void props.onSaveInputEdit?.(props.draft)}>Save original input</button>
  ),
}));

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

for (const mutation of ["replace", "discard", "promote"] as const) {
  test.each([false, true])(`${mutation}: unconfirmed outcome remains owned by its original observation (ABA=%s)`,
    async (navigate) => {
      const runtime = await createAppRuntime({ host: "browser" });
      const sessionA = runtime.projection.getSnapshot().selectedSessionId;
      const sessionB = runtime.projection.getSnapshot().sessions.find((session) => session.id !== sessionA)!.id;
      const original = {
        id: "input-original", sessionId: sessionA, runId: "run-original",
        occurredAt: "2026-11-18T00:00:00Z", placement: "follow-up" as const,
        status: "pending" as const, revision: 7, preview: "Original retained input",
        truncated: false, unsafeCharactersReplaced: false,
      };
      runtime.projection.applyAuthoritative((current) => ({
        ...current, phase: "running", pendingInputs: [original],
      }));
      let finishOriginal!: () => void;
      const change = vi.fn((_sessionId: string, _inputId: string, _revision: number) =>
        new Promise<SessionInputMutationResult>((_resolve, reject) => {
          finishOriginal = () => {
            outstanding.delete(finishOriginal);
            reject(new Error("Original input change has no confirmed receipt"));
          };
          outstanding.add(finishOriginal);
        }));
      const refreshSessionInputs = vi.fn(async () => true);
      const actions = {
        ...runtime.actions, refreshSessionInputs,
        replaceSessionInput: change, discardSessionInput: change, promoteSessionInput: change,
        readSessionInputDraft: async () => ({
          draft: { ...createEmptyPromptDraft(), parts: [{ type: "text" as const, text: original.preview }] },
          structurePreserved: true,
        }),
      };
      render(<ProjectionProvider store={runtime.projection}>
        <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
      </ProjectionProvider>);
      const ready = async (sessionId: string) => waitFor(() => {
        expect(runtime.projection.getSnapshot().selectedSessionId).toBe(sessionId);
        expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
      });
      const historySelect = async (sessionId: string) => {
        await act(async () => {
          writeSessionNavigation(sessionId, "replace");
          window.dispatchEvent(new PopStateEvent("popstate"));
        });
        await ready(sessionId);
      };
      await ready(sessionA);
      if (mutation === "replace") {
        fireEvent.click(await screen.findByRole("button", { name: /编辑待处理输入|Edit retained input/u }));
        fireEvent.click(await screen.findByRole("button", { name: "Save original input" }));
      } else if (mutation === "discard") {
        fireEvent.click(await screen.findByRole("button", { name: /^丢弃$|^Discard$/u }));
        fireEvent.click(within(await screen.findByRole("dialog"))
          .getByRole("button", { name: /^丢弃$|^Discard$/u }));
      } else {
        fireEvent.click(await screen.findByRole("button", { name: /改为下一步采用|Apply next/u }));
      }
      await waitFor(() => expect(change).toHaveBeenCalledTimes(1));
      expect(change.mock.calls[0]!.slice(0, 3)).toEqual([sessionA, original.id, original.revision]);
      if (navigate) {
        await historySelect(sessionB);
        await historySelect(sessionA);
        await act(async () => runtime.projection.applyAuthoritative((current) => ({
          ...current, phase: "running", pendingInputs: [original],
        })));
      }
      const beforeLate = runtime.notices.getSnapshot();
      await act(async () => finishOriginal());
      if (navigate) {
        expect(runtime.notices.getSnapshot()).toBe(beforeLate);
      } else {
        expect(runtime.notices.getSnapshot()).toEqual(expect.arrayContaining([
          expect.objectContaining({ title: expect.stringMatching(
            /待处理输入操作结果未确认|Retained input change is unconfirmed/u) }),
        ]));
        expect(runtime.notices.getSnapshot()).not.toEqual(expect.arrayContaining([
          expect.objectContaining({ title: expect.stringMatching(
            /待处理输入没有更改|Retained input was not changed/u) }),
        ]));
      }
      fireEvent.click(await screen.findByRole("button", { name: /^重新读取$|^Refresh inputs$/u }));
      await waitFor(() => expect(refreshSessionInputs).toHaveBeenCalledExactlyOnceWith(sessionA));
      expect(change).toHaveBeenCalledTimes(1);
    }, 10_000);
}
