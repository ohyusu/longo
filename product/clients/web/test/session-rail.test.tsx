import type { SessionView } from "@ohyusu/longo-app-client/projection";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { describe, expect, test, vi } from "vitest";
import { createProductI18n } from "@/product/i18n/product-i18n";
import { SessionRail, sessionUpdatedLabel } from "@/product/session/session-rail";
import { projectLocationQualifiers, sessionBranchLabel, workspacePathKey } from "@/product/session/session-presentation";

const sessions: readonly SessionView[] = [
  {
    id: "session_payment",
    title: "修复支付重试",
    executionEnvironment: "local",
    repository: "longo",
    branch: "main",
    updatedAt: "2026-08-16T10:00:00Z",
    phase: "completed",
    provider: "deepseek",
    model: "deepseek-v4-flash",
    reasoningEffort: "high",
    continuation: "NORMAL",
    forkedFromSessionId: "",
    forkedFromVersion: 0,
    taskOutcome: "changes-ready",
    workThreadState: "ready-for-review",
  },
  {
    id: "session_storage",
    title: "恢复存储迁移",
    executionEnvironment: "worktree",
    repository: "durable",
    branch: "feature/recovery",
    updatedAt: "2026-08-16T09:00:00Z",
    phase: "unknown",
    provider: "deepseek",
    model: "deepseek-v4-pro",
    reasoningEffort: "max",
    continuation: "RECOVERY_REQUIRED",
    forkedFromSessionId: "",
    forkedFromVersion: 0,
    taskOutcome: "unknown",
    workThreadState: "needs-you",
  },
];
const project = {
  name: "longo",
  repository: "/work/longo",
  branch: "main",
  dirty: true,
} as const;

