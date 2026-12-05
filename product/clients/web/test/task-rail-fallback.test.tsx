import { render, screen } from "@testing-library/react";
import { describe, expect, test } from "vitest";
import { TaskRailFallback } from "@/product/shell/workbench";

describe("TaskRailFallback", () => {
  test("keeps the task navigation legible while its feature chunk loads", () => {
    const { container } = render(
      <TaskRailFallback
        label="工作与项目"
        monogram="C"
        productName="Longo Code"
        newTaskLabel="新建任务"
        projectLabel="项目"
        taskLabel="任务"
        loadingLabel="正在加载…"
      />,
    );

    const navigation = screen.getByLabelText("工作与项目");
    expect(navigation.getAttribute("aria-busy")).toBe("true");
    expect(screen.getByText("新建任务")).toBeTruthy();
    expect(screen.getByRole("status").textContent).toContain("正在加载");
    expect(container.querySelectorAll("[class*='animate-pulse']")).toHaveLength(4);
    for (const label of ["Longo Code", "新建任务", "项目", "任务", "正在加载…"]) {
      expect(screen.getByText(label).closest("[class*='animate-pulse']")).toBeNull();
    }
  });
});
