import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { Workbench } from "@/product/shell/workbench";
import type { ReviewPanel } from "@/product/review/review-panel";
import { writeSessionNavigation } from "@/app/navigation/session-navigation";
import { ProjectionProvider } from "@/projection/react/projection-context";
import type { ApprovalGrantSummary, WorkspaceRevertParams, WorkspaceRevertPreviewResult, WorkspaceRevertResult } from "@ohyusu/longo-app-client/client";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ComponentProps } from "react";
import { afterEach, beforeEach, expect, test, vi } from "vitest";

// Keep the actual Workbench, navigation listener, projection owner, revert and settings dialogs.
// Mechanical review/timeline children avoid unrelated layout and editor machinery.
vi.mock("@/foundation/timeline/agent-timeline", () => ({ AgentTimeline: () => <div /> }));
vi.mock("@/product/composer/composer-panel", () => ({ ComposerPanel: () => <div /> }));
vi.mock("@/product/shell/run-usage-summary", () => ({ RunUsageSummary: () => <div /> }));
vi.mock("@/product/review/review-panel", () => ({
  ReviewPanel: (props: ComponentProps<typeof ReviewPanel>) => (
    <button disabled={props.onRevertChanges === undefined} onClick={props.onRevertChanges}>
      Open workspace restoration
    </button>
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

test.each(["preview", "dispatched"] as const)(
  "browser history closes the original restoration surface (%s) without replacing its operation",
  async (stage) => {
    const runtime = await createAppRuntime({ host: "browser" });
    const sessionA = runtime.projection.getSnapshot().selectedSessionId;
    const sessionB = runtime.projection.getSnapshot().sessions.find((session) => session.id !== sessionA)!.id;
    let retained: WorkspaceRevertParams | undefined;
    let finishOriginal: (() => void) | undefined;
    const preview = vi.fn(async (sessionId: string, runId: string): Promise<WorkspaceRevertPreviewResult> => {
      if (retained?.sessionId === sessionId && retained.runId === runId) return {
        outcome: "RECOVERY_REQUIRED", sessionId, runId, previewDigest: retained.previewDigest,
        files: [], operation: [retained], receipt: [], reasonCode: "original.unknown", explanation: "Observe original",
      };
      return { outcome: "READY", sessionId, runId, previewDigest: "6".repeat(64),
        files: [{ path: "src/Original.java", status: "MODIFIED" }],
        operation: [], receipt: [], reasonCode: "", explanation: "" };
    });
    const apply = vi.fn((params: WorkspaceRevertParams) => {
      retained = params;
      return new Promise<WorkspaceRevertResult>((resolve) => {
        finishOriginal = () => { outstanding.delete(finishOriginal!); resolve(result(params, "UNKNOWN")); };
        outstanding.add(finishOriginal);
      });
    });
    const reconcile = vi.fn(async (params: WorkspaceRevertParams) => result(params, "ALREADY_REVERTED"));
    const actions = { ...runtime.actions, workspaceRevert: { preview, apply, reconcile } };
    render(<ProjectionProvider store={runtime.projection}>
      <Workbench platform={resolvePlatformBridge()} actions={actions} notices={runtime.notices} />
    </ProjectionProvider>);
    const ready = async (sessionId: string) => waitFor(() => {
      expect(runtime.projection.getSnapshot().selectedSessionId).toBe(sessionId);
      expect(document.querySelector("main")?.getAttribute("data-product-state-ready")).toBe("true");
    });
    const openRestoration = async () => {
      fireEvent.click(document.querySelector<HTMLButtonElement>("[data-review-panel-open]")!);
      fireEvent.click(await screen.findByRole("button", { name: "Open workspace restoration" }));
    };
    const historySelect = async (sessionId: string) => {
      await act(async () => {
        writeSessionNavigation(sessionId, "replace");
        window.dispatchEvent(new PopStateEvent("popstate"));
      });
      await ready(sessionId);
    };

    await ready(sessionA);
    await openRestoration();
    const confirm = await screen.findByRole("button", { name: /确认撤销|Undo changes/u });
    if (stage === "dispatched") fireEvent.click(confirm);
    expect(apply).toHaveBeenCalledTimes(stage === "dispatched" ? 1 : 0);
    const original = retained;
    await historySelect(sessionB);
    expect(screen.queryByRole("dialog", { name: /撤销本任务的改动|Undo this task's changes/u })).toBeNull();
    if (finishOriginal !== undefined) await act(async () => finishOriginal!());
    await historySelect(sessionA);
    expect(screen.queryByRole("dialog", { name: /撤销本任务的改动|Undo this task's changes/u })).toBeNull();

    if (stage === "dispatched") {
      await openRestoration();
      fireEvent.click(await screen.findByRole("button", { name: /核对结果|^Reconcile$/u }));
      await screen.findByText(/任务改动已撤销|Task changes were undone/u);
      expect(apply).toHaveBeenCalledExactlyOnceWith(original);
      expect(reconcile).toHaveBeenCalledExactlyOnceWith(original);
    } else {
      expect(apply).not.toHaveBeenCalled();
      expect(reconcile).not.toHaveBeenCalled();
    }
  }, 10_000,
);


test.each([
  { stage: "revoke", outcome: "success", returnToA: false },
  { stage: "revoke", outcome: "failure", returnToA: false },
  { stage: "refresh", outcome: "success", returnToA: false },
  { stage: "refresh", outcome: "failure", returnToA: false },
  { stage: "revoke", outcome: "success", returnToA: true },
] as const)(
  "browser history isolates grant $stage/$outcome after navigation (ABA=$returnToA)",
  async ({ stage, outcome, returnToA }) => {
    const runtime = await createAppRuntime({ host: "browser" });
    const sessionA = runtime.projection.getSnapshot().selectedSessionId;
    const sessionB = runtime.projection.getSnapshot().sessions.find((session) => session.id !== sessionA)!.id;
    const originalGrant = grant("a");
    const grantB = grant("b");
    const returnedGrant = grant("c");
    const staleGrant = grant("d");
    const currentGrant = returnToA ? returnedGrant : grantB;
    const currentSession = returnToA ? sessionA : sessionB;
    let finishOriginal: (() => void) | undefined;
    let finishCurrent: (() => void) | undefined;
    let currentRevoked = false;
    let readsA = 0;
    const hold = (original: boolean) => new Promise<void>((resolve, reject) => {
      const finish = () => {
        outstanding.delete(finish);
        if (original && outcome === "failure") reject(new Error("Original grant observation failed"));
        else resolve();
      };
      if (original) finishOriginal = finish;
      else finishCurrent = finish;
      outstanding.add(finish);
    });
    const listApprovalGrants = vi.fn(async (sessionId: string) => {
      if (sessionId === sessionA) {
        readsA += 1;
        if (readsA === 1) return [originalGrant];
        if (stage === "refresh" && readsA === 2) {
          await hold(true);
          return [staleGrant];
        }
        return currentRevoked && returnToA ? [] : [returnedGrant];
      }
      return currentRevoked ? [] : [grantB];
    });
    const revokeApprovalGrant = vi.fn(async (sessionId: string, scopeId: string) => {
      if (sessionId === sessionA && scopeId === originalGrant.scopeId) {
        if (stage === "revoke") await hold(true);
      } else {
        await hold(false);
        currentRevoked = true;
      }
      return true;
    });
    const actions = { ...runtime.actions, listApprovalGrants, revokeApprovalGrant };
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
    const revokeButton = () => screen.getByRole("button", { name: /^撤销$|^Revoke$|^撤销中$|^Revoking$/u });

    await ready(sessionA);
    fireEvent.click(await screen.findByRole("button", { name: /^设置$|^Settings$/u }));
    fireEvent.click(await screen.findByRole("button", { name: /^复用授权$|^Approval grants$/u }));
    await screen.findByText(originalGrant.scopeId);
    fireEvent.click(revokeButton());
    await waitFor(() => expect(finishOriginal).toBeDefined());
    await historySelect(sessionB);
    await screen.findByText(grantB.scopeId);
    if (returnToA) {
      await historySelect(sessionA);
      await screen.findByText(returnedGrant.scopeId);
    }
    expect((revokeButton() as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(revokeButton());
    await waitFor(() => expect(finishCurrent).toBeDefined());
    const readsBeforeLate = listApprovalGrants.mock.calls.length;

    await act(async () => finishOriginal!());
    expect(screen.getByText(currentGrant.scopeId)).toBeTruthy();
    expect(screen.queryByText(staleGrant.scopeId)).toBeNull();
    expect(screen.queryByText(/授权未能撤销，请重试。|The grant could not be revoked/u)).toBeNull();
    expect((revokeButton() as HTMLButtonElement).disabled).toBe(true);
    expect(listApprovalGrants).toHaveBeenCalledTimes(readsBeforeLate);

    await act(async () => finishCurrent!());
    await waitFor(() => expect(screen.queryByText(currentGrant.scopeId)).toBeNull());
    expect(revokeApprovalGrant).toHaveBeenCalledTimes(2);
    expect(revokeApprovalGrant).toHaveBeenNthCalledWith(1, sessionA, originalGrant.scopeId);
    expect(revokeApprovalGrant).toHaveBeenNthCalledWith(2, currentSession, currentGrant.scopeId);
  }, 10_000,
);

function grant(character: string): ApprovalGrantSummary {
  return {
    scopeId: `grant_${character.repeat(32)}`, kind: "EXACT_CALL",
    label: "run_command · exact arguments", actor: "local-user",
    grantedAt: "2026-11-18T00:00:00Z", lifetime: "RUNTIME_SESSION",
  };
}

function result(params: WorkspaceRevertParams, outcome: "UNKNOWN" | "ALREADY_REVERTED"): WorkspaceRevertResult {
  return { outcome, operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
    receipt: outcome === "ALREADY_REVERTED" ? [{ operationId: params.operationId, sessionId: params.sessionId,
      runId: params.runId, fileCount: 1, revertedAt: "2026-11-18T00:00:00Z" }] : [],
    reasonCode: outcome === "UNKNOWN" ? "original.unknown" : "",
    explanation: outcome === "UNKNOWN" ? "Observe the same original operation" : "" };
}
