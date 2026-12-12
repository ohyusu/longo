import { WorkspaceRevertDialog } from "@/product/review/workspace-revert-dialog";
import type {
  WorkspaceRevertParams,
  WorkspaceRevertPreviewResult,
  WorkspaceRevertResult,
} from "@ohyusu/longo-app-client/client";
import { act, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { describe, expect, test, vi } from "vitest";

describe("WorkspaceRevertDialog", () => {
  test("names each inverse operation beside its exact path in the confirmation preview", async () => {
    render(<WorkspaceRevertDialog
      sessionId="session-1"
      runId="run-1"
      onOpenChange={vi.fn()}
      onPreview={vi.fn(async (): Promise<WorkspaceRevertPreviewResult> => ({
        outcome: "READY",
        sessionId: "session-1",
        runId: "run-1",
        previewDigest: "1".repeat(64),
        files: [
          { path: "src/New.java", status: "ADDED" },
          { path: "src/Order.java", status: "MODIFIED" },
          { path: "src/Old.java", status: "DELETED" },
        ],
        operation: [],
        receipt: [],
        reasonCode: "",
        explanation: "",
      }))}
      onApply={vi.fn()}
      onReconcile={vi.fn()}
      onDone={vi.fn()}
    />);

    expect((await screen.findByText("src/New.java")).closest("li")?.textContent).toContain("将删除新增文件");
    expect(screen.getByText("src/Order.java").closest("li")?.textContent).toContain("将还原文件内容");
    expect(screen.getByText("src/Old.java").closest("li")?.textContent).toContain("将重建已删文件");
    expect(screen.queryByText(/^A$/u)).toBeNull();
    expect(screen.queryByText(/^M$/u)).toBeNull();
    expect(screen.queryByText(/^D$/u)).toBeNull();
  });

  test("keeps a preview failure out of ordinary copy while retaining a diagnostic copy action", async () => {
    render(<WorkspaceRevertDialog
      sessionId="session-1"
      runId="run-1"
      onOpenChange={vi.fn()}
      onPreview={vi.fn(async () => {
        throw new Error("client.result-invalid: revert preview returned an invalid result");
      })}
      onApply={vi.fn()}
      onReconcile={vi.fn()}
      onDone={vi.fn()}
    />);

    expect(await screen.findByText("无法读取或确认撤销状态。请重新打开后核对结果。")).toBeTruthy();
    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/client\.result-invalid/u)).toBeNull();
  });

  test("reconciles the same operation instead of retrying after a lost reply", async () => {
    const onApply = vi.fn(async (_params: WorkspaceRevertParams): Promise<WorkspaceRevertResult> => {
      throw new Error("reply lost after dispatch");
    });
    const onReconcile = vi.fn(async (params: WorkspaceRevertParams): Promise<WorkspaceRevertResult> => ({
      outcome: "ALREADY_REVERTED" as const,
      operationId: params.operationId,
      sessionId: params.sessionId,
      runId: params.runId,
      receipt: [{
        operationId: params.operationId,
        sessionId: params.sessionId,
        runId: params.runId,
        fileCount: 1,
        revertedAt: "2026-08-28T00:00:00Z",
      }],
      reasonCode: "",
      explanation: "",
    }));
    render(<WorkspaceRevertDialog
      sessionId="session-1"
      runId="run-1"
      onOpenChange={vi.fn()}
      onPreview={vi.fn(async (): Promise<WorkspaceRevertPreviewResult> => ({
        outcome: "READY",
        sessionId: "session-1",
        runId: "run-1",
        previewDigest: "6".repeat(64),
        files: [{ path: "src/OrderService.java", status: "MODIFIED" }],
        operation: [],
        receipt: [],
        reasonCode: "",
        explanation: "",
      }))}
      onApply={onApply}
      onReconcile={onReconcile}
      onDone={vi.fn()}
    />);

    await userEvent.click(await screen.findByRole("button", { name: "确认撤销" }));
    expect(await screen.findByText("撤销结果待确认")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "确认撤销" })).toBeNull();
    expect(onApply).toHaveBeenCalledOnce();

    await userEvent.click(screen.getByRole("button", { name: "核对结果" }));
    expect(await screen.findByText("任务改动已撤销")).toBeTruthy();
    expect(onApply).toHaveBeenCalledOnce();
    expect(onReconcile).toHaveBeenCalledOnce();
    expect(onReconcile.mock.calls[0]?.[0]).toEqual(onApply.mock.calls[0]?.[0]);
  });

  test.each(["UNKNOWN", "lost reply"] as const)(
    "reopens a %s restoration with the Host-retained operation and never reapplies it",
    async (reply) => {
      let retained: WorkspaceRevertParams | undefined;
      const onPreview = vi.fn(async () => retained === undefined
        ? readyRevertPreview() : recoveryRevertPreview(retained));
      const onApply = vi.fn(async (params: WorkspaceRevertParams): Promise<WorkspaceRevertResult> => {
        retained = params;
        if (reply === "lost reply") throw new Error("reply lost after dispatch");
        return revertResult(params, "UNKNOWN");
      });
      const onReconcile = vi.fn(async (params: WorkspaceRevertParams) => revertResult(params, "ALREADY_REVERTED"));
      function Harness() {
        const [open, setOpen] = useState(true);
        return <><button onClick={() => setOpen(true)}>重新打开撤销</button>
          {open && <WorkspaceRevertDialog sessionId="session-1" runId="run-1"
            onOpenChange={setOpen} onPreview={onPreview} onApply={onApply}
            onReconcile={onReconcile} onDone={vi.fn()} />}</>;
      }
      render(<Harness />);
      await userEvent.click(await screen.findByRole("button", { name: "确认撤销" }));
      expect(await screen.findByText("撤销结果待确认")).toBeTruthy();
      const original = onApply.mock.calls[0]?.[0];
      expect(original).toBeDefined();

      await userEvent.click(screen.getByRole("button", { name: "关闭" }));
      await userEvent.click(await screen.findByRole("button", { name: "重新打开撤销" }));
      await userEvent.click(await screen.findByRole("button", { name: "核对结果" }));
      expect(await screen.findByText("任务改动已撤销")).toBeTruthy();
      expect(onPreview).toHaveBeenCalledTimes(2);
      expect(onApply).toHaveBeenCalledOnce();
      expect(onReconcile).toHaveBeenCalledExactlyOnceWith(original);
    },
  );


  test("does not claim unchanged files when a reopened UNKNOWN preview cannot be read", async () => {
    let dispatched = false;
    const onPreview = vi.fn(async () => {
      if (dispatched) throw new Error("original recovery record temporarily unreadable");
      return readyRevertPreview();
    });
    const onApply = vi.fn(async (params: WorkspaceRevertParams) => {
      dispatched = true;
      return revertResult(params, "UNKNOWN");
    });
    const onReconcile = vi.fn();
    function Harness() {
      const [open, setOpen] = useState(true);
      return <><button onClick={() => setOpen(true)}>重新打开撤销</button>
        {open && <WorkspaceRevertDialog sessionId="session-1" runId="run-1"
          onOpenChange={setOpen} onPreview={onPreview} onApply={onApply}
          onReconcile={onReconcile} onDone={vi.fn()} />}</>;
    }
    render(<Harness />);
    await userEvent.click(await screen.findByRole("button", { name: "确认撤销" }));
    expect(await screen.findByText("撤销结果待确认")).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "关闭" }));
    await userEvent.click(await screen.findByRole("button", { name: "重新打开撤销" }));

    expect(await screen.findByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.getByText("无法读取或确认撤销状态。请重新打开后核对结果。")).toBeTruthy();
    expect(screen.queryByText("撤销准备未能完成，没有修改任何文件。请重新打开后再试。")).toBeNull();
    expect(screen.queryByRole("button", { name: "确认撤销" })).toBeNull();
    expect(onApply).toHaveBeenCalledOnce();
    expect(onReconcile).not.toHaveBeenCalled();
  });

  test("uses the original READY operation only after an explicit confirmation", async () => {
    const original = retainedRevertParams();
    const onApply = vi.fn(async (params: WorkspaceRevertParams) => revertResult(params, "REVERTED"));
    render(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" onOpenChange={vi.fn()}
      onPreview={vi.fn(async () => readyRevertPreview([original]))}
      onApply={onApply} onReconcile={vi.fn()} onDone={vi.fn()} />);

    const confirm = await screen.findByRole("button", { name: "确认撤销" });
    expect(onApply).not.toHaveBeenCalled();
    await userEvent.click(confirm);
    expect(await screen.findByText("任务改动已撤销")).toBeTruthy();
    expect(onApply).toHaveBeenCalledExactlyOnceWith(original);
  });

  test("reads a new owner preview after NOT_REVERTED and waits for explicit confirmation", async () => {
    const original = retainedRevertParams();
    let notReverted = false;
    const onPreview = vi.fn(async () => notReverted
      ? readyRevertPreview([original]) : recoveryRevertPreview(original));
    const onApply = vi.fn(async (params: WorkspaceRevertParams) => revertResult(params, "REVERTED"));
    const onReconcile = vi.fn(async (params: WorkspaceRevertParams) => {
      notReverted = true;
      return revertResult(params, "NOT_REVERTED");
    });
    render(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" onOpenChange={vi.fn()}
      onPreview={onPreview} onApply={onApply} onReconcile={onReconcile} onDone={vi.fn()} />);

    await userEvent.click(await screen.findByRole("button", { name: "核对结果" }));
    const confirm = await screen.findByRole("button", { name: "确认撤销" });
    expect(onPreview).toHaveBeenCalledTimes(2);
    expect(onReconcile).toHaveBeenCalledExactlyOnceWith(original);
    expect(onApply).not.toHaveBeenCalled();
    await userEvent.click(confirm);
    expect(await screen.findByText("任务改动已撤销")).toBeTruthy();
    expect(onApply).toHaveBeenCalledExactlyOnceWith(original);
  });

  test("keeps reopened recovery UNKNOWN when reconciliation loses its reply", async () => {
    const original = retainedRevertParams();
    const onApply = vi.fn();
    const onReconcile = vi.fn(async () => { throw new Error("reconcile reply lost"); });
    render(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" onOpenChange={vi.fn()}
      onPreview={vi.fn(async () => recoveryRevertPreview(original))}
      onApply={onApply} onReconcile={onReconcile} onDone={vi.fn()} />);

    await userEvent.click(await screen.findByRole("button", { name: "核对结果" }));
    expect(await screen.findByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.getByText("撤销结果待确认")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "确认撤销" })).toBeNull();
    expect(screen.queryByText("无法读取或确认撤销状态。请重新打开后核对结果。")).toBeNull();
    expect(onApply).not.toHaveBeenCalled();
    expect(onReconcile).toHaveBeenCalledExactlyOnceWith(original);
  });

  test.each(["session", "run"] as const)("isolates a new %s target before its preview arrives", async (changed) => {
    const next = { sessionId: changed === "session" ? "session-2" : "session-1", runId: "run-2" };
    const pending = deferredRevert<WorkspaceRevertPreviewResult>();
    const onPreview = vi.fn((_sessionId: string, runId: string) => runId === "run-1"
      ? Promise.resolve(readyRevertPreview()) : pending.promise);
    const onApply = vi.fn(async (params: WorkspaceRevertParams) => revertResult(params, "REVERTED"));
    const props = { onOpenChange: vi.fn(), onPreview, onApply, onReconcile: vi.fn(), onDone: vi.fn() };
    const view = render(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" {...props} />);
    await screen.findByRole("button", { name: "确认撤销" });

    view.rerender(<WorkspaceRevertDialog {...next} {...props} />);
    expect(screen.queryByText("src/OrderService.java")).toBeNull();
    expect(screen.queryByRole("button", { name: "确认撤销" })).toBeNull();
    expect(onApply).not.toHaveBeenCalled();
    await act(async () => pending.resolve({
      ...readyRevertPreview(), ...next, previewDigest: "7".repeat(64),
      files: [{ path: "src/Next.java", status: "MODIFIED" }],
    }));
    await userEvent.click(await screen.findByRole("button", { name: "确认撤销" }));
    expect(onApply).toHaveBeenCalledOnce();
    expect(onApply.mock.calls[0]?.[0]).toMatchObject({ ...next, previewDigest: "7".repeat(64) });
  });

  test.each(["REVERTED", "UNKNOWN", "lost reply"] as const)(
    "keeps a late %s apply result on its original target",
    async (outcome) => {
      const pending = deferredRevert<WorkspaceRevertResult>();
      const onPreview = vi.fn(async (sessionId: string, runId: string): Promise<WorkspaceRevertPreviewResult> => ({
        ...readyRevertPreview(), sessionId, runId,
        files: [{ path: sessionId === "session-1" ? "src/Original.java" : "src/Next.java", status: "MODIFIED" }],
      }));
      const onApply = vi.fn((_params: WorkspaceRevertParams) => pending.promise);
      const props = { onOpenChange: vi.fn(), onPreview, onApply, onReconcile: vi.fn(), onDone: vi.fn() };
      const view = render(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" {...props} />);
      await userEvent.click(await screen.findByRole("button", { name: "确认撤销" }));
      const original = onApply.mock.calls[0]![0];

      view.rerender(<WorkspaceRevertDialog sessionId="session-2" runId="run-2" {...props} />);
      await screen.findByText("src/Next.java");
      await act(async () => {
        if (outcome === "lost reply") pending.reject(new Error("original reply lost"));
        else pending.resolve(revertResult(original, outcome));
      });
      expect(screen.getByText("src/Next.java")).toBeTruthy();
      expect(screen.getByRole("button", { name: "确认撤销" })).toBeTruthy();
      expect(screen.queryByText("任务改动已撤销")).toBeNull();
      expect(screen.queryByText("撤销结果待确认")).toBeNull();
      expect(onApply).toHaveBeenCalledExactlyOnceWith(original);
    },
  );

  test("late reconciliation cannot replace another target with the original retry preview", async () => {
    const original = retainedRevertParams();
    const pending = deferredRevert<WorkspaceRevertResult>();
    let originalPreview = 0;
    const onPreview = vi.fn(async (sessionId: string, runId: string): Promise<WorkspaceRevertPreviewResult> => {
      if (sessionId === original.sessionId) {
        return originalPreview++ === 0 ? recoveryRevertPreview(original) : readyRevertPreview([original]);
      }
      return { ...readyRevertPreview(), sessionId, runId, files: [{ path: "src/Next.java", status: "MODIFIED" }] };
    });
    const onReconcile = vi.fn((_params: WorkspaceRevertParams) => pending.promise);
    const onApply = vi.fn();
    const props = { onOpenChange: vi.fn(), onPreview, onApply, onReconcile, onDone: vi.fn() };
    const view = render(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" {...props} />);
    await userEvent.click(await screen.findByRole("button", { name: "核对结果" }));
    view.rerender(<WorkspaceRevertDialog sessionId="session-2" runId="run-2" {...props} />);
    await screen.findByText("src/Next.java");
    await act(async () => pending.resolve(revertResult(original, "NOT_REVERTED")));
    expect(screen.getByText("src/Next.java")).toBeTruthy();
    expect(screen.queryByText("src/OrderService.java")).toBeNull();
    expect(onApply).not.toHaveBeenCalled();
    expect(onReconcile).toHaveBeenCalledExactlyOnceWith(original);
  });

  test("returning to the same target cannot let an earlier instance settle its new reconciliation", async () => {
    const pendingApply = deferredRevert<WorkspaceRevertResult>();
    const pendingReconcile = deferredRevert<WorkspaceRevertResult>();
    let original: WorkspaceRevertParams | undefined;
    const onPreview = vi.fn(async (sessionId: string, runId: string): Promise<WorkspaceRevertPreviewResult> => {
      if (sessionId === "session-1" && original !== undefined) return recoveryRevertPreview(original);
      return { ...readyRevertPreview(), sessionId, runId,
        files: [{ path: sessionId === "session-1" ? "src/Original.java" : "src/Next.java", status: "MODIFIED" }] };
    });
    const onApply = vi.fn((params: WorkspaceRevertParams) => { original = params; return pendingApply.promise; });
    const onReconcile = vi.fn((_params: WorkspaceRevertParams) => pendingReconcile.promise);
    const props = { onOpenChange: vi.fn(), onPreview, onApply, onReconcile, onDone: vi.fn() };
    const view = render(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" {...props} />);
    await userEvent.click(await screen.findByRole("button", { name: "确认撤销" }));
    view.rerender(<WorkspaceRevertDialog sessionId="session-2" runId="run-2" {...props} />);
    await screen.findByText("src/Next.java");
    view.rerender(<WorkspaceRevertDialog sessionId="session-1" runId="run-1" {...props} />);
    await userEvent.click(await screen.findByRole("button", { name: "核对结果" }));
    expect(onReconcile).toHaveBeenCalledExactlyOnceWith(original);

    await act(async () => pendingApply.resolve(revertResult(original!, "REVERTED")));
    expect(screen.queryByText("任务改动已撤销")).toBeNull();
    expect((screen.getByRole("button", { name: "核对结果" }) as HTMLButtonElement).disabled).toBe(true);
    await act(async () => pendingReconcile.resolve(revertResult(original!, "ALREADY_REVERTED")));
    expect(await screen.findByText("任务改动已撤销")).toBeTruthy();
    expect(onApply).toHaveBeenCalledExactlyOnceWith(original);
    expect(onReconcile).toHaveBeenCalledExactlyOnceWith(original);
  });
});


function deferredRevert<T>() {
  let resolve!: (value: T) => void;
  let reject!: (failure: Error) => void;
  const promise = new Promise<T>((accept, fail) => { resolve = accept; reject = fail; });
  return { promise, resolve, reject };
}

function retainedRevertParams(): WorkspaceRevertParams {
  return {
    operationId: "123e4567-e89b-42d3-a456-426614174001",
    sessionId: "session-1", runId: "run-1", previewDigest: "6".repeat(64),
  };
}

function readyRevertPreview(operation: readonly WorkspaceRevertParams[] = []): WorkspaceRevertPreviewResult {
  return {
    outcome: "READY", sessionId: "session-1", runId: "run-1", previewDigest: "6".repeat(64),
    files: [{ path: "src/OrderService.java", status: "MODIFIED" }], operation, receipt: [],
    reasonCode: "", explanation: "",
  };
}

function recoveryRevertPreview(params: WorkspaceRevertParams): WorkspaceRevertPreviewResult {
  return {
    outcome: "RECOVERY_REQUIRED", sessionId: params.sessionId, runId: params.runId,
    previewDigest: params.previewDigest, files: [], operation: [params], receipt: [],
    reasonCode: "revert.recovery-required", explanation: "The original operation needs reconciliation.",
  };
}

function revertResult(params: WorkspaceRevertParams, outcome: "UNKNOWN" | "NOT_REVERTED" | "ALREADY_REVERTED" | "REVERTED"): WorkspaceRevertResult {
  const settled = outcome === "REVERTED" || outcome === "ALREADY_REVERTED";
  return {
    outcome, operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
    receipt: settled ? [{ operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
      fileCount: 1, revertedAt: "2026-11-18T00:00:00Z" }] : [],
    reasonCode: settled ? "" : "revert." + outcome.toLowerCase(),
    explanation: settled ? "" : "The original operation requires a confirmed next step.",
  };
}