describe("SessionRail search", () => {
  test.each([{ isComposing: true }, { keyCode: 229 }])("keeps search and its exact target while IME owns navigation keys (%j)", (composition) => {
    const select = vi.fn();
    const close = vi.fn();
    render(<SessionRail sessions={sessions} selectedSessionId="session_payment"
      onSelect={select} onNew={vi.fn()} searchOpen onSearchOpenChange={close} project={project} />);
    const input = screen.getByRole("textbox", { name: "搜索任务" }) as HTMLInputElement;
    fireEvent.change(input, { target: { value: "修复" } });
    const originalSelection = input.getAttribute("aria-activedescendant");
    fireEvent.keyDown(input, { key: "Escape", ...composition });
    fireEvent.keyDown(input, { key: "ArrowDown", ...composition });
    fireEvent.keyDown(input, { key: "Enter", ...composition });
    expect(close).not.toHaveBeenCalled();
    expect(select).not.toHaveBeenCalled();
    expect(input.value).toBe("修复");
    expect(input.getAttribute("aria-activedescendant")).toBe(originalSelection);
    fireEvent.keyDown(input, { key: "Enter" });
    expect(select).toHaveBeenCalledExactlyOnceWith("session_payment");
  });

  test("localizes an isolated checkout without discarding a real branch", () => {
    const i18n = createProductI18n("zh-CN");
    expect(sessionBranchLabel(i18n, sessions[1]!)).toBe("隔离工作区 · feature/recovery");
    expect(sessionBranchLabel(i18n, { ...sessions[1]!, branch: "Worktree" })).toBe("隔离工作区");
  });

  test("filters Java-authoritative summaries locally and closes without a dead action", async () => {
    const select = vi.fn();
    render(<SearchHarness onSelect={select} />);

    await userEvent.click(screen.getByRole("button", { name: "搜索任务" }));
    const search = screen.getByRole("textbox", { name: "搜索任务" });
    expect(document.activeElement).toBe(search);
    await userEvent.type(search, "feature/recovery");
    expect(screen.queryByText("修复支付重试")).toBeNull();
    expect(screen.getByText("恢复存储迁移")).toBeTruthy();

    await userEvent.keyboard("{Escape}");
    expect(screen.queryByRole("textbox", { name: "搜索任务" })).toBeNull();
    expect(screen.getByText("修复支付重试")).toBeTruthy();
    expect(screen.getByText("恢复存储迁移")).toBeTruthy();
    expect(screen.getByText("隔离工作区")).toBeTruthy();
    expect(screen.queryByText("Worktree")).toBeNull();
  });

  test("searches Java-projected tasks across projects and opens the exact result", async () => {
    const openRecent = vi.fn(async () => true);
    const onSearchOpenChange = vi.fn();
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen
        onSearchOpenChange={onSearchOpenChange}
        project={project}
        projects={[{
          workspacePath: "/work/compileflow",
          name: "compileflow",
          updatedAt: "2026-08-23T00:01:00.000Z",
          sessions: [{ ...sessions[0]!, id: "durable-review", title: "审查 Durable 恢复边界" }],
        }]}
        onOpenRecentProject={openRecent}
        onSwitchProject={() => undefined}
      />,
    );

    const search = screen.getByRole("textbox", { name: "搜索任务" });
    await userEvent.type(search, "Durable");
    const result = screen.getByRole("option", { name: /审查 Durable 恢复边界/u });
    expect(result.textContent).toContain("compileflow · main");
    await userEvent.keyboard("{ArrowDown}");
    expect(search.getAttribute("aria-activedescendant")).toBe(result.id);
    await userEvent.keyboard("{Enter}");

    expect(openRecent).toHaveBeenCalledWith("/work/compileflow", "durable-review");
    await waitFor(() => expect(onSearchOpenChange).toHaveBeenCalledWith(false));
  });

  test("keeps duplicate project names distinguishable across normalized Host paths", async () => {
    const search = vi.fn(async () => ({
      matches: [
        {
          workspacePath: "C:\\work\\alice\\repo\\",
          projectName: "repo",
          current: false,
          session: { ...sessions[0]!, id: "alice-task", title: "Alice task" },
        },
        {
          workspacePath: "C:/work/bob/repo",
          projectName: "repo",
          current: false,
          session: { ...sessions[0]!, id: "bob-task", title: "Bob task" },
        },
      ],
      totalMatches: 2,
      truncated: false,
    }));
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen
        onSearchOpenChange={() => undefined}
        onSearchProjectTasks={search}
        project={project}
        onOpenRecentProject={async () => true}
      />,
    );

    await userEvent.type(screen.getByRole("textbox", { name: "搜索任务" }), "task");
    const alice = await screen.findByRole("option", { name: /Alice task/u });
    const bob = screen.getByRole("option", { name: /Bob task/u });
    expect(alice.textContent).toContain("repo (…/alice)");
    expect(bob.textContent).toContain("repo (…/bob)");
  });

  test("searches the complete Java task directory beyond the loaded page", async () => {
    const hidden = { ...sessions[0]!, id: "session_hidden", title: "审查未加载的 Durable 任务" };
    const search = vi.fn(async () => ({
      matches: [{
        workspacePath: "/work/compileflow",
        projectName: "compileflow",
        current: false,
        session: hidden,
      }],
      totalMatches: 1,
      truncated: false,
    }));
    const openRecent = vi.fn(async () => true);
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen
        onSearchOpenChange={() => undefined}
        onSearchProjectTasks={search}
        project={project}
        onOpenRecentProject={openRecent}
      />,
    );

    await userEvent.type(screen.getByRole("textbox", { name: "搜索任务" }), "Durable");
    const result = await screen.findByRole("option", { name: /审查未加载的 Durable 任务/u });

    expect(search).toHaveBeenCalledWith("Durable", false);
    await userEvent.click(result);
    expect(openRecent).toHaveBeenCalledWith("/work/compileflow", "session_hidden");
  });

  test("formats recency in the selected product language", () => {
    const base = Date.parse("2026-08-16T10:00:00Z");
    expect(sessionUpdatedLabel(
      createProductI18n("zh-CN"),
      "2026-08-16T10:00:00Z",
      base + 3 * 60_000,
    )).toBe("3 分钟前");
    expect(sessionUpdatedLabel(
      createProductI18n("en-US"),
      "2026-08-16T10:00:00Z",
      base + 60 * 60_000,
    )).toBe("1 hour ago");
  });

  test("uses product model and localized reasoning labels in task details", () => {
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );
    const task = screen.getByRole("button", { name: /修复支付重试/u });
    expect(task.getAttribute("title")).toContain("DeepSeek V4 Flash");
    expect(task.getAttribute("title")).toContain("高");
    expect(task.getAttribute("title")).not.toContain(" · high");
  });

  test("warms a task Timeline from pointer or keyboard intent without selecting it", async () => {
    const prefetch = vi.fn();
    const select = vi.fn();
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={select}
        onPrefetch={prefetch}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const task = screen.getByRole("button", { name: /恢复存储迁移/u });
    await userEvent.hover(task);
    task.focus();

    expect(prefetch).toHaveBeenCalledWith("session_storage");
    expect(select).not.toHaveBeenCalled();
  });

  test("makes the bounded Java task directory explicit and loads the next authoritative page", async () => {
    const loadMore = vi.fn(async () => undefined);
    render(
      <SessionRail
        sessions={sessions}
        archivedSessions={[sessions[0]!]}
        activeSessionTotal={137}
        archivedSessionTotal={9}
        activeSessionsHaveMore
        archivedSessionsHaveMore
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        onLoadMoreSessions={loadMore}
        project={project}
      />,
    );

    expect(screen.getByRole("heading", { name: "任务 · 2/137" })).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "加载更早任务" }));
    expect(loadMore).toHaveBeenCalledWith(false);

    await userEvent.click(screen.getByRole("button", { name: "查看已归档任务" }));
    expect(screen.getByRole("heading", { name: "已归档 · 1/9" })).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "加载更早任务" }));
    expect(loadMore).toHaveBeenLastCalledWith(true);
  });

  test("keeps review, approval, failure, partial and unknown distinct from completion and activity", () => {
    const stateSessions: readonly SessionView[] = [
      sessionWithPhase("review", "completed"),
      sessionWithPhase("answered", "answered"),
      sessionWithPhase("approval", "waiting-for-approval"),
      sessionWithPhase("running", "running"),
      sessionWithPhase("failed", "failed", "RECOVERY_REQUIRED"),
      sessionWithPhase("partial", "partial"),
      sessionWithPhase("unknown", "unknown"),
    ];
    const { container } = render(
      <SessionRail
        sessions={stateSessions}
        selectedSessionId="approval"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    expect(container.querySelector('[data-session-phase="completed"][data-session-attention="review"]')).toBeTruthy();
    expect(container.querySelector('[data-session-phase="answered"]:not([data-session-attention])')).toBeTruthy();
    expect(container.querySelector('[data-session-phase="waiting-for-approval"][data-session-attention="approval"]')).toBeTruthy();
    expect(container.querySelector('[data-session-phase="running"]')).toBeTruthy();
    expect(container.querySelector('[data-session-phase="failed"][data-session-attention="failed"]')).toBeTruthy();
    expect(container.querySelector('[data-session-phase="partial"][data-session-attention="partial"]')).toBeTruthy();
    expect(container.querySelector('[data-session-phase="unknown"][data-session-attention="unknown"]')).toBeTruthy();
    const visiblePhaseLabels = container.querySelectorAll("[data-session-phase-label]");
    expect(visiblePhaseLabels).toHaveLength(7);
    expect([...visiblePhaseLabels].every((label) => !label.classList.contains("sr-only"))).toBe(true);
    expect(screen.getAllByText("正在处理").length).toBeGreaterThan(0);
    expect(screen.getAllByText("等你确认").length).toBeGreaterThan(0);
    expect(screen.getByText("结果待确认")).toBeTruthy();
    expect(container.querySelector('[data-session-continuation="RECOVERY_REQUIRED"]')).toBeTruthy();
    expect(screen.getByRole("heading", { name: "任务 · 7" })).toBeTruthy();
    expect(screen.queryByRole("heading", { name: /需要你处理|进行中/u })).toBeNull();
  });

  test("renames from an accessible per-session action without changing selection", async () => {
    const rename = vi.fn(async () => true);
    const select = vi.fn();
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={select}
        onNew={() => undefined}
        onRename={rename}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const actions = await screen.findByRole("button", {
      name: "“修复支付重试”的任务操作",
    });
    actions.focus();
    await userEvent.keyboard("{Enter}");
    await userEvent.click(await screen.findByRole("menuitem", { name: "重命名" }));
    const input = await screen.findByRole("textbox", { name: "任务名称" });
    expect((input as HTMLInputElement).value).toBe("修复支付重试");
    await userEvent.clear(input);
    await userEvent.type(input, "修复支付重试与恢复");
    await userEvent.click(screen.getByRole("button", { name: "保存名称" }));

    expect(rename).toHaveBeenCalledWith(
      "session_payment",
      "修复支付重试与恢复",
    );
    expect(select).not.toHaveBeenCalled();
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  test("keeps the user's name in place when the local Host does not accept it", async () => {
    const rename = vi.fn(async () => false);
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        onRename={rename}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(screen.getByRole("button", {
      name: "“修复支付重试”的任务操作",
    }));
    await userEvent.click(await screen.findByRole("menuitem", { name: "重命名" }));
    const input = screen.getByRole("textbox", { name: "任务名称" });
    await userEvent.clear(input);
    await userEvent.type(input, "仍需保存的名称");
    await userEvent.click(screen.getByRole("button", { name: "保存名称" }));

    expect(screen.getByRole("dialog", { name: "重命名任务" })).toBeTruthy();
    expect(screen.getByRole("alert").textContent).toContain("名称没有保存");
    expect((input as HTMLInputElement).value).toBe("仍需保存的名称");
    expect(input.getAttribute("aria-invalid")).toBe("true");
  });

  test("creates an independent task branch from a completed authoritative task", async () => {
    const fork = vi.fn(async () => true);
    const select = vi.fn();
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={select}
        onNew={() => undefined}
        onFork={fork}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(screen.getByRole("button", {
      name: "“修复支付重试”的任务操作",
    }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /创建任务分支/u }));

    await waitFor(() => expect(fork).toHaveBeenCalledWith("session_payment"));
    expect(select).not.toHaveBeenCalled();
  });

  test("returns from a task branch to its exact authoritative source", async () => {
    const select = vi.fn();
    const branch: SessionView = {
      ...sessions[0]!,
      id: "session_payment_branch",
      forkedFromSessionId: "session_payment",
      forkedFromVersion: 4,
    };
    render(
      <SessionRail
        sessions={[branch, ...sessions]}
        selectedSessionId={branch.id}
        onSelect={select}
        onNew={() => undefined}
        onFork={async () => true}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const branchRow = document.querySelector<HTMLElement>(`[data-session-id="${branch.id}"]`)!;
    await userEvent.click(within(branchRow).getByRole("button", {
      name: "“修复支付重试”的任务操作",
    }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /打开来源任务/u }));

    expect(select).toHaveBeenCalledWith("session_payment");
  });

  test("does not offer an unsafe latest-tip branch for incomplete or recovering work", async () => {
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_storage"
        onSelect={() => undefined}
        onNew={() => undefined}
        onFork={async () => true}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(screen.getByRole("button", {
      name: "“恢复存储迁移”的任务操作",
    }));
    expect((await screen.findByRole("menuitem", { name: /创建任务分支/u }))
      .hasAttribute("data-disabled")).toBe(true);
  });

  test("archives and restores through the explicit menu without selecting archived work", async () => {
    const archive = vi.fn(async () => true);
    const select = vi.fn();
    render(
      <SessionRail
        sessions={sessions}
        archivedSessions={[sessions[0]!]}
        selectedSessionId="session_payment"
        onSelect={select}
        onNew={() => undefined}
        onArchive={archive}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(await screen.findByRole("button", { name: "“修复支付重试”的任务操作" }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /归档任务/u }));
    await waitFor(() => expect(archive).toHaveBeenCalledWith("session_payment", true));

    await userEvent.click(screen.getByRole("button", { name: "查看已归档任务" }));
    await userEvent.click(screen.getByRole("button", { name: "“修复支付重试”的任务操作" }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /恢复到任务列表/u }));
    await waitFor(() => expect(archive).toHaveBeenCalledWith("session_payment", false));
    expect(select).not.toHaveBeenCalled();
  });

  test("makes an archived task row a direct restore-and-open action", async () => {
    const archive = vi.fn(async () => true);
    const restoreAndSelect = vi.fn(async () => true);
    const select = vi.fn();
    render(
      <SessionRail
        sessions={[]}
        archivedSessions={[sessions[0]!]}
        selectedSessionId=""
        onSelect={select}
        onNew={() => undefined}
        onArchive={archive}
        onRestoreAndSelect={restoreAndSelect}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "查看已归档任务" }));
    await userEvent.click(screen.getByRole("button", { name: /修复支付重试.*可审阅/u }));
    await waitFor(() => expect(restoreAndSelect).toHaveBeenCalledWith("session_payment"));
    expect(archive).not.toHaveBeenCalled();
    expect(select).not.toHaveBeenCalled();
  });

  test("keeps an archived row retryable when direct restore fails", async () => {
    const restoreAndSelect = vi.fn(async () => { throw new Error("temporary failure"); });
    render(
      <SessionRail
        sessions={[]}
        archivedSessions={[sessions[0]!]}
        selectedSessionId=""
        onSelect={() => undefined}
        onNew={() => undefined}
        onRestoreAndSelect={restoreAndSelect}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "查看已归档任务" }));
    const row = screen.getByRole("button", { name: /修复支付重试.*可审阅/u });
    await userEvent.click(row);
    await waitFor(() => expect(restoreAndSelect).toHaveBeenCalledWith("session_payment"));
    expect(row.getAttribute("aria-busy")).toBe("false");
    expect((row as HTMLButtonElement).disabled).toBe(false);
  });

  test("requires explicit destructive confirmation before deleting active or archived task history", async () => {
    const deleteSession = vi.fn(async () => true);
    render(
      <SessionRail
        sessions={sessions}
        archivedSessions={[sessions[1]!]}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        onDelete={deleteSession}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(await screen.findByRole("button", { name: "“修复支付重试”的任务操作" }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /删除任务/u }));
    expect(deleteSession).not.toHaveBeenCalled();
    expect(await screen.findByRole("heading", { name: "删除“修复支付重试”？" })).toBeTruthy();
    expect(screen.getByText(/不会还原项目中的代码改动/u)).toBeTruthy();
    expect(screen.queryByText(/专属工作区/u)).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "取消" }));
    expect(deleteSession).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole("button", { name: "查看已归档任务" }));
    await userEvent.click(await screen.findByRole("button", { name: "“恢复存储迁移”的任务操作" }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /删除任务/u }));
    expect(screen.getByText(/专属工作区、任务分支及其中尚未提交的改动/u)).toBeTruthy();
    await userEvent.click(screen.getByRole("button", { name: "永久删除" }));
    await waitFor(() => expect(deleteSession).toHaveBeenCalledWith("session_storage"));
    await waitFor(() => expect(screen.queryByRole("heading", { name: "删除“恢复存储迁移”？" })).toBeNull());
  });

  test("keeps a failed deletion open and restores the retry action", async () => {
    const deleteSession = vi.fn(async () => false);
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        onDelete={deleteSession}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "“修复支付重试”的任务操作" }));
    await userEvent.click(await screen.findByRole("menuitem", { name: /删除任务/u }));
    await userEvent.click(screen.getByRole("button", { name: "永久删除" }));

    await waitFor(() => expect(deleteSession).toHaveBeenCalledWith("session_payment"));
    expect(await screen.findByRole("heading", { name: "删除“修复支付重试”？" })).toBeTruthy();
    await waitFor(() => expect(screen.getByRole("button", { name: "永久删除" }).hasAttribute("disabled")).toBe(false));
  });

  test("disables deletion while the exact task is still running", async () => {
    render(
      <SessionRail
        sessions={[{ ...sessions[0]!, phase: "running" }]}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        onDelete={async () => true}
        deleteDisabled={(session) => session.phase === "running"}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "“修复支付重试”的任务操作" }));
    expect((await screen.findByRole("menuitem", { name: /删除任务/u }))
      .hasAttribute("data-disabled")).toBe(true);
  });

  test("restores and opens an exact current-project archived search result", async () => {
    const restoreAndSelect = vi.fn(async () => true);
    const select = vi.fn();
    const search = vi.fn(async () => ({
      matches: [{
        workspacePath: project.repository,
        projectName: project.name,
        current: true,
        session: sessions[0]!,
      }],
      totalMatches: 1,
      truncated: false,
    }));
    const onSearchOpenChange = vi.fn();
    render(
      <ArchivedSearchHarness
        onRestoreAndSelect={restoreAndSelect}
        onSearchProjectTasks={search}
        onSelect={select}
        onSearchOpenChangeObserved={onSearchOpenChange}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "查看已归档任务" }));
    await userEvent.click(screen.getByRole("button", { name: "搜索任务" }));
    await userEvent.type(screen.getByRole("textbox", { name: "搜索任务" }), "支付");
    const result = await screen.findByRole("option", { name: /修复支付重试/u });
    expect(result.hasAttribute("disabled")).toBe(false);
    expect(result.textContent).toContain("恢复并打开");
    await userEvent.click(result);

    await waitFor(() => expect(restoreAndSelect).toHaveBeenCalledWith("session_payment"));
    expect(select).not.toHaveBeenCalled();
    expect(onSearchOpenChange).toHaveBeenLastCalledWith(false);
  });

  test("keeps another project's archived search result non-actionable", async () => {
    const restoreAndSelect = vi.fn(async () => true);
    const search = vi.fn(async () => ({
      matches: [{
        workspacePath: "/work/other",
        projectName: "other",
        current: false,
        session: sessions[0]!,
      }],
      totalMatches: 1,
      truncated: false,
    }));
    render(
      <ArchivedSearchHarness
        onRestoreAndSelect={restoreAndSelect}
        onSearchProjectTasks={search}
        onSelect={() => undefined}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "查看已归档任务" }));
    await userEvent.click(screen.getByRole("button", { name: "搜索任务" }));
    await userEvent.type(screen.getByRole("textbox", { name: "搜索任务" }), "支付");
    const result = await screen.findByRole("option", { name: /修复支付重试/u });
    expect(result.hasAttribute("disabled")).toBe(true);
    expect(result.textContent).not.toContain("恢复并打开");
    expect(restoreAndSelect).not.toHaveBeenCalled();
  });

  test("keeps project as the first navigation level and switches through visible recent projects", async () => {
    const openRecent = vi.fn(async () => true);
    const browse = vi.fn();
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        recentProjects={[
          { path: project.repository, name: project.name, lastOpenedAt: "2026-08-23T00:02:00.000Z" },
          { path: "/work/compileflow", name: "compileflow", lastOpenedAt: "2026-08-23T00:01:00.000Z" },
        ]}
        onOpenRecentProject={openRecent}
        onSwitchProject={browse}
      />,
    );

    const projectNavigation = screen.getByRole("region", { name: "项目" });
    expect(projectNavigation.querySelector("[data-project-current]")).toBeTruthy();
    expect(screen.getByRole("button", { name: "打开其他项目…" })).toBeTruthy();
    const disclosure = screen.getByRole("button", { name: "收起 longo 的任务" });
    expect(disclosure.getAttribute("aria-expanded")).toBe("true");
    expect(disclosure.hasAttribute("data-project-disclosure")).toBe(true);
    await userEvent.click(screen.getByRole("button", { name: "compileflow" }));
    expect(openRecent).toHaveBeenCalledWith("/work/compileflow", undefined);
    expect(browse).not.toHaveBeenCalled();
  });

  test("renders one project row when recent state repeats the same workspace", () => {
    const { container } = render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        recentProjects={[
          { path: "/work/compileflow", name: "compileflow", lastOpenedAt: "2026-08-23T00:02:00.000Z" },
          { path: "/work/compileflow/", name: "compileflow", lastOpenedAt: "2026-08-22T00:02:00.000Z" },
        ]}
        onOpenRecentProject={async () => true}
        onSwitchProject={() => undefined}
      />,
    );

    expect(container.querySelectorAll('[data-project-path="/work/compileflow"]').length).toBe(1);
    expect(container.querySelectorAll('[data-project-path="/work/compileflow/"]').length).toBe(0);
  });

  test("keeps long task titles distinguishable with a second line and tooltip", () => {
    const title = "在当前空项目中实现可直接运行的完整编码代理并验证所有边界条件";
    const { container } = render(
      <SessionRail
        sessions={[{ ...sessions[0]!, title }]}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const taskButton = container.querySelector('[data-session-id="session_payment"] > button');
    const titleElement = container.querySelector('[data-session-id="session_payment"] [data-session-title]');
    expect(titleElement?.textContent).toBe(title);
    expect(titleElement?.getAttribute("title")).toBe(title);
    expect(titleElement?.getAttribute("class")).not.toContain("block");
    expect(taskButton?.getAttribute("class")).toContain("text-left");
  });

  test("distinguishes an operator-cancelled task from a failed task", () => {
    const { container } = render(
      <SessionRail
        sessions={[{ ...sessions[0]!, phase: "partial", taskOutcome: "cancelled", continuation: "RECOVERY_REQUIRED" }]}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );
    expect(screen.getByText("已取消")).toBeTruthy();
    expect(screen.queryByText("未完成")).toBeNull();
    expect(container.querySelector('[data-session-attention="cancelled"]')?.getAttribute("class"))
      .toContain("lucide-circle-stop");
  });

  test("disambiguates equal project basenames with the shortest unique parent path", () => {
    const firstPath = "/private/tmp/preview-a/coding-agent-sandbox";
    const secondPath = "/private/tmp/preview-b/coding-agent-sandbox";
    const currentPath = "/Users/alice/work/coding-agent-sandbox";
    expect([...projectLocationQualifiers([
      { path: firstPath, name: "coding-agent-sandbox" },
      { path: secondPath, name: "coding-agent-sandbox" },
      { path: "/Users/alice/work/coding-agent-sandbox", name: "nested-sandbox" },
      { path: "/Users/bob/work/coding-agent-sandbox", name: "nested-sandbox" },
    ])]).toEqual([
      [firstPath, "…/preview-a"],
      [secondPath, "…/preview-b"],
      ["/Users/alice/work/coding-agent-sandbox", "…/alice/work"],
      ["/Users/bob/work/coding-agent-sandbox", "…/bob/work"],
    ]);

    const { container } = render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={{ ...project, name: "coding-agent-sandbox", repository: currentPath }}
        recentProjects={[
          { path: firstPath, name: "coding-agent-sandbox", lastOpenedAt: "2026-08-23T00:02:00.000Z" },
          { path: secondPath, name: "coding-agent-sandbox", lastOpenedAt: "2026-08-23T00:01:00.000Z" },
        ]}
        onOpenRecentProject={async () => true}
        onSwitchProject={() => undefined}
      />,
    );

    expect([...container.querySelectorAll("[data-project-location-qualifier]")]
      .map((element) => element.textContent)).toEqual([
        "…/work",
        "…/preview-a",
        "…/preview-b",
      ]);
    expect([...container.querySelectorAll<HTMLElement>("[data-project-location-qualifier]")]
      .every((element) => element.style.direction === "rtl" && element.style.textAlign === "left"))
      .toBe(true);
  });

  test("preserves distinct canonical POSIX workspace paths containing backslashes", () => {
    const literalBackslash = "/tmp/project\\repo";
    const nestedDirectory = "/tmp/project/repo";

    expect(workspacePathKey(literalBackslash)).toBe(literalBackslash);
    expect(workspacePathKey(literalBackslash)).not.toBe(workspacePathKey(nestedDirectory));
    expect(workspacePathKey("C:\\work\\compileflow\\")).toBe("C:/work/compileflow");
  });

  test("treats slash, dot and parent-directory variants as one workspace", () => {
    expect(workspacePathKey("/work/foo/../compileflow/"))
      .toBe("/work/compileflow");
    expect(workspacePathKey("\\work\\compileflow\\"))
      .toBe("/work/compileflow");
    expect([...projectLocationQualifiers([
      { path: "/tmp/a/../compileflow", name: "compileflow" },
      { path: "/tmp/compileflow/", name: "compileflow" },
    ])]).toHaveLength(0);
  });

  test("keeps an untitled task identifiable in an inactive project preview", async () => {
    const { container } = render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        projects={[{
          workspacePath: "/work/other",
          name: "other",
          updatedAt: "2026-08-23T00:00:00.000Z",
          sessions: [{ ...sessions[0]!, id: "untitled-preview", title: "" }],
        }]}
        onOpenRecentProject={async () => true}
        onSwitchProject={() => undefined}
      />,
    );
    const disclosures = container.querySelectorAll<HTMLButtonElement>("[data-project-disclosure]");
    expect(disclosures.length).toBe(2);
    disclosures[1]?.click();
    await waitFor(() => expect(screen.getByText("未命名任务")).toBeTruthy());
  });

  test("keeps the Java-projected project catalog visible when this Host cannot switch projects", async () => {
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        projects={[{
          workspacePath: "/work/compileflow",
          name: "compileflow",
          updatedAt: "2026-08-23T00:01:00.000Z",
          sessions: [{ ...sessions[0]!, id: "durable-review", title: "审查 Durable 恢复边界" }],
        }]}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "展开 compileflow 的任务" }));
    const task = screen.getByText("审查 Durable 恢复边界").closest("[data-project-session-id]");
    expect(task?.getAttribute("aria-disabled")).toBe("true");
    expect(task?.tagName).toBe("DIV");
    expect(screen.getByRole("button", { name: /compileflow\s*仅桌面版/u })).toBeTruthy();
    expect(screen.getByText("浏览器入口仅连接当前项目；请在桌面版中切换到这个项目。")).toBeTruthy();
  });

  test("shows an explicit loading state while a task projection is being hydrated", () => {
    const { container } = render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        switchingSessionId="session_storage"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const switching = container.querySelector('[data-session-id="session_storage"]');
    expect(switching?.getAttribute("data-session-switching")).toBe("true");
    expect(switching?.querySelector("button")?.getAttribute("aria-busy")).toBe("true");
    expect(switching?.querySelector("button")?.hasAttribute("disabled")).toBe(true);
    expect(switching?.querySelector(".animate-spin")).toBeTruthy();
  });

  test("keeps Java-authoritative check readiness stable when task selection changes", () => {
    const projectedSessions = sessions.map((session) => session.id === "session_payment"
      ? { ...session, taskOutcome: "changes-need-verification" as const, workThreadState: "needs-you" as const }
      : session);
    const { container, rerender } = render(
      <SessionRail
        sessions={projectedSessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const current = container.querySelector('[data-session-id="session_payment"]');
    expect(current?.textContent).toContain("可审阅");
    expect(current?.querySelector('[data-session-attention="review"]')).toBeTruthy();
    expect(container.querySelector('[data-session-id="session_storage"]')?.textContent)
      .toContain("结果待确认");

    rerender(
      <SessionRail
        sessions={projectedSessions}
        selectedSessionId="session_storage"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );
    const inactive = container.querySelector('[data-session-id="session_payment"]');
    expect(inactive?.textContent).toContain("可审阅");
    expect(inactive?.querySelector('[data-session-attention="review"]')).toBeTruthy();
  });

  test("shows the current active phase ahead of a previous terminal verification outcome", () => {
    const runningAfterFailure: SessionView = {
      ...sessions[0]!,
      phase: "running",
      taskOutcome: "changes-verification-failed",
      workThreadState: "working",
    };
    const { container } = render(
      <SessionRail
        sessions={[runningAfterFailure]}
        selectedSessionId={runningAfterFailure.id}
        selectedSessionAttention="checks-failed"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const current = container.querySelector('[data-session-id="session_payment"]');
    expect(current?.textContent).toContain("正在处理");
    expect(current?.textContent).not.toContain("检查未通过");
    expect(current?.querySelector('[data-session-phase="running"]')).toBeTruthy();
    expect(current?.querySelector('[data-session-attention="checks-failed"]')).toBeNull();
  });

  test("opens one exact task from an inactive Java-projected project", async () => {
    const openRecent = vi.fn(async () => true);
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        projects={[{
          workspacePath: "/work/compileflow",
          name: "compileflow",
          updatedAt: "2026-08-23T00:01:00.000Z",
          sessions: [{ ...sessions[0]!, id: "durable-review", title: "审查 Durable 恢复边界" }],
        }]}
        recentProjects={[
          { path: "/work/compileflow", name: "compileflow", lastOpenedAt: "2026-08-23T00:01:00.000Z" },
        ]}
        onOpenRecentProject={openRecent}
        onSwitchProject={() => undefined}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "展开 compileflow 的任务" }));
    const task = screen.getByRole("button", { name: /审查 Durable 恢复边界/u });
    expect(task.textContent).toContain("可审阅");
    expect(task.querySelector('[data-project-session-status="completed"]')).toBeTruthy();
    await userEvent.click(task);
    expect(openRecent).toHaveBeenCalledWith("/work/compileflow", "durable-review");
  });

  test("preserves authoritative attention state inside an inactive project", async () => {
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        projects={[{
          workspacePath: "/work/compileflow",
          name: "compileflow",
          updatedAt: "2026-08-23T00:01:00.000Z",
          sessions: [{ ...sessions[1]!, id: "durable-recovery", title: "恢复 Durable 状态" }],
        }]}
        recentProjects={[
          { path: "/work/compileflow", name: "compileflow", lastOpenedAt: "2026-08-23T00:01:00.000Z" },
        ]}
        onOpenRecentProject={async () => true}
        onSwitchProject={() => undefined}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "展开 compileflow 的任务" }));
    const task = screen.getByRole("button", { name: /恢复 Durable 状态/u });
    expect(task.textContent).toContain("结果待确认");
    expect(task.querySelector('[data-session-attention="unknown"]')).toBeTruthy();
    expect(task.querySelector('[data-project-session-status="unknown"]')).toBeTruthy();
  });

  test("keeps task navigation subordinate to the current expandable project", async () => {
    render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
      />,
    );

    const currentProject = screen.getByRole("button", { name: "收起 longo 的任务" });
    expect(screen.getByRole("heading", { name: /任务/u })).toBeTruthy();
    await userEvent.click(currentProject);
    expect(currentProject.getAttribute("aria-expanded")).toBe("false");
    expect(screen.queryByRole("heading", { name: /任务/u })).toBeNull();
    await userEvent.click(currentProject);
    expect(screen.getByRole("heading", { name: /任务/u })).toBeTruthy();
  });

  test("expands the replacement project's tasks after the previous project was collapsed", async () => {
    const view = render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={{ name: "first-project", repository: "/work/first-project", branch: "main" }}
      />,
    );

    const firstProject = screen.getByRole("button", { name: "收起 first-project 的任务" });
    await userEvent.click(firstProject);
    expect(firstProject.getAttribute("aria-expanded")).toBe("false");

    view.rerender(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={{ name: "second-project", repository: "/work/second-project", branch: "feature" }}
      />,
    );

    await waitFor(() => expect(
      screen.getByRole("button", { name: "收起 second-project 的任务" }).getAttribute("aria-expanded"),
    ).toBe("true"));
    expect(screen.getByRole("heading", { name: /任务/u })).toBeTruthy();
  });

  test("keeps project switching visibly busy until the Desktop Host settles", () => {
    const { container } = render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        recentProjects={[]}
        onOpenRecentProject={async () => false}
        onSwitchProject={() => undefined}
        projectTransitioning
      />,
    );

    expect(screen.getByRole("button", { name: "打开其他项目…" }).hasAttribute("disabled")).toBe(true);
    expect(container.querySelector(".animate-spin")).toBeTruthy();
  });

  test("exposes an explicit isolated-task action and disables it with project navigation", async () => {
    const create = vi.fn();
    const view = render(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        recentProjects={[]}
        onOpenRecentProject={async () => false}
        onSwitchProject={() => undefined}
        onNewWorktree={create}
      />,
    );

    const action = screen.getByRole("button", { name: "在隔离工作区中新建任务" });
    expect(action.getAttribute("title")).toContain("未提交改动不会被复制");
    await userEvent.click(action);
    expect(create).toHaveBeenCalledOnce();

    view.rerender(
      <SessionRail
        sessions={sessions}
        selectedSessionId="session_payment"
        onSelect={() => undefined}
        onNew={() => undefined}
        searchOpen={false}
        onSearchOpenChange={() => undefined}
        project={project}
        recentProjects={[]}
        onOpenRecentProject={async () => false}
        onSwitchProject={() => undefined}
        onNewWorktree={create}
        projectSwitchDisabled
      />,
    );
    expect(screen.getByRole("button", { name: "在隔离工作区中新建任务" }).hasAttribute("disabled")).toBe(true);
  });
});

