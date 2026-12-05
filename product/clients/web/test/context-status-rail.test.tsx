import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import {
  createDeliveryReadyFixture,
  createCriticalContextFixture,
  createRunningWorkbenchFixture,
  createUnknownDiagnosticFixture,
  createWorkbenchFixture,
} from "@/projection/fixtures/workbench-fixture";
import { ProductI18nProvider, type ProductLocale } from "@/product/i18n/product-i18n";
import { ContextStatusRail } from "@/product/task/context-status-rail";

function renderRail(locale: ProductLocale = "zh-CN") {
  const onOpenReview = vi.fn();
  const onRequestChecks = vi.fn();
  const fixture = createWorkbenchFixture();
  render(
    <ProductI18nProvider locale={locale}>
      <ContextStatusRail
        projection={{
          ...fixture,
          phase: "completed",
          sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
            ? {
                ...session,
                phase: "completed" as const,
                taskOutcome: "changes-need-verification" as const,
                workThreadState: "needs-you" as const,
              }
            : session),
          pendingApprovals: [],
          pendingQuestions: [],
          pendingInputs: [],
        }}
        approval={null}
        question={null}
        pendingInput={null}
        onOpenReview={onOpenReview}
        onRequestChecks={onRequestChecks}
      />
    </ProductI18nProvider>,
  );
  return { onOpenReview, onRequestChecks };
}

