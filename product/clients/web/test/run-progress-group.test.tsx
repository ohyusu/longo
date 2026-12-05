import type { TimelineRow } from "@ohyusu/longo-app-client/projection";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { RunProgressGroup, type RunProgressItem } from "@/product/timeline/run-progress-group";

const operation: TimelineRow = {
  id: "work_1",
  kind: "work-group",
  sessionId: "session_1",
  runId: "run_1",
  occurredAt: "2026-09-01T08:00:00Z",
  label: "Explored codebase",
  status: "complete",
  operations: [{
    id: "read_1",
    kind: "read",
    label: "Read src/game.ts",
    primaryPath: "src/game.ts",
    summary: "Completed",
    status: "success",
    smallFacts: [],
    artifactRefs: [],
  }],
};

function renderProgress(
  item: RunProgressItem,
  expanded: boolean,
  onExpandedChange: (expanded: boolean) => void = () => {},
) {
  return render(
    <ProductI18nProvider locale="zh-CN">
      <RunProgressGroup
        item={item}
        diagnostics={false}
        expanded={expanded}
        onExpandedChange={onExpandedChange}
      />
    </ProductI18nProvider>,
  );
}

describe("run progress presentation", () => {
  it("collapses successful completed work into one factual summary", async () => {
    const item: RunProgressItem = {
      kind: "run-progress",
      id: "work_1",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:00Z",
      status: "complete",
      hasFailure: false,
      rows: [operation],
    };
    const { rerender } = renderProgress(item, false, (expanded) => {
      rerender(
        <ProductI18nProvider locale="zh-CN">
          <RunProgressGroup item={item} diagnostics={false} expanded={expanded} onExpandedChange={() => {}} />
        </ProductI18nProvider>,
      );
    });

    const disclosure = screen.getByRole("button", { name: /已浏览/u });
    expect(disclosure.getAttribute("aria-expanded")).toBe("false");
    expect(disclosure.textContent).toContain("Explored codebase");
    expect(screen.queryByText("Read src/game.ts")).toBeNull();

    await userEvent.click(disclosure);
    expect(disclosure.getAttribute("aria-expanded")).toBe("true");
    expect(screen.getByText("Read src/game.ts")).toBeTruthy();
  });

  it("names a single successful command instead of hiding it behind an operation count", () => {
    const command: TimelineRow = {
      id: "command_1",
      kind: "command",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:01Z",
      command: "node test-snake.js",
      status: "passed",
      summary: "14 passed",
      artifacts: [],
    };
    const item: RunProgressItem = {
      kind: "run-progress",
      id: "command_1",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:00Z",
      status: "complete",
      hasFailure: false,
      rows: [command],
    };

    renderProgress(item, false);

    const disclosure = screen.getByRole("button", { name: /已运行/u });
    expect(disclosure.textContent).toContain("node test-snake.js");
    expect(disclosure.textContent).not.toContain("1 个命令");
  });

  it("names a command restored through the provider-neutral work group", () => {
    const groupedCommand: TimelineRow = {
      id: "tool:call_command",
      kind: "work-group",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:01Z",
      label: "run_command",
      labelCopy: { key: "timeline.tool.runTests" },
      status: "complete",
      operations: [{
        id: "call_command",
        kind: "other",
        label: "run_command",
        labelCopy: { key: "timeline.tool.runTests" },
        primaryPath: "node test-snake.js",
        summary: "",
        status: "success",
        smallFacts: ["."],
        artifactRefs: [],
      }],
    };
    const commentary: TimelineRow = {
      id: "assistant_1",
      kind: "assistant",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:00Z",
      phase: "commentary",
      streaming: false,
      markdown: "Running the smallest test.",
    };

    renderProgress({
      kind: "run-progress",
      id: "run_1",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:00Z",
      status: "complete",
      hasFailure: false,
      rows: [commentary, groupedCommand],
    }, false);

    const disclosure = screen.getByRole("button", { name: /已运行/u });
    expect(disclosure.textContent).toContain("node test-snake.js");
    expect(disclosure.textContent).not.toContain("已浏览");
  });

  it("never exposes an internal tool name when command arguments are unavailable", () => {
    const groupedCommand: TimelineRow = {
      id: "tool:call_command",
      kind: "work-group",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:01Z",
      label: "run_command",
      labelCopy: { key: "timeline.tool.runCommand" },
      status: "complete",
      operations: [{
        id: "call_command",
        kind: "other",
        label: "run_command",
        labelCopy: { key: "timeline.tool.runCommand" },
        primaryPath: "",
        summary: "",
        status: "success",
        smallFacts: [],
        artifactRefs: [],
      }],
    };

    renderProgress({
      kind: "run-progress",
      id: "run_1",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:00Z",
      status: "complete",
      hasFailure: false,
      rows: [groupedCommand],
    }, false);

    const disclosure = screen.getByRole("button", { name: /已运行/u });
    expect(disclosure.textContent).toContain("运行命令");
    expect(disclosure.textContent).not.toContain("run_command");
  });

  it("keeps the latest failed work open for immediate diagnosis", () => {
    const failed: TimelineRow = {
      id: "command_1",
      kind: "command",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:01Z",
      command: "bun test",
      status: "failed",
      summary: "1 failed",
      artifacts: [],
    };
    const item: RunProgressItem = {
      kind: "run-progress",
      id: "command_1",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:00Z",
      status: "complete",
      hasFailure: true,
      rows: [failed],
    };
    renderProgress(item, true);

    const disclosure = screen.getByRole("button", { name: /有步骤未完成/u });
    expect(disclosure.getAttribute("aria-expanded")).toBe("true");
    expect(disclosure.textContent).toContain("包含失败步骤");
    expect(disclosure.textContent).not.toContain("已完成工作");
    expect(screen.getByText("bun test")).toBeTruthy();
  });

  it("keeps a superseded failure as quiet expandable history", () => {
    const failed: TimelineRow = {
      id: "command_1",
      kind: "command",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-09-01T08:00:01Z",
      command: "bun test",
      status: "failed",
      summary: "1 failed",
      artifacts: [],
    };
    render(
      <ProductI18nProvider locale="zh-CN">
        <RunProgressGroup
          item={{
            kind: "run-progress",
            id: "command_1",
            sessionId: "session_1",
            runId: "run_1",
            occurredAt: "2026-09-01T08:00:00Z",
            status: "complete",
            hasFailure: true,
            rows: [failed],
          }}
          diagnostics={false}
          expanded={false}
          failureNeedsAttention={false}
          onExpandedChange={() => {}}
        />
      </ProductI18nProvider>,
    );

    const disclosure = screen.getByRole("button", { name: /较早步骤曾未通过/u });
    expect(disclosure.getAttribute("aria-expanded")).toBe("false");
    expect(disclosure.textContent).toContain("后续结果已更新，可展开核对");
    expect(screen.queryByText("bun test")).toBeNull();
  });
});