function sessionWithPhase(
  id: string,
  phase: SessionView["phase"],
  continuation: SessionView["continuation"] = "NORMAL",
): SessionView {
  const workThreadState: SessionView["workThreadState"] = phase === "running" || phase === "cancelling"
    ? "working" : phase === "completed" ? "ready-for-review" : phase === "answered" ? "done" : "needs-you";
  const taskOutcome: SessionView["taskOutcome"] = phase === "completed"
    ? "changes-ready" : phase === "answered" ? "answered" : phase === "unknown" ? "unknown"
      : phase === "failed" ? "failed" : phase === "partial" ? "incomplete" : "unavailable";
  return {
    id,
    title: id,
    executionEnvironment: "local",
    repository: "longo",
    branch: "main",
    updatedAt: "2026-08-16T10:00:00Z",
    phase,
    provider: "deepseek",
    model: "deepseek-v4-flash",
    reasoningEffort: "high",
    continuation,
    forkedFromSessionId: "",
    forkedFromVersion: 0,
    taskOutcome,
    workThreadState,
  };
}

function SearchHarness({ onSelect }: { readonly onSelect: (sessionId: string) => void }) {
  const [open, setOpen] = useState(false);
  return (
    <SessionRail
      sessions={sessions}
      selectedSessionId="session_payment"
      onSelect={onSelect}
      onNew={() => undefined}
      searchOpen={open}
      onSearchOpenChange={setOpen}
      project={project}
    />
  );
}

function ArchivedSearchHarness({
  onRestoreAndSelect,
  onSearchProjectTasks,
  onSelect,
  onSearchOpenChangeObserved,
}: {
  readonly onRestoreAndSelect: (sessionId: string) => Promise<boolean>;
  readonly onSearchProjectTasks: NonNullable<Parameters<typeof SessionRail>[0]["onSearchProjectTasks"]>;
  readonly onSelect: (sessionId: string) => void;
  readonly onSearchOpenChangeObserved?: (open: boolean) => void;
}) {
  const [open, setOpen] = useState(false);
  return (
    <SessionRail
      sessions={sessions}
      archivedSessions={[sessions[0]!]}
      selectedSessionId="session_storage"
      onSelect={onSelect}
      onNew={() => undefined}
      onRestoreAndSelect={onRestoreAndSelect}
      onSearchProjectTasks={onSearchProjectTasks}
      searchOpen={open}
      onSearchOpenChange={(next) => {
        setOpen(next);
        onSearchOpenChangeObserved?.(next);
      }}
      project={project}
    />
  );
}