describe("ContextStatusRail", () => {
  test("explains automatic same-task compaction without making a fresh task the primary action", () => {
    const onContinueFreshTask = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={createCriticalContextFixture()}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
          onContinueFreshTask={onContinueFreshTask}
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    expect(rail.textContent).toContain("下次运行前会自动整理");
    expect(rail.textContent).toContain("完整任务记录仍保留在本机");
    expect(within(rail).queryByRole("button")).toBeNull();
    expect(onContinueFreshTask).not.toHaveBeenCalled();
  });

  test("turns an authoritative delivered task into a stable completion rail", async () => {
    const fixture = createDeliveryReadyFixture();
    const onOpenReview = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
              ? { ...session, taskOutcome: "delivered", workThreadState: "done" }
              : session),
          }}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={onOpenReview}
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    expect(rail.textContent).toContain("任务已交付");
    expect(rail.textContent).not.toContain("2 个文件已更改");
    await userEvent.click(within(rail).getByRole("button", { name: "审查变更" }));
    expect(onOpenReview).toHaveBeenCalledWith("changes");
  });

  test("lets a committed task resume its remote delivery without losing review access", async () => {
    const fixture = createDeliveryReadyFixture();
    const onOpenReview = vi.fn();
    const onContinueDelivery = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
              ? { ...session, taskOutcome: "delivered", workThreadState: "done" }
              : session),
          }}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={onOpenReview}
          onContinueDelivery={onContinueDelivery}
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    await userEvent.click(within(rail).getByRole("button", { name: "继续交付" }));
    expect(onContinueDelivery).toHaveBeenCalledOnce();
    await userEvent.click(within(rail).getByRole("button", { name: "审查变更" }));
    expect(onOpenReview).toHaveBeenCalledWith("changes");
  });

  test("makes the later current check visible when earlier failed work remains in the timeline", () => {
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={createDeliveryReadyFixture()}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    expect(rail.textContent).toContain("检查已通过，变更可以审查");
    expect(rail.textContent).toContain("2 个文件已更改 · +24 −7");
    expect(rail.textContent).not.toContain("工作已完成");
  });

  test("shows the active work kind and elapsed time without inventing steps", () => {
    vi.useFakeTimers();
    try {
      vi.setSystemTime(new Date("2026-08-15T08:11:05Z"));
      const fixture = createWorkbenchFixture();
      render(
        <ProductI18nProvider locale="zh-CN">
          <ContextStatusRail
            projection={{
              ...fixture,
              phase: "running",
              pendingApprovals: [],
              pendingQuestions: [],
              pendingInputs: [],
              committedRows: [
                {
                  id: "prompt",
                  kind: "user-prompt",
                  sessionId: fixture.selectedSessionId,
                  runId: "run-active",
                  occurredAt: "2026-08-15T08:10:00Z",
                  text: "Inspect the implementation",
                },
                {
                  id: "explore",
                  kind: "work-group",
                  sessionId: fixture.selectedSessionId,
                  runId: "run-active",
                  occurredAt: "2026-08-15T08:10:10Z",
                  label: "",
                  status: "active",
                  operations: [{
                    id: "read-1",
                    kind: "read",
                    label: "read_files",
                    primaryPath: "",
                    summary: "",
                    status: "active",
                    smallFacts: [],
                    artifactRefs: [],
                  }],
                },
              ],
            }}
            approval={null}
            question={null}
            pendingInput={null}
            onOpenReview={vi.fn()}
          />
        </ProductI18nProvider>,
      );

      expect(screen.getByRole("status").textContent).toContain("正在读取文件 · 1 分钟 5 秒");
      expect(screen.getByRole("status").textContent).not.toContain("第 1/");
    } finally {
      vi.useRealTimers();
    }
  });

  test("distinguishes live reasoning from a model response with no recent progress", () => {
    vi.useFakeTimers();
    try {
      vi.setSystemTime(new Date("2026-08-15T08:11:05Z"));
      const fixture = createWorkbenchFixture();
      const { rerender } = render(
        <ProductI18nProvider locale="zh-CN">
          <ContextStatusRail
            projection={{
              ...fixture,
              phase: "running",
              pendingApprovals: [],
              pendingQuestions: [],
              pendingInputs: [],
              modelActivity: {
                runId: "run-active",
                phase: "reasoning",
                startedAt: "2026-08-15T08:10:30Z",
                lastProgressAt: "2026-08-15T08:10:50Z",
                summary: "正在核对现有棋盘结构。",
              },
            }}
            approval={null}
            question={null}
            pendingInput={null}
            onOpenReview={vi.fn()}
          />
        </ProductI18nProvider>,
      );

      expect(screen.getByRole("status").getAttribute("data-model-activity-phase"))
        .toBe("reasoning");
      expect(screen.getByRole("status").textContent)
        .toContain("模型正在推理 · 35 秒");
      expect(screen.getByRole("status").textContent)
        .not.toContain("正在核对现有棋盘结构。");

      rerender(
        <ProductI18nProvider locale="zh-CN">
          <ContextStatusRail
            projection={{
              ...fixture,
              phase: "running",
              pendingApprovals: [],
              pendingQuestions: [],
              pendingInputs: [],
              modelActivity: {
                runId: "run-active",
                phase: "reasoning",
                startedAt: "2026-08-15T08:09:00Z",
                lastProgressAt: "2026-08-15T08:10:00Z",
              },
            }}
            approval={null}
            question={null}
            pendingInput={null}
            onOpenReview={vi.fn()}
          />
        </ProductI18nProvider>,
      );

      const rail = screen.getByRole("status");
      expect(rail.textContent).toContain("模型响应较慢，仍在等待 · 2 分钟 5 秒");
      expect(rail.querySelector("[data-model-response-slow='true']")).toBeTruthy();
    } finally {
      vi.useRealTimers();
    }
  });

  test("shows an explicit bounded Provider retry instead of a generic spinner", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            phase: "running",
            pendingApprovals: [],
            pendingQuestions: [],
            pendingInputs: [],
            modelActivity: {
              runId: "run-active",
              phase: "retrying",
              startedAt: new Date().toISOString(),
              lastProgressAt: new Date().toISOString(),
              retryPhase: "backoff",
              retryAttempt: 2,
              retryMaxAttempts: 3,
            },
          }}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    expect(rail.textContent).toContain("模型服务暂时不可用，正在准备重试");
    expect(rail.textContent).toContain("第 2/3 次");
    expect(rail.textContent).not.toContain("DEEPSEEK_HTTP_429");
  });

  test("hides the bottom activity rail while a visible progress update streams in the timeline", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            phase: "running",
            pendingApprovals: [],
            pendingQuestions: [],
            pendingInputs: [],
            committedRows: [],
            liveAssistant: {
              id: "assistant:progress",
              kind: "assistant",
              phase: "commentary",
              sessionId: fixture.selectedSessionId,
              runId: "run-active",
              occurredAt: "2026-08-15T08:10:30Z",
              markdown: "我正在检查棋盘规则，下一步会实现最小规则引擎。",
              streaming: true,
            },
          }}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.queryByRole("status")).toBeNull();
  });

  test("keeps live activity visible when Review hides the streaming timeline row", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            phase: "running",
            pendingApprovals: [],
            pendingQuestions: [],
            pendingInputs: [],
            committedRows: [],
            liveAssistant: {
              id: "assistant:progress",
              kind: "assistant",
              phase: "commentary",
              sessionId: fixture.selectedSessionId,
              runId: "run-active",
              occurredAt: "2026-08-15T08:10:30Z",
              markdown: "我正在检查棋盘规则，下一步会实现最小规则引擎。",
              streaming: true,
            },
          }}
          approval={null}
          question={null}
          pendingInput={null}
          reviewVisible
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("status").textContent).toContain("正在处理");
  });

  test("keeps stalled model progress informational while Composer owns cancellation", () => {
    const fixture = createRunningWorkbenchFixture();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            modelActivity: {
              runId: "run-active",
              phase: "reasoning",
              startedAt: "2026-08-15T08:09:00Z",
              lastProgressAt: "2026-08-15T08:09:00Z",
            },
          }}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("status").textContent).toContain("模型响应较慢");
    expect(screen.queryByRole("button", { name: "停止当前运行" })).toBeNull();
  });

  test("shows receipt-bound stopping progress without duplicating the Composer action", () => {
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{ ...createRunningWorkbenchFixture(), phase: "cancelling" }}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("status").textContent).toContain("正在停止");
    expect(screen.queryByRole("button", { name: "停止当前运行" })).toBeNull();
  });

  test("keeps accepted follow-up input visible without hiding live work", () => {
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={createRunningWorkbenchFixture()}
          approval={null}
          question={null}
          pendingInput={<div data-testid="pending-input">后续输入</div>}
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByTestId("pending-input")).toBeTruthy();
    expect(screen.getByRole("status").textContent).toContain("正在读取文件");
  });

  test("attributes a detached approval to its exact task instead of rendering it as current", async () => {
    const onOpen = vi.fn();
    const fixture = createDeliveryReadyFixture();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{ ...fixture, pendingApprovals: [] }}
          approval={<div data-testid="wrong-current-approval">wrong</div>}
          question={null}
          pendingInput={null}
          reviewVisible
          backgroundTask={{
            title: "修复订单重试语义",
            phase: "waiting-for-approval",
            onOpen,
          }}
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    expect(rail.textContent).toContain("“修复订单重试语义”正在等待你的批准");
    expect(screen.queryByTestId("wrong-current-approval")).toBeNull();
    await userEvent.click(within(rail).getByRole("button", { name: "打开该任务" }));
    expect(onOpen).toHaveBeenCalledOnce();
  });

  test("keeps authoritative change facts and review available when checks are stale", async () => {
    const { onOpenReview, onRequestChecks } = renderRail();
    const rail = screen.getByRole("status");

    expect(rail.textContent).toContain("2 个文件已更改 · +24 −7");
    expect(rail.textContent).toContain("最新改动尚未验证");

    await userEvent.click(within(rail).getByRole("button", { name: "审查变更" }));
    expect(onOpenReview).toHaveBeenCalledWith("changes");

    expect(within(rail).queryByRole("button", { name: "准备提交" })).toBeNull();
    expect(onRequestChecks).not.toHaveBeenCalled();
  });

  test("switches the whole compact surface to English without mixed product copy", () => {
    renderRail("en-US");
    const rail = screen.getByRole("status");

    expect(rail.textContent).toContain("2 files changed · +24 −7");
    expect(rail.textContent).toContain("Latest changes need verification");
    expect(within(rail).getByRole("button", { name: "Review changes" })).toBeTruthy();
    expect(within(rail).queryByRole("button", { name: "Prepare to commit" })).toBeNull();
    expect(rail.textContent).not.toMatch(/[\u3400-\u9fff]/u);
  });

  test("does not repeat change readiness while the Review surface already owns it", () => {
    const fixture = createWorkbenchFixture();
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            pendingApprovals: [],
            pendingQuestions: [],
            pendingInputs: [],
          }}
          approval={null}
          question={null}
          pendingInput={null}
          reviewVisible
          onOpenReview={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(container.querySelector("[data-context-status]")).toBeNull();
  });

  test("makes safe recovery the single primary action for an unresolved task", async () => {
    const onReconcile = vi.fn();
    const onOpenReview = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={createUnknownDiagnosticFixture()}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={onOpenReview}
          onReconcile={onReconcile}
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    expect(rail.textContent).toContain("结果待确认，不会自动重试");
    await userEvent.click(within(rail).getByRole("button", { name: "继续任务" }));
    expect(onReconcile).toHaveBeenCalledWith("recovery-required:session-unknown");

    await userEvent.click(within(rail).getByRole("button", { name: "查看详情" }));
    expect(onOpenReview).toHaveBeenCalledWith("evidence");
  });

  test("locks every recovery action behind one visible in-flight transition", () => {
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={createUnknownDiagnosticFixture()}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
          onReconcile={vi.fn()}
          reconcilingRowId="recovery-required:session-unknown"
        />
      </ProductI18nProvider>,
    );

    const rail = screen.getByRole("status");
    const recovery = within(rail).getByRole("button", { name: "正在继续" });
    expect((recovery as HTMLButtonElement).disabled).toBe(true);
    expect(within(rail).getByRole("button", { name: "查看详情" }))
      .toHaveProperty("disabled", true);
  });

  test("lets a new active Run supersede historical UNKNOWN and recovery actions", () => {
    const fixture = createUnknownDiagnosticFixture();
    render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={{
            ...fixture,
            phase: "running",
            modelActivity: {
              runId: "run-recovery",
              phase: "waiting",
              startedAt: "2026-08-15T08:10:00Z",
              lastProgressAt: "2026-08-15T08:10:00Z",
            },
          }}
          approval={null}
          question={null}
          pendingInput={null}
          onOpenReview={vi.fn()}
          onReconcile={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("status").getAttribute("data-context-status")).toBe("running");
    expect(screen.queryByRole("button", { name: "安全继续" })).toBeNull();
    expect(screen.queryByText("结果待确认，不会自动重试")).toBeNull();
  });

  test("lets the visible Review surface own recovery without a duplicate rail action", () => {
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <ContextStatusRail
          projection={createUnknownDiagnosticFixture()}
          approval={null}
          question={null}
          pendingInput={null}
          reviewVisible
          onOpenReview={vi.fn()}
          onReconcile={vi.fn()}
        />
      </ProductI18nProvider>,
    );

    expect(container.querySelector("[data-context-status]")).toBeNull();
  });
});
