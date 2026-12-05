import {
  INITIAL_ARTIFACT_DECODE_STATE,
  type ArtifactDecodeState,
} from "@ohyusu/longo-app-client/artifact-viewer";
import type { ArtifactRef } from "@ohyusu/longo-app-client/projection";
import { AppRemoteError } from "@ohyusu/longo-app-client/client";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import { ReviewPanel as ProductReviewPanel } from "@/product/review/review-panel";
import {
  createDeliveryReadyFixture,
  createEmptyWorkbenchFixture,
  createInterruptedChangesFixture,
  createRunningWorkbenchFixture,
  createUnknownDiagnosticFixture,
  createWorkbenchFixture,
} from "@/projection/fixtures/workbench-fixture";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import type { ReactNode } from "react";

vi.mock("@/foundation/diff/diff-view", () => ({
  DiffView: ({
    patch,
    annotation,
    onSelectedLinesChange,
  }: {
    readonly patch: string;
    readonly annotation?: { readonly content: ReactNode };
    readonly onSelectedLinesChange?: (range: {
      readonly startLine: number;
      readonly startSide: "old" | "new";
      readonly endLine: number;
      readonly endSide: "old" | "new";
    }) => void;
  }) => (
    <div>
      <pre>{patch}</pre>
      {annotation?.content}
      {onSelectedLinesChange !== undefined && (
        <button
          type="button"
          onClick={() => onSelectedLinesChange({
            startLine: 129,
            startSide: "new",
            endLine: 131,
            endSide: "new",
          })}
        >选择测试范围</button>
      )}
    </div>
  ),
}));

function ReviewPanel(
  props: Omit<Parameters<typeof ProductReviewPanel>[0],
    "onAddReference" | "onSearchReferences" | "onPreviewReference">,
) {
  return (
    <ProductReviewPanel
      {...props}
      onAddReference={vi.fn()}
      onSearchReferences={vi.fn(async () => ({
        references: [],
        coverage: "COMPLETE" as const,
        totalMatches: 0,
        truncated: false,
        truncationReasons: [],
      }))}
      onPreviewReference={vi.fn(async () => {
        throw new Error("Preview is not used in this test");
      })}
    />
  );
}

