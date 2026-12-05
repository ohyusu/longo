import type { TimelineRow } from "@ohyusu/longo-app-client/projection";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { TimelineRowView } from "@/product/timeline/timeline-row-view";

afterEach(() => {
  Reflect.deleteProperty(navigator, "clipboard");
});

function renderRow(
  row: TimelineRow,
  locale: "zh-CN" | "en-US" = "zh-CN",
  onBranchFromVersion?: (sessionId: string, sourceVersion: number) => Promise<boolean>,
) {
  return render(
    <ProductI18nProvider locale={locale}>
      <TimelineRowView
        row={row}
        {...(onBranchFromVersion === undefined ? {} : { onBranchFromVersion })}
      />
    </ProductI18nProvider>,
  );
}

function clipboard(writeText: (value: string) => Promise<void>) {
  Object.defineProperty(navigator, "clipboard", {
    configurable: true,
    value: { writeText },
  });
}

describe("Timeline copy actions", () => {
  it("copies exact raw assistant markdown and acknowledges only after settlement", async () => {
    const writeText = vi.fn(async () => undefined);
    clipboard(writeText);
    renderRow({
      id: "assistant:1",
      kind: "assistant",
      phase: "final",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-26T08:00:00Z",
      markdown: "Use `./mvnw test`\n\n- then review the diff",
      streaming: false,
    });

    await userEvent.click(screen.getByRole("button", { name: "复制回复" }));

    expect(writeText).toHaveBeenCalledWith("Use `./mvnw test`\n\n- then review the diff");
    expect(screen.getByRole("button", { name: "已复制" })).toBeTruthy();
  });

  it("copies the exact command without its localized status summary", async () => {
    const writeText = vi.fn(async () => undefined);
    clipboard(writeText);
    renderRow({
      id: "command:1",
      kind: "command",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-26T08:00:00Z",
      command: "./mvnw -Dtest=OrderServiceTest test",
      status: "failed",
      durationMs: 4800,
      exitCode: 1,
      summary: "17 passed · 1 failed",
      artifacts: [],
    }, "en-US");

    await userEvent.click(screen.getByRole("button", { name: "Copy command" }));

    expect(writeText).toHaveBeenCalledWith("./mvnw -Dtest=OrderServiceTest test");
    expect(screen.getByRole("button", { name: "Copied" })).toBeTruthy();
  });

  it("does not expose mutable streaming output and never reports a rejected write as copied", async () => {
    clipboard(vi.fn(async () => { throw new Error("denied"); }));
    const view = renderRow({
      id: "assistant:streaming",
        kind: "assistant",
        phase: "commentary",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-26T08:00:00Z",
      markdown: "partial",
      streaming: true,
    });
    expect(screen.queryByRole("button", { name: "复制回复" })).toBeNull();

    view.rerender(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={{
          id: "user:1",
          kind: "user-prompt",
          sessionId: "session_1",
          runId: "run_1",
          occurredAt: "2026-08-26T08:00:00Z",
          text: "检查失败命令",
        }} />
      </ProductI18nProvider>,
    );
    await userEvent.click(screen.getByRole("button", { name: "复制请求" }));
    expect(screen.getByRole("button", { name: "复制失败" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "已复制" })).toBeNull();
  });

  it("branches from the exact committed assistant turn and never from mutable output", async () => {
    const branch = vi.fn(async () => true);
    const view = renderRow({
      id: "assistant:settled",
        kind: "assistant",
        phase: "final",
      sessionId: "session_1",
      runId: "run_1",
      occurredAt: "2026-08-26T08:00:00Z",
      markdown: "First completed turn.",
      streaming: false,
      sessionVersion: 4,
    }, "zh-CN", branch);

    await userEvent.click(screen.getByRole("button", { name: "从这里创建任务分支" }));
    expect(branch).toHaveBeenCalledTimes(1);
    expect(branch).toHaveBeenCalledWith("session_1", 4);

    view.rerender(
      <ProductI18nProvider locale="zh-CN">
        <TimelineRowView row={{
          id: "assistant:streaming",
          kind: "assistant",
          phase: "commentary",
          sessionId: "session_1",
          runId: "run_2",
          occurredAt: "2026-08-26T08:01:00Z",
          markdown: "Still changing",
          streaming: true,
          sessionVersion: 6,
        }} onBranchFromVersion={branch} />
      </ProductI18nProvider>,
    );
    expect(screen.queryByRole("button", { name: "从这里创建任务分支" })).toBeNull();
  });
});
