import type { ProjectView, SessionView } from "@ohyusu/longo-app-client/projection";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, test, vi } from "vitest";
import { ProjectPickerDialog } from "@/product/session/project-picker-dialog";

const session: SessionView = {
  id: "task_durable",
  title: "审查 Durable 恢复",
  executionEnvironment: "local",
  repository: "compileflow",
  branch: "main",
  updatedAt: "2026-08-14T12:20:00Z",
  phase: "completed",
  provider: "deepseek",
  model: "deepseek-v4-flash",
  reasoningEffort: "high",
  continuation: "NORMAL",
  forkedFromSessionId: "",
  forkedFromVersion: 0,
  taskOutcome: "changes-ready",
  workThreadState: "ready-for-review",
};

describe("ProjectPickerDialog", () => {
  test("searches the complete recent-project list instead of the sidebar cap", async () => {
    const openProject = vi.fn(async () => true);
    const close = vi.fn();
    render(
      <ProjectPickerDialog
        open
        onOpenChange={close}
        current={{ path: "/work/current", name: "current", branch: "main" }}
        recentProjects={Array.from({ length: 10 }, (_, index) => ({
          path: `/work/project-${index}`,
          name: `project-${index}`,
          lastOpenedAt: `2026-08-${String(index + 1).padStart(2, "0")}T00:00:00.000Z`,
        }))}
        projects={[]}
        disabled={false}
        onOpenProject={openProject}
        onBrowse={async () => false}
      />,
    );

    const search = screen.getByRole("textbox", { name: "搜索项目名称或路径…" });
    await waitFor(() => expect(document.activeElement).toBe(search));
    await userEvent.type(search, "project-9");
    expect(screen.queryByText("project-0")).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: /project-9/u }));

    expect(openProject).toHaveBeenCalledWith("/work/project-9");
    expect(close).toHaveBeenCalledWith(false);
  });

  test("keeps Java-catalog projects visible and explains native confirmation", () => {
    const projects: readonly ProjectView[] = [{
      workspacePath: "/work/catalog-only",
      name: "catalog-only",
      updatedAt: "2026-08-01T00:00:00.000Z",
      sessions: [session],
    }];
    render(
      <ProjectPickerDialog
        open
        onOpenChange={() => undefined}
        current={{ path: "/work/current", name: "current", branch: "main" }}
        recentProjects={[]}
        projects={projects}
        disabled={false}
        onOpenProject={async () => false}
        onBrowse={async () => false}
      />,
    );

    expect(screen.getByRole("button", { name: /catalog-only/u })).toBeTruthy();
    expect(screen.getByText("需要确认目录")).toBeTruthy();
  });

  test("keeps distinct canonical POSIX projects selectable with their exact paths", async () => {
    const literalBackslash = "/tmp/project\\repo";
    const nestedDirectory = "/tmp/project/repo";
    const openProject = vi.fn(async () => false);
    render(
      <ProjectPickerDialog
        open
        onOpenChange={() => undefined}
        current={{ path: "/work/current", name: "current", branch: "main" }}
        recentProjects={[]}
        projects={[
          { workspacePath: literalBackslash, name: "literal-backslash", updatedAt: "2026-08-01T00:00:00.000Z", sessions: [] },
          { workspacePath: nestedDirectory, name: "nested-directory", updatedAt: "2026-08-01T00:00:00.000Z", sessions: [] },
        ]}
        disabled={false}
        onOpenProject={openProject}
        onBrowse={async () => false}
      />,
    );

    const literalProject = screen.getByRole("button", { name: /literal-backslash/u });
    const nestedProject = screen.getByRole("button", { name: /nested-directory/u });
    await userEvent.click(literalProject);
    await waitFor(() => expect(nestedProject.hasAttribute("disabled")).toBe(false));
    await userEvent.click(nestedProject);

    expect(openProject.mock.calls).toEqual([[literalBackslash], [nestedDirectory]]);
  });

  test("routes folder browsing through the same settled dialog action", async () => {
    const browse = vi.fn(async () => true);
    const close = vi.fn();
    render(
      <ProjectPickerDialog
        open
        onOpenChange={close}
        current={{ path: "/work/current", name: "current", branch: "main" }}
        recentProjects={[]}
        projects={[]}
        disabled={false}
        onOpenProject={async () => false}
        onBrowse={browse}
      />,
    );

    await userEvent.click(screen.getByRole("button", { name: "选择其他文件夹…" }));
    expect(browse).toHaveBeenCalledOnce();
    expect(close).toHaveBeenCalledWith(false);
  });
});
