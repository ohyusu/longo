import type { ApprovalRow } from "@ohyusu/longo-app-client/projection";
import { AttentionDock } from "@/product/approval/attention-dock";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";

describe("AttentionDock reusable approval scope", () => {
  test.each([false, true])("a late denial receipt (%s) cannot alter the next approval dialog", async (accepted) => {
    let settleFirst!: (value: boolean) => void;
    let settleSecond!: (value: boolean) => void;
    const onDeny = vi.fn()
      .mockImplementationOnce(() => new Promise<boolean>((resolve) => { settleFirst = resolve; }))
      .mockImplementationOnce(() => new Promise<boolean>((resolve) => { settleSecond = resolve; }));
    const onApprove = vi.fn();
    const { rerender } = render(<AttentionDock approvals={[approval()]} pendingDecision={undefined}
      onApprove={onApprove} onDeny={onDeny} />);
    await userEvent.click(screen.getByRole("button", { name: "拒绝" }));
    await userEvent.click(await screen.findByRole("button", { name: "确认拒绝" }));
    rerender(<AttentionDock approvals={[{ ...approval(), id: "approval:a2", approvalId: "a2" }]}
      pendingDecision={undefined} onApprove={onApprove} onDeny={onDeny} />);
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    await userEvent.click(screen.getByRole("button", { name: "拒绝" }));
    const feedback = await screen.findByRole("textbox", { name: "反馈（可选）" }) as HTMLTextAreaElement;
    expect(feedback.disabled).toBe(false);
    await userEvent.type(feedback, "Second approval feedback");
    await userEvent.click(screen.getByRole("button", { name: "确认拒绝" }));
    expect(onDeny).toHaveBeenCalledTimes(2);
    await act(async () => { settleFirst(accepted); });
    expect(screen.getByRole("dialog", { name: "拒绝并说明原因" })).toBeTruthy();
    expect(feedback.value).toBe("Second approval feedback");
    expect(feedback.disabled).toBe(true);
    expect(screen.queryByRole("alert")).toBeNull();
    await act(async () => { settleSecond(false); });
    expect(feedback.disabled).toBe(false);
    expect(screen.getByRole("alert").textContent).toContain("尚未确认这次拒绝的结果。请先核对当前任务的审批记录，再决定后续操作。");
  });

  test("does not imply that one exact command grants every Session command", async () => {
    const onApprove = vi.fn();
    const onDeny = vi.fn();
    render(
      <AttentionDock
        approvals={[approval()]}
        pendingDecision={undefined}
        onApprove={onApprove}
        onDeny={onDeny}
      />,
    );

    expect(screen.getByRole("status").textContent).toBe("有 1 项操作等待批准");
    expect(document.querySelector("[data-approval-dock]")
      ?.getAttribute("data-approval-session-id")).toBe("session_1");
    const disclosure = screen.getByText("查看命令与安全详情");
    disclosure.focus();
    await userEvent.keyboard("{Enter}");
    expect(onApprove).not.toHaveBeenCalled();
    expect(onDeny).not.toHaveBeenCalled();

    const reusable = await screen.findByRole(
      "button",
      { name: "查看可复用授权选项" },
      { timeout: 5_000 },
    );
    reusable.focus();
    await userEvent.keyboard("{Enter}");
    expect(await screen.findByRole("menuitem", { name: /本次运行记住此命令/u }))
      .toBeTruthy();
    expect(screen.getByRole("menuitem", { name: /当前项目记住此命令/u }))
      .toBeTruthy();
    expect(screen.getByText("仅对完全相同的调用生效；退出应用后失效。"))
      .toBeTruthy();
    expect(screen.getByText("仅在当前项目对完全相同的调用生效；可随时在设置中撤销。"))
      .toBeTruthy();
    expect(screen.queryByRole("menuitem", { name: "本会话允许" })).toBeNull();
    expect(screen.getByText("助手请求运行命令")).toBeTruthy();
    expect(document.querySelector("[data-approval-effect]")?.textContent)
      .toContain("本地命令");
    await userEvent.click(await screen.findByRole("menuitem", { name: /本次运行记住此命令/u }));
    expect(onApprove).toHaveBeenCalledWith(
      "a1",
      "SESSION",
      "用户允许本次应用运行期间复用此授权",
    );
    await userEvent.click(screen.getByText("查看命令与安全详情"));
    const toolIdentity = screen.getByText("run_command");
    expect((toolIdentity.closest("details") as HTMLDetailsElement).open).toBe(true);
  });

  test("shows settlement feedback on the decision the user actually chose", () => {
    render(
      <AttentionDock
        approvals={[approval()]}
        pendingDecision={{ approvalId: "a1", action: "deny" }}
        onApprove={vi.fn()}
        onDeny={vi.fn()}
      />,
    );

    expect(screen.getByRole("button", { name: "正在提交…" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "仅允许本次" })).toBeTruthy();
    expect(screen.getAllByText("正在提交…")).toHaveLength(1);
  });

  test("lets the user inspect and resolve every pending action without hiding the queue", async () => {
    const onApprove = vi.fn();
    render(
      <AttentionDock
        approvals={[
          approval(),
          {
            ...approval(),
            id: "approval:a2",
            approvalId: "a2",
            toolCallId: "call_2",
            summary: "$ ./mvnw test",
            command: '{"argv":["./mvnw","test"]}',
          },
        ]}
        pendingDecision={undefined}
        onApprove={onApprove}
        onDeny={vi.fn()}
      />,
    );

    expect(screen.getByText("1 / 2")).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "下一个待审批操作" }));
    expect(screen.getByText("2 / 2")).toBeTruthy();
    expect(screen.getByText("$ ./mvnw test")).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "仅允许本次" }));
    expect(onApprove).toHaveBeenCalledWith(
      "a2",
      "ONCE",
      "用户在 Longo Code 中仅允许本次操作",
    );
  });

  test("collects optional human feedback before a denial and submits only once", async () => {
    const onDeny = vi.fn(async () => true);
    render(
      <AttentionDock
        approvals={[approval()]}
        pendingDecision={undefined}
        onApprove={vi.fn()}
        onDeny={onDeny}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "拒绝" }));
    expect(await screen.findByRole("dialog", { name: "拒绝并说明原因" })).toBeTruthy();
    expect(onDeny).not.toHaveBeenCalled();
    const feedback = screen.getByRole("textbox", { name: "反馈（可选）" });
    await waitFor(() => expect(document.activeElement).toBe(feedback));
    await userEvent.type(feedback, "不要删除生成目录，改为只清理过期文件");
    await userEvent.click(screen.getByRole("button", { name: "确认拒绝" }));

    expect(onDeny).toHaveBeenCalledTimes(1);
    expect(onDeny).toHaveBeenCalledWith(
      "a1",
      "不要删除生成目录，改为只清理过期文件",
    );
    expect(screen.queryByRole("dialog", { name: "拒绝并说明原因" })).toBeNull();
  });

  test("keeps the pending approval and feedback available when settlement is rejected", async () => {
    const onDeny = vi.fn(async () => false);
    render(
      <AttentionDock
        approvals={[approval()]}
        pendingDecision={undefined}
        onApprove={vi.fn()}
        onDeny={onDeny}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "拒绝" }));
    await userEvent.type(
      screen.getByRole("textbox", { name: "反馈（可选）" }),
      "请先展示影响范围",
    );
    await userEvent.click(screen.getByRole("button", { name: "确认拒绝" }));

    expect((await screen.findByRole("alert")).textContent).toContain("尚未确认这次拒绝的结果。请先核对当前任务的审批记录，再决定后续操作。");
    expect((screen.getByRole("textbox", { name: "反馈（可选）" }) as HTMLTextAreaElement).value)
      .toBe("请先展示影响范围");
    expect((screen.getByRole("button", { name: "确认拒绝" }) as HTMLButtonElement).disabled)
      .toBe(false);
  });

  test("uses a localized auditable reason when optional feedback is empty", async () => {
    const onDeny = vi.fn(async () => true);
    render(
      <AttentionDock
        approvals={[approval()]}
        pendingDecision={undefined}
        onApprove={vi.fn()}
        onDeny={onDeny}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "拒绝" }));
    await userEvent.click(screen.getByRole("button", { name: "确认拒绝" }));
    expect(onDeny).toHaveBeenCalledWith(
      "a1",
      "用户在 Longo Code 中拒绝了此操作",
    );
  });

  test("presents the workspace root as product language instead of cwd punctuation", () => {
    render(
      <AttentionDock
        approvals={[approval()]}
        pendingDecision={undefined}
        onApprove={vi.fn()}
        onDeny={vi.fn(async () => true)}
      />,
    );

    expect(screen.getByText("项目根目录")).toBeTruthy();
    expect(screen.queryByText("cwd: .")).toBeNull();
  });

  test("keeps a long command compact while preserving the complete auditable call", async () => {
    const longCommand = `$ printf '${"segment ".repeat(80)}tail-sentinel'`;
    render(
      <AttentionDock
        approvals={[{ ...approval(), summary: longCommand, command: JSON.stringify({
          argv: ["printf", `${"segment ".repeat(80)}tail-sentinel`],
        }) }]}
        pendingDecision={undefined}
        onApprove={vi.fn()}
        onDeny={vi.fn(async () => true)}
      />,
    );

    const summary = document.querySelector("[data-approval-summary]");
    expect(summary?.classList.contains("line-clamp-2")).toBe(true);
    expect(summary?.classList.contains("font-[var(--font-mono)]")).toBe(true);
    expect(summary?.textContent).toContain("命令预览已截断");
    expect(summary?.textContent).not.toContain("tail-sentinel");
    expect(document.querySelector("details code")).toBeNull();
    await userEvent.click(screen.getByText("查看命令与安全详情"));
    expect(document.querySelector("details code")?.textContent)
      .toContain("tail-sentinel");
  });
});

function approval(): ApprovalRow {
  return {
    id: "approval:a1",
    kind: "approval",
    sessionId: "session_1",
    runId: "run_1",
    occurredAt: "2026-08-16T10:00:00Z",
    approvalId: "a1",
    toolCallId: "call_1",
    toolName: "run_command",
    title: "Agent 请求执行 run_command",
    command: '{"argv":["mvn","test"]}',
    effect: "LOCAL_COMMAND",
    scope: "workspace",
    expiresAt: "2026-08-16T10:01:00Z",
    argumentsSha256: "a".repeat(64),
    summary: "$ mvn test",
    targets: ["cwd: ."],
    cautions: [],
    sessionGrant: {
      scopeId: `grant_${"b".repeat(32)}`,
      kind: "EXACT_CALL",
      label: "This exact run_command call in this Runtime Session",
      lifetime: "RUNTIME_SESSION",
    },
    projectGrant: {
      scopeId: `grant_${"c".repeat(32)}`,
      kind: "EXACT_CALL",
      label: "This exact run_command call in this canonical workspace",
      lifetime: "PROJECT",
    },
    status: "pending",
    executionStatus: "waiting",
  };
}