describe("ReviewPanel authoritative artifact viewer", () => {
  test("keeps Diff review readable without exposing draft-writing comments while draft recovery is pending", () => {
    const projection = createWorkbenchFixture();
    render(
      <ReviewPanel
        projection={projection}
        draftAvailable={false}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByText((content) => content.includes("RetryContext.forOrder(orderId)"))).toBeTruthy();
    expect(screen.queryByRole("button", { name: "选择测试范围" })).toBeNull();
  });

  test("shows only Java-bound current verification as criterion-level VERIFIED", async () => {
    const fixture = createWorkbenchFixture();
    const ready = createDeliveryReadyFixture();
    const projection = {
      ...fixture,
      verification: ready.verification,
      sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
        ? {
            ...session,
            phase: "completed" as const,
            taskOutcome: "changes-ready" as const,
            workThreadState: "ready-for-review" as const,
          }
        : session),
      taskBrief: {
        ...fixture.taskBrief,
        successCriteria: fixture.taskBrief.successCriteria.map((criterion, index) => index === 1
          ? {
              ...criterion,
              evidenceBinding: "CURRENT_VERIFICATION" as const,
              evidenceStatus: "VERIFIED" as const,
              evidenceReasonCode: "criterion.current-verification",
              evidenceRunId: "run-ready",
              evidenceOccurredAt: "2026-08-26T08:00:00Z",
              evidenceCommandDigest: "a".repeat(64),
              evidenceWorkspaceDigest: "b".repeat(64),
            }
          : criterion),
      },
    };
    render(
      <ReviewPanel
        presentation="sheet"
        projection={projection}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={vi.fn()}
      />,
    );

    await screen.findByRole("region", { name: "任务结果" });
    const goal = document.querySelector("[data-review-task-goal]") as HTMLDetailsElement;
    await userEvent.click(goal.querySelector("summary")!);
    expect(goal.querySelectorAll('[data-criterion-evidence-status="verified"]')).toHaveLength(1);
    expect(goal.querySelectorAll('[data-criterion-evidence-status="unknown"]')).toHaveLength(1);
    expect(goal.textContent).toContain("已确认");
    expect(goal.textContent).toContain("其余项目仍待确认");
  });

  test("keeps provider-neutral usage facts with the task evidence", async () => {
    render(
      <ReviewPanel
        projection={createDeliveryReadyFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    const usage = await screen.findByRole("region", { name: "模型使用" });
    expect(within(usage).getByText("14,356 tokens")).toBeTruthy();
    expect(within(usage).getByText("12,480 tokens")).toBeTruthy();
    expect(within(usage).getByText("模型服务复用了 8,064 tokens")).toBeTruthy();
    expect(within(usage).getByText("缓存读取").parentElement?.textContent)
      .toContain("8,064 tokens");
    expect(within(usage).getByText("未从缓存读取").parentElement?.textContent)
      .toContain("4,416 tokens");
    expect(within(usage).getByText("1,876 tokens")).toBeTruthy();
    expect(within(usage).getByText("924 tokens")).toBeTruthy();
    expect(within(usage).getByText("5 次")).toBeTruthy();
    expect(within(usage).getByText("模型请求（不含重试）")).toBeTruthy();
    expect(within(usage).getByText("当前上下文").parentElement?.textContent)
      .toContain("3,164 / 1,000,000 tokens");
    expect(within(usage).getByText("2,800 输入 · 缓存 78.5%")).toBeTruthy();
    expect(within(usage).getByText("4/4 次仅追加历史")).toBeTruthy();
    expect(within(usage).getByText("842 毫秒")).toBeTruthy();
    expect(within(usage).getByText("4,180 毫秒")).toBeTruthy();
    expect(within(usage).getByText("USD 0.003624384")).toBeTruthy();
    expect(within(usage).getByText("依当时模型目录估算")).toBeTruthy();
    expect(within(usage).getAllByText("未报告")).toHaveLength(2);
    await userEvent.click(within(usage).getByText("完整用量与性能"));
    expect(await within(usage).findByText("逐次调用")).toBeTruthy();
    expect(within(usage).getByText("第 5 次 · DeepSeek Flash")).toBeTruthy();
    expect(usage.querySelector("[data-provider-call-evidence]")?.textContent)
      .toContain("输入 2,800 · 缓存读取 2,200 · 输出 364");
    expect(within(usage).getByText("更早的 4 次模型调用未显示在这里。")).toBeTruthy();
    await within(usage).findByText("产品后台调用");
    const auxiliary = usage.querySelector("[data-auxiliary-provider-usage]");
    expect(auxiliary?.textContent).toContain("产品后台调用");
    expect(auxiliary?.textContent).toContain("自动生成任务标题");
    expect(auxiliary?.textContent).toContain("输入 182 · 输出 8 · USD 0.0000642");
    expect(auxiliary?.textContent).toContain("已结算");
  });

  test("explains occurrence-time pricing at both run and call level", async () => {
    const fixture = createDeliveryReadyFixture();
    const call = fixture.usage.providerCallEvidence[0];
    if (call === undefined) throw new Error("Fixture Provider call is missing");
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          usage: {
            ...fixture.usage,
            pricingRateBand: "peak",
            pricingRatedAt: "2026-09-07T01:00:00Z",
            providerCallEvidence: [{
              ...call,
              estimatedCost: "0.0006468",
              estimatedCostCurrency: "USD",
              estimatedCostComplete: true,
              estimatedPricingCatalogRevision: "deepseek-official-usd-2026-08-17-peak-offpeak",
              estimatedPricingSource: "https://api-docs.deepseek.com/quick_start/pricing/",
              estimatedPricingRateBand: "off_peak",
              estimatedPricingRatedAt: "2026-09-07T04:00:00Z",
            }],
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    const usage = await screen.findByRole("region", { name: "模型使用" });
    expect(within(usage).getByText("按调用发生时的高峰费率目录估算")).toBeTruthy();
    await userEvent.click(within(usage).getByText("完整用量与性能"));
    expect(await within(usage).findByText("估算 USD 0.0006468 · 非高峰费率")).toBeTruthy();
  });

  test("shows settled retry history as ordinary product evidence without raw provider codes", async () => {
    const fixture = createDeliveryReadyFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          usage: {
            ...fixture.usage,
            providerRetryAttempts: 1,
            providerRetryScheduledAttempts: 2,
            providerRetryBackoffMillis: "1500",
            providerRetryFailureCodes: ["DEEPSEEK_CONNECT_TIMEOUT", "DEEPSEEK_HTTP_429"],
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    const usage = await screen.findByRole("region", { name: "模型使用" });
    await userEvent.click(within(usage).getByText("完整用量与性能"));
    expect(await within(usage).findByText("已发起 1/2 次")).toBeTruthy();
    expect(usage.textContent).toContain("计划等待 1,500 毫秒 · 模型服务暂不可用、模型服务限流");
    expect(usage.textContent).not.toContain("DEEPSEEK_CONNECT_TIMEOUT");
    expect(usage.textContent).not.toContain("DEEPSEEK_HTTP_429");
  });

  test("shows a still-settling Product call without folding fake zeroes into Run cost", async () => {
    const fixture = createDeliveryReadyFixture();
    const titleUsage = fixture.usage.auxiliaryProviderUsage[0];
    if (titleUsage === undefined) throw new Error("Fixture title usage is missing");
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          usage: {
            ...fixture.usage,
            auxiliaryProviderUsage: [{
              purpose: titleUsage.purpose,
              status: "IN_FLIGHT",
              includedInRunTotals: false,
              modelId: titleUsage.modelId,
              providerCalls: 0,
              settledProviderCalls: 0,
              unsettledProviderCalls: 0,
              inputTokens: "0",
              cacheReadInputTokens: "0",
              cacheWriteInputTokens: "0",
              outputTokens: "0",
              reasoningOutputTokens: "0",
              inputTokensReported: false,
              cacheReadInputTokensReported: false,
              cacheWriteInputTokensReported: false,
              outputTokensReported: false,
              reasoningOutputTokensReported: false,
              terminationKind: "UNOBSERVED",
              failureCode: "",
            }],
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    await userEvent.click(await screen.findByText("完整用量与性能"));
    await screen.findByText("仍在结算");
    const auxiliary = document.querySelector("[data-auxiliary-provider-usage]");
    expect(auxiliary?.textContent).toContain("仍在结算");
    expect(auxiliary?.textContent).toContain("输入 — · 输出 — · 未报告");
    expect(auxiliary?.textContent).not.toContain("输入 0");
  });

  test("never turns incomplete Provider usage into zero-valued summary facts", async () => {
    const fixture = createDeliveryReadyFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          usage: {
            ...fixture.usage,
            inputTokens: "0",
            outputTokens: "0",
            inputTokensReported: false,
            outputTokensReported: false,
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    const usage = await screen.findByRole("region", { name: "模型使用" });
    expect(within(usage).queryByText("0 tokens", { exact: true })).toBeNull();
    expect(within(usage).getByText("执行用量").parentElement?.textContent)
      .toContain("未报告");
    expect(within(usage).getByText("模型输入缓存").parentElement?.textContent)
      .toContain("未报告");
  });

  test("shows settled token subtotals when a later Provider call is unresolved", async () => {
    const fixture = createDeliveryReadyFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          usage: {
            ...fixture.usage,
            inputTokens: "489408",
            outputTokens: "5726",
            inputTokensReported: false,
            outputTokensReported: false,
            unsettledProviderCalls: 1,
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    const usage = await screen.findByRole("region", { name: "模型使用" });
    expect(within(usage).getByText("至少 495,134 tokens")).toBeTruthy();
    expect(within(usage).getByText("输入").parentElement?.textContent)
      .toContain("至少 489,408 tokens");
    expect(within(usage).getByText("输出").parentElement?.textContent)
      .toContain("至少 5,726 tokens");
    expect(within(usage).getByText("1 次调用的用量尚无法确认。")).toBeTruthy();
  });

  test("shows content-free Provider termination evidence for an unsettled request", async () => {
    const fixture = createDeliveryReadyFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          usage: {
            ...fixture.usage,
            latestCallSettled: false,
            latestCallTerminationKind: "MODEL_OUTCOME_UNKNOWN",
            latestCallFailureCode: "provider.stream.timeout",
            latestCallEmittedEvent: true,
            latestCallProviderResponseObserved: true,
            latestCallCancellationRequested: false,
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    const usage = await screen.findByRole("region", { name: "模型使用" });
    expect(within(usage).getByText("最近一次请求").parentElement?.textContent)
      .toContain("模型服务结果未知 · provider.stream.timeout · 已收到流事件");
  });

  test("organizes review around product concepts without nested technical navigation", async () => {
    const fixture = createWorkbenchFixture();
    const onTabChange = vi.fn();
    const view = render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={onTabChange}
      />,
    );

    const primary = screen.getByRole("tablist", { name: "审查区" });
    expect(within(primary).getAllByRole("tab")).toHaveLength(4);
    expect(within(primary).queryByRole("tab", { name: /方案/u })).toBeNull();
    expect(within(primary).getByRole("tab", { name: /变更/u })
      .getAttribute("data-tab-value")).toBe("changes");
    expect(within(primary).getByRole("tab", { name: "文件" })).toBeTruthy();
    expect(within(primary).getByRole("tab", { name: /检查/u })
      .getAttribute("data-tab-value")).toBe("verification");
    expect(within(primary).getByRole("tab", { name: /详情/u })).toBeTruthy();

    expect(screen.queryByRole("tablist", { name: "变更视图" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "src/main/java/OrderService.java" }));
    expect(onTabChange).toHaveBeenLastCalledWith("diff");

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={onTabChange}
      />,
    );
    await userEvent.click(screen.getByRole("button", { name: "返回变更列表" }));
    expect(onTabChange).toHaveBeenLastCalledWith("changes");

    await userEvent.click(screen.getByRole("tab", { name: /检查/u }));
    expect(onTabChange).toHaveBeenLastCalledWith("verification");

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={onTabChange}
      />,
    );
    expect(screen.queryByRole("tablist", { name: "检查视图" })).toBeNull();

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="evidence"
        onTabChange={onTabChange}
      />,
    );
    const evidence = screen.getByRole("tablist", { name: "任务详情" });
    expect(within(evidence).getAllByRole("tab")).toHaveLength(2);
    expect(within(evidence).getByRole("tab", { name: "运行记录" })).toBeTruthy();
    expect(within(evidence).getByRole("tab", { name: /输出/u })).toBeTruthy();

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="output"
        onTabChange={onTabChange}
      />,
    );
    expect(screen.getByText("17 项通过 · 1 项失败", { exact: true })).toBeTruthy();
    expect(screen.queryByText("17 passed · 1 failed", { exact: true })).toBeNull();
  });

  test("promotes an exact file selection from Review overview into focused Diff navigation", async () => {
    const fixture = createWorkbenchFixture();
    const onOpenReview = vi.fn();
    const onTabChange = vi.fn();
    render(
      <ReviewPanel
        presentation="sheet"
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onOpenReview={onOpenReview}
        tab="changes"
        onTabChange={onTabChange}
      />,
    );

    await userEvent.click(screen.getByRole("button", {
      name: "src/test/java/OrderServiceTest.java",
    }));

    expect(onOpenReview).toHaveBeenCalledWith("src/test/java/OrderServiceTest.java");
    expect(onTabChange).not.toHaveBeenCalledWith("diff");
    expect(screen.queryByRole("button", { name: "返回变更列表" })).toBeNull();
  });

  test("opens focused Diff review on the exact file selected in the overview", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        presentation="workspace"
        projection={fixture}
        initialSelectedPath="src/test/java/OrderServiceTest.java"
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByRole("button", {
      name: "src/test/java/OrderServiceTest.java",
    }).getAttribute("aria-current")).toBe("true");
  });

  test("presents no-change tasks as needing no checks without internal verification noise", () => {
    render(
      <ReviewPanel
        projection={createEmptyWorkbenchFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByText("无需检查", { exact: true })).toBeTruthy();
    expect(screen.getByText("未改文件", { exact: true })).toBeTruthy();
    expect(screen.getByText("本次任务没有修改项目文件，因此交付不需要检查。", { exact: true })).toBeTruthy();
    expect(screen.queryByText("尚未检查")).toBeNull();
    expect(screen.queryByText("关系")).toBeNull();
    expect(screen.queryByText("证据不完整")).toBeNull();
  });

  test("shows checks that actually ran even when the task changed no files", () => {
    const fixture = createEmptyWorkbenchFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          verification: {
            ...fixture.verification,
            status: "passed",
            attempts: [{
              toolCallId: "check-no-change",
              command: "mvn test",
              commandTruncated: false,
              outcome: "passed",
              exitCode: 0,
              durationMillis: 250,
              kind: "MAVEN",
              commandDigest: "a".repeat(64),
              reasonCode: "VERIFICATION_ACCEPTED",
              authoritativeExplanation: "Maven test lifecycle completed",
              artifacts: [],
            }],
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
      />,
    );

    const verification = within(screen.getByRole("tabpanel"));
    expect(verification.getByText("检查已通过", { exact: true })).toBeTruthy();
    expect(verification.getByText("未改文件", { exact: true })).toBeTruthy();
    expect(verification.getByText(
      "本次任务没有修改项目文件；实际运行的检查已通过，记录保留在下方。",
      { exact: true },
    )).toBeTruthy();
    expect(verification.getByText("mvn test", { exact: true })).toBeTruthy();
    expect(verification.getByText("已通过", { exact: true })).toBeTruthy();
  });

  test("gives dedicated review a persistent changed-file rail and focused Diff", async () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        presentation="workspace"
        projection={fixture}
        onCreateComment={vi.fn()}
        draftComments={[{
          type: "review-comment",
          id: "review-comment-1",
          label: "src/main/java/OrderService.java:新文件第 129 行",
          runId: "run-1",
          patchDigest: "c".repeat(64),
          file: "src/main/java/OrderService.java",
          side: "new",
          line: 129,
          text: "保留同一条结算路径",
        }]}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    const files = screen.getByRole("complementary", { name: "变更文件" });
    expect(within(files).getAllByRole("button")).toHaveLength(2);
    expect(within(files).getByLabelText("1 条待发送意见")).toBeTruthy();
    expect(within(files).getByRole("button", { name: /OrderService\.java/u }).getAttribute("aria-current"))
      .toBe("true");
    await userEvent.click(within(files).getByRole("button", { name: /OrderServiceTest\.java/u }));
    expect(within(files).getByRole("button", { name: /OrderServiceTest\.java/u }).getAttribute("aria-current"))
      .toBe("true");
    expect(screen.getByText(/preservesOrderIdentityAcrossRetry/u)).toBeTruthy();
  });

  test("presents Java-authoritative task completion separately from checks", async () => {
    const fixture = createWorkbenchFixture();
    const onTabChange = vi.fn();
    const onRequestChecks = vi.fn();
    const view = render(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
            ? {
                ...session,
                phase: "completed" as const,
                taskOutcome: "changes-ready" as const,
                workThreadState: "ready-for-review" as const,
              }
            : session),
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={onTabChange}
        onRequestChecks={onRequestChecks}
      />,
    );

    const result = screen.getByRole("region", { name: "任务结果" });
    expect(result.getAttribute("data-task-completion")).toBe("changes-ready");
    expect(result.getAttribute("data-completion-readiness")).toBe("needs-checks");
    expect(screen.queryByRole("button", { name: /检查对应较早的项目状态/u })).toBeNull();
    expect(screen.getByText("最新改动尚未验证", { exact: true })).toBeTruthy();
    expect(screen.getByText("2 个文件 · +24 −7", { exact: true })).toBeTruthy();
    expect(screen.getByText("检查：待重新验证", { exact: true })).toBeTruthy();
    expect(result.querySelector('[data-completion-check-status="partial"]')).toBeTruthy();
    const goal = result.querySelector("[data-review-task-goal]") as HTMLDetailsElement;
    expect(goal.textContent).toContain(fixture.taskBrief.objective);
    expect(goal.textContent).toContain("2 项成功标准");
    expect(goal.open).toBe(false);
    await userEvent.click(goal.querySelector("summary")!);
    expect(goal.open).toBe(true);
    expect(goal.textContent).toContain(fixture.taskBrief.successCriteria[0]!.text);
    expect(goal.textContent).toContain(fixture.taskBrief.constraints[0]!.text);
    expect(goal.querySelectorAll('[data-criterion-evidence-status="unknown"]')).toHaveLength(2);
    expect(goal.textContent).toContain("尚待确认");
    expect(goal.textContent).toContain("这些标准会在任务完成时逐项确认");
    expect(within(result).queryByRole("button", { name: "审查变更" })).toBeNull();

    await userEvent.click(screen.getByRole("tab", { name: /检查/u }));
    expect(onTabChange).toHaveBeenLastCalledWith("verification");
    view.rerender(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
            ? {
                ...session,
                phase: "completed" as const,
                taskOutcome: "changes-ready" as const,
                workThreadState: "ready-for-review" as const,
              }
            : session),
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={onTabChange}
        onRequestChecks={onRequestChecks}
      />,
    );
    await userEvent.click(screen.getByRole("button", { name: "审查变更" }));
    expect(onTabChange).toHaveBeenLastCalledWith("changes");
    await userEvent.click(screen.getByRole("button", { name: "准备提交" }));
    expect(onRequestChecks).toHaveBeenCalledOnce();

    view.rerender(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
            ? {
                ...session,
                phase: "completed" as const,
                taskOutcome: "changes-ready" as const,
                workThreadState: "ready-for-review" as const,
              }
            : session),
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={onTabChange}
        onRequestChecks={onRequestChecks}
      />,
    );
    expect(within(screen.getByRole("region", { name: "任务结果" }))
      .queryByRole("button", { name: "审查变更" })).toBeNull();
    expect(screen.getByRole("button", { name: "返回变更列表" })).toBeTruthy();
  });

  test("keeps interrupted workspace changes reviewable and resumes only through recovery", async () => {
    const fixture = createInterruptedChangesFixture();
    const selectedSession = fixture.sessions.find((session) =>
      session.id === fixture.selectedSessionId)!;
    const onReconcile = vi.fn();
    const onTabChange = vi.fn();
    render(
      <ReviewPanel
        presentation="sheet"
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onReconcile={onReconcile}
        tab="changes"
        onTabChange={onTabChange}
      />,
    );

    const result = screen.getByRole("region", { name: "任务结果" });
    expect(result.getAttribute("data-task-completion")).toBe("incomplete");
    expect(result.getAttribute("data-completion-readiness")).toBe("interrupted");
    expect(within(result).getByText("任务中断，已保留变更")).toBeTruthy();
    expect(within(result).getByText("2 个文件 · +24 −7", { exact: true })).toBeTruthy();
    expect(within(result).queryByRole("button", { name: "提交变更" })).toBeNull();
    expect(within(result).queryByRole("button", { name: "审查变更" })).toBeNull();
    await userEvent.click(within(result).getByRole("button", { name: "继续任务" }));
    expect(onReconcile).toHaveBeenCalledWith(`recovery-required:${selectedSession.id}`);
  });

  test("shows one shared pending state while safe recovery crosses the Host boundary", () => {
    const fixture = createInterruptedChangesFixture();
    render(
      <ReviewPanel
        presentation="sheet"
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onReconcile={vi.fn()}
        reconcilingRowId="recovery-required:session-current"
        tab="changes"
        onTabChange={vi.fn()}
      />,
    );

    const result = screen.getByRole("region", { name: "任务结果" });
    const recovery = within(result).getByRole("button", { name: "正在继续" });
    expect((recovery as HTMLButtonElement).disabled).toBe(true);
  });

  test("marks changes ready only when current complete check evidence covers them", () => {
    const fixture = createWorkbenchFixture();
    const completedSessions = fixture.sessions.map((session) => session.id === fixture.selectedSessionId
      ? {
          ...session,
          phase: "completed" as const,
          taskOutcome: "changes-ready" as const,
          workThreadState: "ready-for-review" as const,
        }
      : session);
    const view = render(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          sessions: completedSessions,
          verification: {
            ...fixture.verification,
            status: "passed",
            relation: "CURRENT",
            scopeComplete: true,
            evidenceComplete: true,
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={vi.fn()}
      />,
    );

    let result = screen.getByRole("region", { name: "任务结果" });
    expect(result.getAttribute("data-completion-readiness")).toBe("ready");
    expect(screen.getByText("检查已通过，变更可以审查", { exact: true })).toBeTruthy();
    expect(result.querySelector('[data-completion-check-status="passed"]')).toBeTruthy();

    view.rerender(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          sessions: completedSessions,
          verification: {
            ...fixture.verification,
            status: "failed",
            relation: "CURRENT",
            scopeComplete: true,
            evidenceComplete: true,
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={vi.fn()}
      />,
    );
    result = screen.getByRole("region", { name: "任务结果" });
    expect(result.getAttribute("data-completion-readiness")).toBe("blocked");
    expect(screen.getByText("检查未通过", { exact: true })).toBeTruthy();
    expect(screen.getByText("检查：未通过", { exact: true })).toBeTruthy();
  });

  test("does not offer a duplicate recheck while authoritative verification is running", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
            ? { ...session, taskOutcome: "changes-ready" as const }
            : session),
          verification: {
            ...fixture.verification,
            status: "running",
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={vi.fn()}
        onRequestChecks={vi.fn()}
      />,
    );

    expect(screen.getByText("变更已完成，正在检查", { exact: true })).toBeTruthy();
    expect(screen.getByText("检查：检查中", { exact: true })).toBeTruthy();
    expect(screen.queryByText(/变更后已失效/u)).toBeNull();
    expect(screen.queryByRole("button", { name: "准备提交" })).toBeNull();
  });

  test("treats answered outcomes as successful no-change results", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          changes: [],
          sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
            ? {
                ...session,
                phase: "answered" as const,
                taskOutcome: "answered" as const,
                workThreadState: "done" as const,
              }
            : session),
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByText("已回答", { exact: true })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "审查变更" })).toBeNull();
  });

  test("keeps checks run by an answered no-change task visible without offering delivery", async () => {
    const fixture = createWorkbenchFixture();
    const onTabChange = vi.fn();
    render(
      <ReviewPanel
        presentation="sheet"
        projection={{
          ...fixture,
          changes: [],
          sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
            ? {
                ...session,
                phase: "answered" as const,
                taskOutcome: "answered" as const,
                workThreadState: "done" as const,
              }
            : session),
          verification: {
            ...fixture.verification,
            status: "passed",
            required: false,
            relation: "NONE",
            scopeComplete: false,
            evidenceComplete: true,
            attempts: [{
              toolCallId: "check-no-change",
              command: "./mvnw test",
              commandTruncated: false,
              outcome: "passed" as const,
              exitCode: 0,
              durationMillis: 1200,
              kind: "MAVEN",
              commandDigest: "d".repeat(64),
              reasonCode: "VALIDATION_PASSED",
              authoritativeExplanation: "Validation passed",
              artifacts: [],
            }],
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={onTabChange}
      />,
    );

    const result = screen.getByRole("region", { name: "任务结果" });
    expect(result.getAttribute("data-completion-readiness")).toBe("ready");
    expect(within(result).getByText("检查：已通过", { exact: true })).toBeTruthy();
    expect(screen.getByRole("tab", { name: /检查.*已通过/u })).toBeTruthy();
    expect(screen.queryByText(/需补充检查/u)).toBeNull();
    expect(screen.queryByRole("button", { name: "准备提交" })).toBeNull();
    expect(screen.queryByRole("button", { name: "审查变更" })).toBeNull();

    await userEvent.click(within(result).getByRole("button", { name: "查看运行记录" }));
    expect(onTabChange).toHaveBeenCalledWith("verification");
  });

  test("binds a written review comment to the exact selected diff range", async () => {
    const onCreateComment = vi.fn();
    render(
      <ReviewPanel
        projection={createWorkbenchFixture()}
        onCreateComment={onCreateComment}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "选择测试范围" }));
    const input = screen.getByRole("textbox", {
      name: "对新文件第 129–131 行的审查意见",
    });
    await userEvent.type(input, "这里必须保留同一条结算路径");
    for (const composition of [{ isComposing: true }, { keyCode: 229 }]) {
      fireEvent.keyDown(input, { key: "Escape", ...composition });
      fireEvent.keyDown(input, { key: "Enter", ctrlKey: true, ...composition });
      expect(screen.getByRole("textbox", { name: "对新文件第 129–131 行的审查意见" })).toBe(input);
      expect((input as HTMLTextAreaElement).value).toBe("这里必须保留同一条结算路径");
      expect(onCreateComment).not.toHaveBeenCalled();
    }
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    expect(onCreateComment).toHaveBeenCalledTimes(1);
    expect(onCreateComment).toHaveBeenCalledWith(expect.objectContaining({
      type: "review-comment",
      label: "src/main/java/OrderService.java:新文件第 129–131 行",
      runId: "run-1",
      patchDigest: "c".repeat(64),
      file: "src/main/java/OrderService.java",
      side: "new",
      line: 129,
      endSide: "new",
      endLine: 131,
      text: "这里必须保留同一条结算路径",
    }));
    expect(screen.queryByRole("textbox", {
      name: "对新文件第 129–131 行的审查意见",
    })).toBeNull();
  });

  test("renders concrete authoritative check occurrences without inventing sub-checks", () => {
    render(
      <ReviewPanel
        projection={createWorkbenchFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
      />,
    );

    const verification = within(screen.getByRole("tabpanel", { name: "检查 · 待重新验证" }));
    expect(verification.getByText("最新改动尚未验证", { exact: true })).toBeTruthy();
    expect(verification.getByText("文件在上次检查后又发生了变化，之前的结果已过期。", { exact: true })).toBeTruthy();
    expect(verification.getByText("Maven", { exact: true })).toBeTruthy();
    expect(verification.getByText("检查记录", { exact: true })).toBeTruthy();
    expect(verification.queryByText("关系", { exact: true })).toBeNull();
    expect(verification.queryByText("范围", { exact: true })).toBeNull();
    expect(verification.queryByText("证据", { exact: true })).toBeNull();
    expect(verification.getByText(/OrderServiceTest/u)).toBeTruthy();
    expect(verification.getByText("未通过", { exact: true })).toBeTruthy();
    expect(verification.getByText(/退出码 1/u)).toBeTruthy();
    expect(verification.getByRole("button", { name: "查看输出" })).toBeTruthy();
    expect(verification.queryByText("集成测试环境不可用")).toBeNull();
    expect(screen.getByRole("tab", { name: "检查 · 待重新验证" })
      .querySelector("[data-tab-status]")?.getAttribute("data-tab-status"))
      .toBe("warning");
  });

  test("keeps an insufficient check visible and explains why it cannot prove delivery", () => {
    const fixture = createWorkbenchFixture();
    const priorAttempt = fixture.verification.attempts[0]!;
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          verification: {
            ...fixture.verification,
            relation: "NONE",
            kind: "NONE",
            commandDigest: "",
            workspaceDigest: "",
            scopeComplete: false,
            attempts: [{
              ...priorAttempt,
              command: "mvn test --fail-never",
              outcome: "not-accepted",
              exitCode: 0,
              reasonCode: "VALIDATION_FAILURE_IGNORED",
              authoritativeExplanation: "Maven fail-never mode cannot establish that validation succeeded",
              artifacts: [],
            }],
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
      />,
    );

    const verification = within(screen.getByRole("tabpanel"));
    expect(verification.getByText("覆盖不足", { exact: true })).toBeTruthy();
    expect(verification.getByText("mvn test --fail-never", { exact: true })).toBeTruthy();
    expect(verification.getByText("退出码 0", { exact: false })).toBeTruthy();
    expect(verification.getByText(
      "这个命令会忽略构建失败，因此成功退出不能作为通过依据。",
      { exact: true },
    )).toBeTruthy();
  });

  test("localizes verification durations with the active product locale", () => {
    render(
      <ReviewPanel
        projection={createDeliveryReadyFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
      />,
    );

    const verification = within(screen.getByRole("tabpanel", { name: "检查 · 已通过" }));
    expect(verification.getByText(/5\.1 秒/u)).toBeTruthy();
    expect(verification.queryByText("5.1 s", { exact: true })).toBeNull();
  });

  test("offers explicit Review attention without turning an idle Verification tab into a warning", async () => {
    const onTabChange = vi.fn();
    const view = render(
      <ReviewPanel
        projection={createWorkbenchFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={onTabChange}
      />,
    );

    const attention = screen.getByRole("button", { name: /检查对应较早的项目状态/u });
    await userEvent.click(attention);
    expect(onTabChange).toHaveBeenLastCalledWith("verification");

    view.rerender(
      <ReviewPanel
        projection={createEmptyWorkbenchFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="changes"
        onTabChange={onTabChange}
      />,
    );
    expect(screen.queryByRole("button", { name: /查看检查结果/u })).toBeNull();
    expect(screen.getByRole("tab", { name: "检查" }).querySelector("[data-tab-status]"))
      .toBeNull();
  });

  test("routes an unresolved outcome to recovery evidence and keeps verification subordinate", async () => {
    const baseFixture = createUnknownDiagnosticFixture();
    const fixture = {
      ...baseFixture,
      committedRows: baseFixture.committedRows.map((row) =>
        row.kind === "unknown"
          ? {
              ...row,
              titleCopy: { key: "runtime.failure.commandTimeoutUnknown" },
              explanationCopy: { key: "runtime.failure.commandTimeoutUnknown.detail" },
              diagnosticCode: "code.command-timeout-outcome-unknown",
            }
          : row,
      ),
    };
    const onTabChange = vi.fn();
    const onReconcile = vi.fn();
    const view = render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onReconcile={onReconcile}
        tab="changes"
        onTabChange={onTabChange}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: /查看详情/u }));
    expect(onTabChange).toHaveBeenLastCalledWith("evidence");

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onReconcile={onReconcile}
        tab="evidence"
        onTabChange={onTabChange}
      />,
    );
    expect(screen.getByRole("heading", { name: "等待命令结果超时" })).toBeTruthy();
    expect(screen.getByText("不会自动重试", { exact: true })).toBeTruthy();
    expect(screen.getByText(
      "尚未确认命令是否停止，以及是否已产生外部影响。为避免重复执行，请先检查运行状态、当前改动和输出，再决定是否继续。",
      { exact: true },
    )).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "继续任务" }));
    expect(onReconcile).toHaveBeenCalledWith("recovery-required:session-unknown");

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={onTabChange}
      />,
    );
    expect(screen.getByText("等待恢复", { exact: true })).toBeTruthy();
    expect(screen.getByText(/检查无法确认仍待反馈的外部操作结果/u)).toBeTruthy();
    expect(screen.queryByText("无需检查")).toBeNull();
    expect(screen.queryByText("范围")).toBeNull();
  });

  test("presents unadmitted check history as incomplete coverage, never as a failed task", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          verification: {
            ...fixture.verification,
            status: "unverified",
            reasonCode: "code.verification-required",
            relation: "NONE",
            kind: "NONE",
            evidenceComplete: true,
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByRole("button", { name: /检查结果尚不完整/u })).toBeTruthy();
    expect(screen.getByRole("tab", { name: "检查" })
      .querySelector("[data-tab-status]")).toBeNull();
    expect(screen.queryByText("检查未通过，需要处理后再交付")).toBeNull();
    expect(screen.getByText("需要补充检查", { exact: true })).toBeTruthy();
    expect(screen.getByText("现有结果没有覆盖全部当前变更，补充检查后才能交付。", { exact: true })).toBeTruthy();
  });

  test("uses the not-checked copy only when no check history exists", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          verification: {
            ...fixture.verification,
            status: "unverified",
            reasonCode: "code.verification-required",
            relation: "NONE",
            kind: "NONE",
            evidenceComplete: true,
            attempts: [],
          },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByText("尚未检查当前变更", { exact: true })).toBeTruthy();
    expect(screen.getByText("当前改动还没有检查结果。可以先审查；提交前会提示运行检查。", { exact: true })).toBeTruthy();
  });

  test("does not present ordinary active work as checks already running", () => {
    const fixture = createRunningWorkbenchFixture();
    render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="verification"
        onTabChange={vi.fn()}
        onRequestChecks={vi.fn()}
      />,
    );

    expect(screen.getByText("任务仍在进行", { exact: true })).toBeTruthy();
    expect(screen.getByText("当前工作完成后，这里会显示与最新改动对应的检查结果。", { exact: true })).toBeTruthy();
    expect(screen.getByText("进行中", { exact: true })).toBeTruthy();
    expect(screen.queryByText("正在检查当前变更", { exact: true })).toBeNull();
    expect(screen.queryByRole("button", { name: "准备提交" })).toBeNull();
  });

  test.each(["absent", "same-content"])("does not carry comments between files with shared digest %s", async (digest) => {
    const fixture = createWorkbenchFixture();
    const projection = { ...fixture, changes: fixture.changes.map((change) => ({ ...change, digest })) };
    render(<ReviewPanel projection={projection} onCreateComment={vi.fn()} onReadArtifactPage={vi.fn()}
      tab="diff" onTabChange={vi.fn()} />);
    await userEvent.click(screen.getByRole("button", { name: "选择测试范围" }));
    await userEvent.type(screen.getByRole("textbox", { name: "对新文件第 129–131 行的审查意见" }), "Only belongs to A");
    await userEvent.click(screen.getByRole("button", { name: "下一个文件" }));
    expect(screen.queryByRole("textbox", { name: "对新文件第 129–131 行的审查意见" })).toBeNull();
    expect(screen.queryByText("Only belongs to A")).toBeNull();
  });

  test("navigates changed files from both Diff controls and the Files list", async () => {
    const fixture = createWorkbenchFixture();
    const onTabChange = vi.fn();
    const view = render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={onTabChange}
      />,
    );

    const previous = screen.getByRole("button", { name: "上一个文件" }) as HTMLButtonElement;
    const next = screen.getByRole("button", { name: "下一个文件" }) as HTMLButtonElement;
    expect(previous.disabled).toBe(true);
    expect(next.disabled).toBe(false);
    await userEvent.click(next);
    // A file is the identity boundary for Diff-local selection, comments, and
    // native-action state. Re-query after the intentional keyed remount.
    expect((screen.getByRole("button", { name: "上一个文件" }) as HTMLButtonElement).disabled)
      .toBe(false);
    expect((screen.getByRole("button", { name: "下一个文件" }) as HTMLButtonElement).disabled)
      .toBe(true);
    expect(screen.getAllByText("src/test/java/OrderServiceTest.java").length).toBeGreaterThan(0);

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="files"
        onTabChange={onTabChange}
      />,
    );
    await userEvent.click(screen.getByRole("button", {
      name: "src/main/java/OrderService.java",
    }));
    expect(onTabChange).toHaveBeenLastCalledWith("diff");
  });

  test("registers keyboard review navigation and exposes exact file progress", async () => {
    const fixture = createWorkbenchFixture();
    const registry = new CommandRegistry();
    render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
        presentation="workspace"
        commandRegistry={registry}
      />,
    );

    expect(screen.getByLabelText("第 1 个文件，共 2 个").textContent).toBe("1 / 2");
    await waitFor(() => expect(registry.isEnabled("review.nextFile")).toBe(true));
    expect(registry.isEnabled("review.previousFile")).toBe(false);
    expect(registry.list().find((command) => command.id === "review.nextFile")?.shortcut)
      .toBe("Mod+Shift+]");

    expect(await registry.execute("review.nextFile")).toBe(true);
    await waitFor(() => {
      expect(screen.getByLabelText("第 2 个文件，共 2 个").textContent).toBe("2 / 2");
    });
    expect(registry.isEnabled("review.previousFile")).toBe(true);
    expect(registry.isEnabled("review.nextFile")).toBe(false);
  });

  test("offers Desktop-only, localized open and reveal actions for a reviewed file", async () => {
    const onRevealPath = vi.fn(async () => undefined);
    const onOpenExternalEditor = vi.fn(async () => undefined);
    const fixture = createWorkbenchFixture();
    const view = render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onRevealPath={onRevealPath}
        onOpenExternalEditor={onOpenExternalEditor}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    await userEvent.click(screen.getByRole("button", {
      name: "在文件管理器中定位 src/main/java/OrderService.java",
    }));
    expect(onRevealPath).toHaveBeenCalledWith("src/main/java/OrderService.java");
    expect(await screen.findByText("已在文件管理器中定位。")).toBeTruthy();

    await userEvent.click(screen.getByRole("button", {
      name: "打开 src/main/java/OrderService.java",
    }));
    expect(onOpenExternalEditor).toHaveBeenCalledWith("src/main/java/OrderService.java");
    expect(await screen.findByText("已交给系统默认应用。")).toBeTruthy();

    view.rerender(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );
    expect(screen.queryByRole("button", {
      name: "在文件管理器中定位 src/main/java/OrderService.java",
    })).toBeNull();
    expect(screen.queryByRole("button", {
      name: "打开 src/main/java/OrderService.java",
    })).toBeNull();
  });

  test("keeps a safe, actionable failure inside Review when Desktop rejects a path", async () => {
    render(
      <ReviewPanel
        projection={createWorkbenchFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onRevealPath={vi.fn(async () => {
          throw new Error("文件路径无效。");
        })}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    await userEvent.click(screen.getByRole("button", {
      name: "在文件管理器中定位 src/main/java/OrderService.java",
    }));
    const status = await screen.findByRole("status");
    expect(status.textContent).toContain("无法安全定位这个文件。");
    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText("文件路径无效。")).toBeNull();
  });

  test("localizes a client-owned Diff hydration failure instead of leaking developer copy", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          changes: [{
            ...fixture.changes[0]!,
            patch: "",
            patchAvailable: false,
            patchUnavailableReason: "",
            patchUnavailableReasonCopy: { key: "review.diff.hydrationFailed" },
          }],
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByText("差异详情未能通过完整性核对，请重新加载任务后再试。")).toBeTruthy();
    expect(screen.queryByText(/could not be hydrated/u)).toBeNull();
  });

  test("hydrates only the selected Diff artifact while file navigation stays available", async () => {
    const fixture = createWorkbenchFixture();
    const first = fixture.changes[0]!;
    const second = fixture.changes[1]!;
    let resolveFirst!: (patch: string) => void;
    const firstPatch = new Promise<string>((resolve) => { resolveFirst = resolve; });
    const onReadDiffPatch = vi.fn((artifact: ArtifactRef) =>
      artifact.uri.endsWith("1") ? firstPatch : Promise.resolve(second.patch));
    render(
      <ReviewPanel
        presentation="workspace"
        projection={{
          ...fixture,
          changes: [first, second].map((change, index) => ({
            ...change,
            patch: "",
            patchArtifact: {
              uri: `artifact://${"a".repeat(31)}${index + 1}`,
              label: change.path,
              mediaType: "text/x-diff",
              bytes: change.patch.length,
              digest: `${index + 1}`.repeat(64),
              stream: "diff" as const,
            },
          })),
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        onReadDiffPatch={onReadDiffPatch}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    await waitFor(() => expect(onReadDiffPatch).toHaveBeenCalledTimes(1));
    expect(onReadDiffPatch.mock.calls[0]?.[0].label).toBe(first.path);
    expect(screen.getByText(`正在载入 ${first.path} 的变更…`)).toBeTruthy();
    expect(screen.getByRole("button", { name: "下一个文件" })).toBeTruthy();

    resolveFirst(first.patch);
    await waitFor(() => expect(screen.getByText((content) =>
      content.includes("RetryContext.forOrder(orderId)"))).toBeTruthy());
    await userEvent.click(screen.getByRole("button", { name: "下一个文件" }));
    await waitFor(() => expect(onReadDiffPatch).toHaveBeenCalledTimes(2));
    expect(onReadDiffPatch.mock.calls[1]?.[0].label).toBe(second.path);
    await waitFor(() => expect(screen.getByText((content) =>
      content.includes("preservesOrderIdentityAcrossRetry"))).toBeTruthy());
  });

  test("shows a localized Diff explanation and keeps exact diagnostics out of the DOM", () => {
    const fixture = createWorkbenchFixture();
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          changes: [{
            ...fixture.changes[0]!,
            patch: "",
            patchAvailable: false,
            patchUnavailableReasonCode: "code.diff-line-budget-exceeded",
            patchUnavailableReason: "File exceeds the bounded line-diff budget",
            patchUnavailableReasonCopy: { key: "review.diff.reason.lineBudgetExceeded" },
          }],
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={vi.fn()}
        tab="diff"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.getByText("这个文件过大，暂时无法显示完整差异；文件版本仍然保留。")).toBeTruthy();
    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/code\.diff-line-budget-exceeded/u)).toBeNull();
    expect(screen.queryByText(/File exceeds the bounded line-diff budget/u)).toBeNull();
  });

  test("explains unavailable evidence and retries without displaying stale bytes", async () => {
    const fixture = createWorkbenchFixture();
    const artifact = fixture.verification.artifacts[0];
    if (artifact === undefined) throw new Error("fixture artifact missing");
    const readArtifactPage = vi.fn()
      .mockRejectedValueOnce(new AppRemoteError(
        null,
        -32_003,
        "protocol.artifact-not-found",
        "Restart-safe artifact is no longer available",
      ))
      .mockResolvedValueOnce({
        page: {
          fetchedOffset: 0,
          fetchedEndOffset: artifact.bytes ?? 0,
          displayStartOffset: 0,
          displayEndOffset: artifact.bytes ?? 0,
          pendingUtf8Bytes: 0,
          format: "UTF8" as const,
          content: "RECONCILED EVIDENCE",
          endOfArtifact: true,
        },
        state: INITIAL_ARTIFACT_DECODE_STATE,
      });
    render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={readArtifactPage}
        tab="evidence"
        onTabChange={vi.fn()}
      />,
    );

    await userEvent.click(await screen.findByRole("button", { name: /完整命令输出/u }));
    expect(await screen.findByText("当前无法打开这项内容")).toBeTruthy();
    expect(screen.getByText("这项内容已不可用。")).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "重新核对" }));
    expect(await screen.findByText("RECONCILED EVIDENCE")).toBeTruthy();
    expect(readArtifactPage).toHaveBeenCalledTimes(2);
  });

  test("opens a bounded page supplied through the Java App Protocol action", async () => {
    const readArtifactPage = vi.fn(async (
      artifact: ArtifactRef,
      offset: number,
      _state: ArtifactDecodeState,
    ) => ({
      page: {
        fetchedOffset: offset,
        fetchedEndOffset: artifact.bytes ?? 0,
        displayStartOffset: offset,
        displayEndOffset: artifact.bytes ?? 0,
        pendingUtf8Bytes: 0,
        format: "UTF8" as const,
        content: "BUILD SUCCESS\n17 tests passed",
        endOfArtifact: true,
      },
      state: INITIAL_ARTIFACT_DECODE_STATE,
    }));
    render(
      <ReviewPanel
        projection={createWorkbenchFixture()}
        onCreateComment={vi.fn()}
        onReadArtifactPage={readArtifactPage}
        tab="output"
        onTabChange={vi.fn()}
      />,
    );

    await userEvent.click(await screen.findByRole("button", { name: /完整命令输出/u }));
    expect(await screen.findByText(/BUILD SUCCESS/u)).toBeTruthy();
    expect(screen.getByText("文本（UTF-8）")).toBeTruthy();
    expect(readArtifactPage).toHaveBeenCalledWith(
      expect.objectContaining({ stream: "stdout" }),
      0,
      INITIAL_ARTIFACT_DECODE_STATE,
    );
  });

  test("shows full output from an ordinary settled command without classifying it as verification", async () => {
    const fixture = createWorkbenchFixture();
    const artifact: ArtifactRef = {
      uri: `artifact://${"f".repeat(32)}`,
      label: "ordinary command output",
      mediaType: "text/plain; charset=utf-8",
      bytes: 96,
      digest: "e".repeat(64),
      stream: "stdout",
      toolCallId: "ordinary-command",
      truncated: false,
    };
    const readArtifactPage = vi.fn(async () => ({
      page: {
        fetchedOffset: 0,
        fetchedEndOffset: 96,
        displayStartOffset: 0,
        displayEndOffset: 96,
        pendingUtf8Bytes: 0,
        format: "UTF8" as const,
        content: "ORDINARY COMMAND FULL OUTPUT",
        endOfArtifact: true,
      },
      state: INITIAL_ARTIFACT_DECODE_STATE,
    }));
    render(
      <ReviewPanel
        projection={{
          ...fixture,
          runArtifacts: { runId: "run-ordinary", artifacts: [artifact] },
          committedRows: [...fixture.committedRows, {
            id: "work:ordinary-command",
            kind: "work-group" as const,
            sessionId: fixture.selectedSessionId,
            runId: "run-ordinary",
            occurredAt: "2026-08-26T08:00:00Z",
            label: "run_command",
            status: "complete" as const,
            operations: [{
              id: "ordinary-command",
              kind: "other" as const,
              label: "run_command",
              primaryPath: "bun test causal-output",
              summary: "",
              status: "failure" as const,
              smallFacts: [],
              artifactRefs: [artifact],
            }],
          }],
          verification: {
            ...fixture.verification,
            status: "idle",
            required: false,
            artifacts: [],
            attempts: [],
          },
        }}
        outputArtifacts={[artifact]}
        onCreateComment={vi.fn()}
        onReadArtifactPage={readArtifactPage}
        tab="output"
        onTabChange={vi.fn()}
      />,
    );

    expect(screen.queryByText("暂无命令输出")).toBeNull();
    expect(screen.getByText("bun test causal-output", { exact: true })).toBeTruthy();
    expect(screen.queryByText("./mvnw -Dtest=OrderServiceTest test", { exact: true })).toBeNull();
    await userEvent.click(await screen.findByRole("button", { name: /标准输出/u }));
    expect(await screen.findByText("ORDINARY COMMAND FULL OUTPUT")).toBeTruthy();
    expect(readArtifactPage).toHaveBeenCalledWith(
      artifact,
      0,
      INITIAL_ARTIFACT_DECODE_STATE,
    );
  });

  test("can move forward through cached output after reaching the end without reading it again", async () => {
    const readArtifactPage = vi.fn(async (_artifact: ArtifactRef, offset: number) => ({
      page: {
        fetchedOffset: offset, fetchedEndOffset: offset + 10,
        displayStartOffset: offset, displayEndOffset: offset + 10,
        pendingUtf8Bytes: 0, format: "UTF8" as const,
        content: offset === 0 ? "FIRST OUTPUT PAGE" : "FINAL OUTPUT PAGE",
        endOfArtifact: offset > 0,
      },
      state: INITIAL_ARTIFACT_DECODE_STATE,
    }));
    render(<ReviewPanel projection={createWorkbenchFixture()} onCreateComment={vi.fn()}
      onReadArtifactPage={readArtifactPage} tab="output" onTabChange={vi.fn()} />);
    await userEvent.click(await screen.findByRole("button", { name: /完整命令输出/u }));
    await screen.findByText("FIRST OUTPUT PAGE");
    await userEvent.click(screen.getByRole("button", { name: "下一页" }));
    await screen.findByText("FINAL OUTPUT PAGE");
    expect((screen.getByRole("button", { name: "下一页" }) as HTMLButtonElement).disabled).toBe(true);
    await userEvent.click(screen.getByRole("button", { name: "上一页" }));
    await screen.findByText("FIRST OUTPUT PAGE");
    await userEvent.click(screen.getByRole("button", { name: "下一页" }));
    expect(await screen.findByText("FINAL OUTPUT PAGE")).toBeTruthy();
    expect(readArtifactPage.mock.calls.map(([, offset]) => offset)).toEqual([0, 10]);
  });

  test("retries only the unread frontier and retains the UTF-8 boundary and readable earlier pages", async () => {
    const boundary: ArtifactDecodeState = { carry: [0xE4, 0xB8], binary: false };
    const page = (offset: number, content: string, endOfArtifact: boolean, state: ArtifactDecodeState) => ({
      page: {
        fetchedOffset: offset, fetchedEndOffset: offset + 10,
        displayStartOffset: offset - (offset > 10 ? 2 : 0), displayEndOffset: offset + 10,
        pendingUtf8Bytes: state.carry.length, format: "UTF8" as const, content, endOfArtifact,
      }, state,
    });
    const readArtifactPage = vi.fn()
      .mockResolvedValueOnce(page(0, "EARLIER OUTPUT", false, INITIAL_ARTIFACT_DECODE_STATE))
      .mockResolvedValueOnce(page(10, "READABLE FRONTIER", false, boundary))
      .mockRejectedValueOnce(new Error("temporary read failure"))
      .mockResolvedValueOnce(page(20, "中 FINAL OUTPUT", true, INITIAL_ARTIFACT_DECODE_STATE));
    render(<ReviewPanel projection={createWorkbenchFixture()} onCreateComment={vi.fn()}
      onReadArtifactPage={readArtifactPage} tab="output" onTabChange={vi.fn()} />);
    await userEvent.click(await screen.findByRole("button", { name: /完整命令输出/u }));
    await screen.findByText("EARLIER OUTPUT");
    await userEvent.click(screen.getByRole("button", { name: "下一页" }));
    await screen.findByText("READABLE FRONTIER");
    await userEvent.click(screen.getByRole("button", { name: "下一页" }));
    expect(await screen.findByText("READABLE FRONTIER")).toBeTruthy();
    await screen.findByRole("button", { name: "重新核对" });
    await userEvent.click(screen.getByRole("button", { name: "上一页" }));
    expect(await screen.findByText("EARLIER OUTPUT")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "重新核对" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "下一页" }));
    expect(await screen.findByText("READABLE FRONTIER")).toBeTruthy();
    await userEvent.click(await screen.findByRole("button", { name: "重新核对" }));
    expect(await screen.findByText("中 FINAL OUTPUT")).toBeTruthy();
    expect(readArtifactPage.mock.calls.map(([, offset]) => offset)).toEqual([0, 10, 20, 20]);
    expect(readArtifactPage.mock.calls[3]?.[2]).toBe(boundary);
    await userEvent.click(screen.getByRole("button", { name: "上一页" }));
    expect(await screen.findByText("READABLE FRONTIER")).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "上一页" }));
    expect(await screen.findByText("EARLIER OUTPUT")).toBeTruthy();
    expect(readArtifactPage).toHaveBeenCalledTimes(4);
  });

  test("closes Session-local artifact detail when the selected Session changes", async () => {
    const fixture = createWorkbenchFixture();
    const readArtifactPage = vi.fn(async (
      artifact: ArtifactRef,
      offset: number,
      _state: ArtifactDecodeState,
    ) => ({
      page: {
        fetchedOffset: offset,
        fetchedEndOffset: artifact.bytes ?? 0,
        displayStartOffset: offset,
        displayEndOffset: artifact.bytes ?? 0,
        pendingUtf8Bytes: 0,
        format: "UTF8" as const,
        content: "SESSION CURRENT OUTPUT",
        endOfArtifact: true,
      },
      state: INITIAL_ARTIFACT_DECODE_STATE,
    }));
    const view = render(
      <ReviewPanel
        projection={fixture}
        onCreateComment={vi.fn()}
        onReadArtifactPage={readArtifactPage}
        tab="output"
        onTabChange={vi.fn()}
      />,
    );
    await userEvent.click(await screen.findByRole("button", { name: /完整命令输出/u }));
    expect(await screen.findByText("SESSION CURRENT OUTPUT")).toBeTruthy();

    view.rerender(
      <ReviewPanel
        projection={{
          ...fixture,
          selectedSessionId: "session-previous",
          committedRows: [],
          verification: { ...fixture.verification, artifacts: [] },
        }}
        onCreateComment={vi.fn()}
        onReadArtifactPage={readArtifactPage}
        tab="output"
        onTabChange={vi.fn()}
      />,
    );

    await waitFor(() => expect(screen.queryByText("SESSION CURRENT OUTPUT")).toBeNull());
  });
});
