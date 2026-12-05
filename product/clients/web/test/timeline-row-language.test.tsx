import type { TimelineRow } from "@ohyusu/longo-app-client/projection";
import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { TimelineRowView } from "@/product/timeline/timeline-row-view";

const applyPatchRow: TimelineRow = {
  id: "tool:call_patch",
  kind: "work-group",
  sessionId: "session_1",
  runId: "run_1",
  occurredAt: "2026-08-16T08:00:00Z",
  label: "apply_patch",
  labelCopy: { key: "timeline.tool.applyPatch" },
  status: "complete",
  operations: [{
    id: "call_patch",
    kind: "other",
    label: "apply_patch",
    labelCopy: { key: "timeline.tool.applyPatch" },
    primaryPath: "",
    summary: "",
    summaryCopy: { key: "timeline.operation.success" },
    status: "success",
    smallFacts: [],
    artifactRefs: [],
  }],
};

describe("Timeline product language", () => {
  it.each([
    ["zh-CN", "文件比对未见改动。 未记录命令派发。"],
    ["en-US", "The workspace comparison found no file changes. No workspace command dispatch was recorded."],
  ] as const)("keeps observed delivery facts alongside localized unknown guidance in %s", (locale, expected) => {
    const row: TimelineRow = {
      id: "unknown:run_1", kind: "unknown", sessionId: "session_1", runId: "run_1", occurredAt: "2026-08-16T08:00:00Z",
      title: "", titleCopy: { key: "runtime.failure.modelOutcomeUnknown" }, explanation: "",
      explanationCopy: { key: "runtime.failure.modelOutcomeUnknown.detail" },
      deliveryFactCopies: [{ key: "runtime.failure.workspace.unchanged" }, { key: "runtime.failure.command.none" }],
      diagnostic: "Untrusted provider text", evidence: [], reconcileAvailable: false,
    };
    render(<ProductI18nProvider locale={locale}><TimelineRowView row={row} /></ProductI18nProvider>);
    expect(screen.getByText(expected, { exact: true })).toBeTruthy();
    expect(screen.getByText(locale === "zh-CN" ? "不会自动重试" : "No automatic retry", { exact: true })).toBeTruthy();
    expect(screen.queryByText("Untrusted provider text")).toBeNull();
  });

  it("does not call an insufficient no-change check 'not checked'", () => {
    const row: TimelineRow = {
      id: "verification:no-change-insufficient",
      kind: "verification",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      label: "",
      status: "unverified",
      deliveryRequired: false,
      summary: "The task completed without workspace changes",
      reasonCode: "code.answered",
      artifactRefs: [],
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("结果不完整", { exact: true })).toBeTruthy();
    expect(screen.queryByText("尚未检查", { exact: true })).toBeNull();
    expect(screen.getByText("已完成，没有修改文件。", { exact: true })).toBeTruthy();
  });

  it("keeps a short user prompt as a quiet intrinsic bubble instead of a full-width banner", () => {
    const row: TimelineRow = {
      id: "user:message_1",
      kind: "user-prompt",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      text: "检查任务导航",
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    const bubble = container.querySelector<HTMLElement>("[data-timeline-user]");
    expect(bubble?.classList.contains("w-fit")).toBe(true);
    expect(bubble?.classList.contains("break-words")).toBe(true);
  });

  it("keeps Java-issued structured input visible after transcript restoration", () => {
    const row: TimelineRow = {
      id: "user:message_structured",
      kind: "user-prompt",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      text: "修复失败用例",
      references: [{ type: "file", label: "src/Main.java" }],
      attachments: [{ kind: "report", label: "failure.log", mediaType: "text/plain", bytes: 42 }],
      structuredInputTruncated: true,
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(container.querySelector("[data-structured-user-input]")?.textContent).toContain("src/Main.java");
    expect(container.querySelector("[data-structured-user-input]")?.textContent).toContain("failure.log");
    expect(screen.getByLabelText("还有未显示的引用")).toBeTruthy();
  });

  it("keeps a settled approval receipt inspectable without letting it dominate the task narrative", () => {
    const row: TimelineRow = {
      id: "approval:settled",
      kind: "approval",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      approvalId: "approval_1",
      toolCallId: "call_1",
      toolName: "apply_patch",
      title: "Apply change",
      command: JSON.stringify({
        files: [{ path: "src/Main.java", operation: "update", content: "SECRET_FULL_FILE_CONTENT" }],
      }),
      effect: "WORKSPACE_WRITE",
      scope: "workspace",
      expiresAt: "2026-08-16T08:05:00Z",
      argumentsSha256: "a".repeat(64),
      summary: "apply_patch · 1 file",
      targets: ["Main.java"],
      cautions: [],
      presentation: {
        kind: "apply-patch",
        argumentsBytes: 128,
        affectedFiles: 1,
        testFiles: 0,
        hiddenFiles: 0,
      },
      status: "approved",
      executionStatus: "succeeded",
      resolution: {
        sessionId: "session_1",
        runId: "run_1",
        turnId: "turn_1",
        toolCallId: "call_1",
        approvalId: "approval_1",
        toolName: "apply_patch",
        argumentsSha256: "a".repeat(64),
        effectKind: "WRITE",
        policy: "compileflow.product.workspace-write/v1",
        requestExpiresAt: "2026-08-16T08:05:00Z",
        outcome: "APPROVED",
        actor: "local-user",
        reason: "approval.reason.allowOnce",
        decidedAt: "2026-08-16T08:01:00Z",
        scope: "ONCE",
        automatic: false,
        grantScopeId: "",
        grantKind: "",
      },
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("修改文件")).toBeTruthy();
    expect(screen.getByText("1 个文件")).toBeTruthy();
    expect(screen.queryByText("查看授权记录")).toBeNull();
    expect(screen.queryByText(/SECRET_FULL_FILE_CONTENT/u)).toBeNull();

    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} diagnostics />
      </ProductI18nProvider>,
    );
    const receipt = screen.getByLabelText("批准决策回执");
    expect(receipt.closest("details")?.open).toBe(false);
    expect(screen.getByText("查看授权记录")).toBeTruthy();
    expect(screen.queryByText(/SECRET_FULL_FILE_CONTENT/u)).toBeNull();
  });

  it("keeps a restored call fingerprint in diagnostics instead of the ordinary timeline copy", () => {
    const digest = "a".repeat(64);
    const row: TimelineRow = {
      id: "approval:restored-command",
      kind: "approval",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      approvalId: "approval_restored",
      toolCallId: "call_restored",
      toolName: "run_command",
      title: "run_command",
      command: "",
      effect: "PROCESS_EXECUTION",
      scope: "ONCE",
      expiresAt: "2026-08-16T08:05:00Z",
      argumentsSha256: digest,
      summary: "run_command",
      summaryCopy: { key: "approval.summary.fingerprint", variables: { digest: "aaaaaaaaaaaa…" } },
      targets: [],
      cautions: [],
      status: "approved",
      executionStatus: "succeeded",
    };

    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("运行命令")).toBeTruthy();
    expect(screen.getByText("已完成")).toBeTruthy();
    expect(screen.queryByText("命令详情")).toBeNull();
    expect(screen.queryByText(/调用标识/u)).toBeNull();
  });

  it("keeps an ordinary Tool failure visible without presenting a severe task alarm", () => {
    const row: TimelineRow = {
      ...applyPatchRow,
      id: "tool:call_command",
      label: "run_command",
      labelCopy: { key: "timeline.tool.runCommand" },
      operations: [{
        ...applyPatchRow.operations[0]!,
        id: "call_command",
        label: "run_command",
        labelCopy: { key: "timeline.tool.runCommand" },
        summary: "",
        summaryCopy: { key: "timeline.status.failure" },
        status: "failure",
      }],
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("执行失败")).toBeTruthy();
    expect(container.innerHTML).not.toContain("text-[var(--danger)]");
  });

  it("describes a failed change by its outcome instead of an internal evidence policy", () => {
    const row: TimelineRow = {
      ...applyPatchRow,
      operations: [{
        ...applyPatchRow.operations[0]!,
        summaryCopy: { key: "timeline.status.failure" },
        status: "failure",
      }],
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("应用变更")).toBeTruthy();
    expect(screen.getByText("执行失败")).toBeTruthy();
    expect(screen.queryByText("需要核对证据")).toBeNull();
  });

  it("routes a governed edit to its actual action instead of exploration", async () => {
    const view = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={applyPatchRow} />
      </ProductI18nProvider>,
    );
    expect(screen.getByText("应用变更")).toBeTruthy();
    expect(screen.queryByText("探索代码库")).toBeNull();

    view.rerender(
      <ProductI18nProvider locale="en-US">
        <TimelineRowView row={applyPatchRow} />
      </ProductI18nProvider>,
    );
    expect(await screen.findByText("Apply changes")).toBeTruthy();
    expect(screen.queryByText("Exploring codebase")).toBeNull();
  });

  it("offers the existing Review surface directly from a completed file change", () => {
    const onOpenReview = vi.fn();
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={{
          ...applyPatchRow,
          operations: [{
            ...applyPatchRow.operations[0]!,
            primaryPath: "src/Main.java",
          }],
        }} onOpenReview={onOpenReview} />
      </ProductI18nProvider>,
    );
    const button = screen.getByRole("button", { name: "查看变更" });
    expect(button).toBeTruthy();
    button.click();
    expect(onOpenReview).toHaveBeenCalledWith("src/Main.java");
  });

  it("renders a single command as one informative row without a duplicate disclosure level", () => {
    const row: TimelineRow = {
      ...applyPatchRow,
      id: "tool:call_command",
      label: "run_command",
      labelCopy: { key: "timeline.tool.runCommand" },
      operations: [{
        ...applyPatchRow.operations[0]!,
        id: "call_command",
        label: "run_command",
        labelCopy: { key: "timeline.tool.runCommand" },
        primaryPath: "./mvnw -q test",
        smallFacts: ["product/longo-code"],
      }],
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getAllByText("运行命令")).toHaveLength(1);
    expect(screen.getByText("./mvnw -q test")).toBeTruthy();
    expect(screen.getByText("product/longo-code")).toBeTruthy();
    expect(container.querySelector("[data-operation-row]")).toBeTruthy();
    expect(container.querySelector("button[aria-expanded]")).toBeNull();
  });

  it("renders a single batch read as a concrete operation instead of a generic exploration card", () => {
    const row: TimelineRow = {
      ...applyPatchRow,
      id: "tool:call_read_files",
      label: "read_files",
      labelCopy: { key: "timeline.tool.readFiles" },
      operations: [{
        ...applyPatchRow.operations[0]!,
        id: "call_read_files",
        kind: "read",
        label: "read_files",
        labelCopy: { key: "timeline.tool.readFiles" },
        summary: "4 files",
        summaryCopy: { key: "timeline.filesRead", variables: { count: 4 } },
        status: "success",
      }],
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("批量读取文件")).toBeTruthy();
    expect(screen.getByText("4 个文件")).toBeTruthy();
    expect(screen.queryByText("已探索代码库")).toBeNull();
    expect(container.querySelector("[data-operation-row]")).toBeTruthy();
  });

  it("keeps batch-read file identity visible without filling the timeline with shared path prefixes", () => {
    const row: TimelineRow = {
      ...applyPatchRow,
      id: "tool:call_read_files_paths",
      label: "read_files",
      labelCopy: { key: "timeline.tool.readFiles" },
      operations: [{
        ...applyPatchRow.operations[0]!,
        id: "call_read_files_paths",
        kind: "read",
        label: "read_files",
        labelCopy: { key: "timeline.tool.readFiles" },
        summary: "",
        summaryCopy: { key: "timeline.filesRead", variables: { count: 2 } },
        status: "active",
        smallFacts: [
          "product/clients/web/src/product/shell/workbench.tsx",
          "product/clients/web/src/product/timeline/timeline-row-view.tsx",
        ],
      }],
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    const workbench = screen.getByText("product/shell/workbench.tsx");
    const timeline = screen.getByText("product/timeline/timeline-row-view.tsx");
    expect(workbench.getAttribute("title"))
      .toBe("product/clients/web/src/product/shell/workbench.tsx");
    expect(timeline.getAttribute("title"))
      .toBe("product/clients/web/src/product/timeline/timeline-row-view.tsx");
    expect(screen.queryByText("product/clients/web/src/product/shell/workbench.tsx")).toBeNull();
  });

  it("localizes known tool names when a restored projection has no copy reference", () => {
    const { labelCopy: _rowLabelCopy, ...rowWithoutCopy } = applyPatchRow;
    const baseOperation = applyPatchRow.operations[0]!;
    const { labelCopy: _operationLabelCopy, ...operationWithoutCopy } = baseOperation;
    const row: TimelineRow = {
      ...rowWithoutCopy,
      id: "tool:restored-command",
      label: "run_command",
      operations: [{
        ...operationWithoutCopy,
        label: "run_command",
        primaryPath: "./mvnw test",
      }],
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("运行命令")).toBeTruthy();
    expect(screen.queryByText("run_command")).toBeNull();
  });

  it("summarizes multiple reads as one meaningful phase", () => {
    const row: TimelineRow = {
      ...applyPatchRow,
      id: "tool:reads",
      label: "",
      operations: ["src/game.ts", "src/rules.ts"].map((path, index) => ({
        ...applyPatchRow.operations[0]!,
        id: `read-${index}`,
        kind: "read" as const,
        label: "read_file",
        labelCopy: { key: "timeline.tool.readFile" },
        primaryPath: path,
        summary: "",
        summaryCopy: { key: "timeline.operation.success" },
        status: "success" as const,
      })),
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("已读取相关文件")).toBeTruthy();
    expect(screen.getByText(/src\/game\.ts.*src\/rules\.ts.*2 次读取/u)).toBeTruthy();
    expect(screen.queryByText("已探索代码库")).toBeNull();
  });

  it("keeps UNKNOWN product copy readable while retaining diagnostics for explicit copying", () => {
    const unknownRow: TimelineRow = {
      id: "unknown:run_1",
      kind: "unknown",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      title: "",
      explanation: "",
      reasonCode: "code.operation-outcome-unknown",
      authoritativeExplanation: "At least one operation is unresolved",
      diagnosticCode: "DEEPSEEK_INVALID_STREAM_RESPONSE",
      diagnostic: "Provider stream ended before a valid terminal response",
      evidence: [],
      reconcileAvailable: true,
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={unknownRow} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("操作结果待确认")).toBeTruthy();
    expect(screen.getByText("这项操作的结果暂时无法确认；为避免重复执行，系统不会自动重试。")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "复制诊断信息" })).toBeNull();
    expect(screen.queryByText(/DEEPSEEK_INVALID_STREAM_RESPONSE/u)).toBeNull();
  });

  it("keeps Provider diagnostics behind localized product guidance", () => {
    const openSettings = vi.fn();
    const row: TimelineRow = {
      id: "run-failed:run_1",
      kind: "notice",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      tone: "warning",
      title: "",
      titleCopy: { key: "runtime.failure.credentials" },
      detail: "DeepSeek request failed with HTTP 401 after dispatch (DEEPSEEK_HTTP_401)",
      detailCopy: { key: "runtime.failure.credentials.detail" },
      action: "configure-provider",
      actionProvider: "deepseek",
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} onOpenProviderSettings={openSettings} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("模型凭据未通过验证")).toBeTruthy();
    expect(screen.getByText("请在设置中更新 API 密钥，再继续任务；系统不会自动重试。")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "复制诊断信息" })).toBeNull();
    expect(screen.queryByText(/DEEPSEEK_HTTP_401/u)).toBeNull();
    expect(openSettings).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "打开模型设置" }));
    expect(openSettings).toHaveBeenCalledWith("deepseek");
  });

  it.each([
    [
      "zh-CN",
      "等待命令结果超时",
      "尚未确认命令是否停止，以及是否已产生外部影响。为避免重复执行，请先检查运行状态、当前改动和输出，再决定是否继续。",
      /模型请求/u,
    ],
    [
      "en-US",
      "Waiting for the command timed out",
      "It is not confirmed whether the command stopped or changed external state. To avoid duplicate execution, check its running state, current changes, and output before deciding whether to continue.",
      /model request/iu,
    ],
  ] as const)(
    "presents a timed-out command as an operation in %s",
    (locale, title, detail, forbidden) => {
      const row: TimelineRow = {
        id: "run-failed:run_timeout",
        kind: "notice",
        sessionId: "session_1",
        runId: "run_timeout",
        occurredAt: "2026-08-16T08:00:00Z",
        tone: "warning",
        title: "",
        titleCopy: { key: "runtime.failure.commandTimeoutUnknown" },
        detail: "Command outcome is UNKNOWN after dispatch: TIMEOUT_AFTER_DISPATCH",
        detailCopy: { key: "runtime.failure.commandTimeoutUnknown.detail" },
      };
      const { container } = render(
        <ProductI18nProvider locale={locale}>
          <TimelineRowView row={row} />
        </ProductI18nProvider>,
      );

      expect(screen.getByText(title)).toBeTruthy();
      expect(screen.getByText(detail)).toBeTruthy();
      expect(container.textContent).not.toMatch(forbidden);
      expect(container.textContent).not.toContain("TIMEOUT_AFTER_DISPATCH");
    },
  );

  it.each([
    [
      "zh-CN",
      "等待命令结果超时",
      "尚未确认命令是否停止，以及是否已产生外部影响。为避免重复执行，请先检查运行状态、当前改动和输出，再决定是否继续。",
      "runtime.failure.commandTimeoutUnknown",
      "runtime.failure.commandTimeoutUnknown.detail",
      "code.command-timeout-outcome-unknown",
    ],
    [
      "en-US",
      "Waiting for the command timed out",
      "It is not confirmed whether the command stopped or changed external state. To avoid duplicate execution, check its running state, current changes, and output before deciding whether to continue.",
      "runtime.failure.commandTimeoutUnknown",
      "runtime.failure.commandTimeoutUnknown.detail",
      "code.command-timeout-outcome-unknown",
    ],
    [
      "zh-CN",
      "已取消等待操作结果",
      "尚未确认操作是否停止，以及是否已产生外部影响。为避免重复执行，请先检查运行状态、当前改动和输出，再决定是否继续。",
      "runtime.failure.cancelledOutcomeUnknown",
      "runtime.failure.cancelledOutcomeUnknown.detail",
      "TOOL_CANCELLED_OUTCOME_UNKNOWN",
    ],
    [
      "en-US",
      "Waiting for the operation was cancelled",
      "It is not confirmed whether the operation stopped or changed external state. To avoid duplicate execution, check its running state, current changes, and output before deciding whether to continue.",
      "runtime.failure.cancelledOutcomeUnknown",
      "runtime.failure.cancelledOutcomeUnknown.detail",
      "TOOL_CANCELLED_OUTCOME_UNKNOWN",
    ],
  ] as const)(
    "keeps an actionable post-dispatch reason on the ordinary UNKNOWN conclusion in %s",
    (locale, title, detail, titleKey, detailKey, diagnosticCode) => {
      const row: TimelineRow = {
        id: "unknown:run_timeout",
        kind: "unknown",
        sessionId: "session_1",
        runId: "run_timeout",
        occurredAt: "2026-08-16T08:00:00Z",
        title: "",
        titleCopy: { key: titleKey },
        explanation: "At least one external operation outcome is unresolved",
        explanationCopy: { key: detailKey },
        reasonCode: "code.operation-outcome-unknown",
        diagnosticCode,
        evidence: [],
        reconcileAvailable: true,
      };
      render(
        <ProductI18nProvider locale={locale}>
          <TimelineRowView row={row} />
        </ProductI18nProvider>,
      );

      expect(screen.getByText(title, { exact: true })).toBeTruthy();
      expect(screen.getByText(detail, { exact: true })).toBeTruthy();
      expect(screen.queryByText(locale === "zh-CN" ? "操作结果待确认" : "Operation needs review"))
        .toBeNull();
    },
  );

  it("routes a connection failure toward the only safe recovery action", () => {
    const row: TimelineRow = {
      id: "run-failed:run_1",
      kind: "notice",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      tone: "warning",
      title: "",
      titleCopy: { key: "runtime.failure.connection" },
      detail: "DeepSeek request failed before a response (DEEPSEEK_CONNECT_FAILURE)",
      detailCopy: { key: "runtime.failure.connection.detail" },
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("无法连接模型服务")).toBeTruthy();
    expect(screen.getByText("请检查网络或模型服务地址，再继续任务；系统不会自动重试。")).toBeTruthy();
    expect(screen.queryByText(/重新开始/u)).toBeNull();
  });

  it("does not advertise an unavailable blind retry for a generic runtime failure", () => {
    const row: TimelineRow = {
      id: "run-failed:run_generic",
      kind: "notice",
      sessionId: "session_1",
      runId: "run_generic",
      occurredAt: "2026-08-16T08:00:00Z",
      tone: "warning",
      title: "",
      titleCopy: { key: "runtime.failure.generic" },
      detail: "Provider stream failed after dispatch (MODEL_STREAM_FAILURE)",
      detailCopy: { key: "runtime.failure.generic.detail" },
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("任务遇到问题，未能完成。你可以从当前状态继续，已完成的工作不会丢失。")).toBeTruthy();
    expect(screen.queryByText(/然后重试/u)).toBeNull();
  });

  it("never paints partial file changes as successfully applied", () => {
    const row: TimelineRow = {
      id: "change:partial",
      kind: "change",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      changeSetId: "changes_1",
      files: 1,
      additions: 3,
      deletions: 1,
      paths: ["src/OrderService.java"],
      status: "partial",
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText(/详情不完整/u)).toBeTruthy();
    expect(screen.queryByText(/部分完成/u)).toBeNull();
    expect(container.querySelector('article[data-tone="warning"]')).toBeTruthy();
    expect(container.querySelector('[data-change-path-status="partial"]')).toBeTruthy();
    expect(container.querySelector('[data-change-path-status="applied"]')).toBeNull();
  });

  it("keeps missing line statistics out of a settled change summary", () => {
    const row: TimelineRow = {
      id: "change:applied",
      kind: "change",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      changeSetId: "changes_1",
      files: 8,
      additions: 0,
      deletions: 0,
      lineCountsKnown: false,
      paths: ["src/OrderService.java"],
      status: "applied",
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    const summary = container.querySelector("summary");
    expect(summary?.textContent).toContain("变更");
    expect(summary?.textContent).toContain("8 个文件");
    expect(summary?.textContent).not.toContain("已完成");
    expect(summary?.textContent).not.toContain("行数");
    expect(screen.getByText("精确行数统计不可用")).toBeTruthy();
  });

  it("renders answered questions as settled rather than still requiring attention", () => {
    const row: TimelineRow = {
      id: "question:answered",
      kind: "question",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      interactionId: "interaction_1",
      question: "Use the targeted test suite?",
      options: [],
      allowFreeText: true,
      expiresAt: "2026-08-16T09:00:00Z",
      status: "answered",
      answer: "Use the targeted test suite",
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("Use the targeted test suite", { exact: true })).toBeTruthy();
    expect(screen.getAllByText("Use the targeted test suite?", { exact: true })).toHaveLength(1);

    expect(screen.getByText("已回答")).toBeTruthy();
    expect(screen.queryByText("需要回答")).toBeNull();
    expect(container.querySelector('article[data-tone="positive"]')).toBeTruthy();
  });

  it("shows live command evidence instead of an unexplained spinner", () => {
    const row: TimelineRow = {
      id: "tool:call_command",
      kind: "work-group",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      label: "run_command",
      status: "active",
      operations: [{
        id: "call_command",
        kind: "other",
        label: "run_command",
        primaryPath: "./mvnw test",
        summary: "",
        status: "active",
        smallFacts: [],
        artifactRefs: [],
        progress: {
          phase: "running",
          elapsedMillis: 1_250,
          stdoutBytes: 2_048,
          stderrBytes: 4,
          stdoutTail: "Running OrderServiceTest\n",
          stderrTail: "warn",
          stdoutTruncated: true,
          stderrTruncated: false,
        },
      }],
    };
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} />
      </ProductI18nProvider>,
    );

    expect(container.querySelector("[data-command-progress]")).toBeTruthy();
    expect(screen.getByText("命令正在运行")).toBeTruthy();
    expect(screen.getByText("Running OrderServiceTest")).toBeTruthy();
    expect(screen.getByText("较早内容已省略", { exact: false })).toBeTruthy();
    expect(container.textContent).toContain("2 KB");
  });

  it("stops command progress but preserves its bounded output after settlement", () => {
    const row: TimelineRow = {
      id: "tool:call_timeout",
      kind: "work-group",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      label: "run_command",
      status: "complete",
      operations: [{
        id: "call_timeout",
        kind: "other",
        label: "run_command",
        primaryPath: "./mvnw test",
        summary: "",
        summaryCopy: { key: "timeline.status.unknown" },
        status: "unknown",
        smallFacts: [],
        artifactRefs: [{
          uri: "artifact://command-output",
          label: "Output",
          mediaType: "text/plain",
          stream: "stdout",
          toolCallId: "call_timeout",
        }],
        progress: {
          phase: "settling",
          elapsedMillis: 30_000,
          stdoutBytes: 2_048,
          stderrBytes: 4,
          stdoutTail: "Running OrderServiceTest\n",
          stderrTail: "warn",
          stdoutTruncated: true,
          stderrTruncated: false,
        },
      }],
    };
    const onOpenOutput = vi.fn();
    const { container } = render(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={row} onOpenOutput={onOpenOutput} />
      </ProductI18nProvider>,
    );

    expect(screen.getByText("结果未知")).toBeTruthy();
    expect(screen.queryByText("正在执行")).toBeNull();
    expect(container.querySelector("[data-command-progress]")).toBeNull();
    expect(container.querySelector("[data-command-output-preview]")).toBeTruthy();
    expect(screen.getByText("命令输出")).toBeTruthy();
    expect(screen.getByText("标准输出")).toBeTruthy();
    expect(screen.queryByText("实时输出")).toBeNull();
    expect(screen.getByText("Running OrderServiceTest")).toBeTruthy();
    expect(container.querySelector(".animate-spin")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "查看完整输出" }));
    expect(onOpenOutput).toHaveBeenCalledWith([
      expect.objectContaining({ toolCallId: "call_timeout" }),
    ]);
  });

  it("preserves bounded output when an approved command settles", () => {
    const row: TimelineRow = {
      id: "approval:approval_run",
      kind: "approval",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-16T08:00:00Z",
      approvalId: "approval_run",
      toolCallId: "call_run",
      toolName: "run_command",
      title: "run_command",
      command: '{"argv":["./mvnw","test"]}',
      effect: "LOCAL_COMMAND",
      scope: "ONCE",
      expiresAt: "2026-08-16T08:05:00Z",
      argumentsSha256: "a".repeat(64),
      summary: "./mvnw test",
      targets: ["./mvnw test"],
      cautions: [],
      artifactRefs: [{
        uri: "artifact://approved-command-output",
        label: "Output",
        mediaType: "text/plain",
        stream: "stdout",
        toolCallId: "call_run",
      }],
      status: "approved",
      executionStatus: "succeeded",
      progress: {
        phase: "running",
        elapsedMillis: 4_800,
        stdoutBytes: 36,
        stderrBytes: 0,
        stdoutTail: "17 tests completed, 17 passed\n",
        stderrTail: "",
        stdoutTruncated: false,
        stderrTruncated: false,
      },
    };
    const onOpenOutput = vi.fn();
    const { container } = render(
      <ProductI18nProvider locale="en-US">
        <TimelineRowView row={row} onOpenOutput={onOpenOutput} />
      </ProductI18nProvider>,
    );

    expect(container.querySelector("[data-command-progress]")).toBeNull();
    expect(container.querySelector("[data-command-output-preview]")).toBeTruthy();
    expect(screen.getByText("Command output")).toBeTruthy();
    expect(screen.getByText("Standard output")).toBeTruthy();
    expect(screen.queryByText("Live output")).toBeNull();
    expect(screen.getByText("17 tests completed, 17 passed")).toBeTruthy();
    expect(container.querySelector(".animate-spin")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "View full output" }));
    expect(onOpenOutput).toHaveBeenCalledWith([
      expect.objectContaining({ toolCallId: "call_run" }),
    ]);
  });
});
