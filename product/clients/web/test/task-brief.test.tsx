import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { TaskBriefBar } from "@/product/task/task-brief";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { describe, expect, test, vi } from "vitest";

describe("TaskBriefBar", () => {
  test("edits the Java-revisioned task contract without inventing completion state", async () => {
    const fixture = createWorkbenchFixture();
    const saved: Array<typeof fixture.taskBrief> = [];
    const onSave = vi.fn(async (brief: typeof fixture.taskBrief) => {
      saved.push(brief);
      return true;
    });
    const view = render(
      <ProductI18nProvider locale="zh-CN">
        <TaskBriefBar
          brief={fixture.taskBrief}
          editingDisabled={false}
          onSave={onSave}
        />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("heading", { name: "目标" })).toBeTruthy();
    expect(screen.getByText(/修复订单重试/u)).toBeTruthy();
    expect(screen.getByText("2 项成功标准")).toBeTruthy();

    await userEvent.click(screen.getByRole("button", { name: "编辑目标" }));
    const objective = screen.getByRole("textbox", { name: "目标" });
    await userEvent.clear(objective);
    await userEvent.type(objective, "证明订单重试上下文始终一致");
    const evidenceBindings = screen.getAllByRole("checkbox", { name: "已由当前检查结果确认" });
    expect(document.querySelectorAll(
      '[data-task-criterion-evidence-binding="current-verification"]',
    )).toHaveLength(2);
    await userEvent.click(evidenceBindings[1]!);
    view.rerender(
      <ProductI18nProvider locale="zh-CN">
        <TaskBriefBar
          brief={{
            ...fixture.taskBrief,
            successCriteria: fixture.taskBrief.successCriteria.map((item) => ({ ...item })),
          }}
          editingDisabled={false}
          onSave={onSave}
        />
      </ProductI18nProvider>,
    );
    await userEvent.click(screen.getByRole("button", { name: "保存目标" }));

    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
    expect(saved[0]).toMatchObject({
      sessionId: "session-current",
      revision: 3,
      objective: "证明订单重试上下文始终一致",
      successCriteria: [
        { evidenceBinding: "NONE" },
        { evidenceBinding: "CURRENT_VERIFICATION", evidenceStatus: "UNKNOWN" },
      ],
    });
  });

  test("keeps the goal discoverable while a run makes it read-only", async () => {
    const fixture = createWorkbenchFixture();
    const onSave = vi.fn(async () => true);
    render(
      <ProductI18nProvider locale="zh-CN">
        <TaskBriefBar
          presentation="button"
          brief={fixture.taskBrief}
          editingDisabled
          onSave={onSave}
        />
      </ProductI18nProvider>,
    );

    const trigger = screen.getByRole("button", { name: "查看目标" });
    expect(trigger.textContent).toContain("目标");
    expect(trigger.hasAttribute("disabled")).toBe(false);

    await userEvent.click(trigger);
    expect(screen.getByRole("heading", { name: "任务目标" })).toBeTruthy();
    expect(screen.getByRole("textbox", { name: "目标" }).hasAttribute("readonly")).toBe(true);
    expect(screen.queryByRole("button", { name: "保存目标" })).toBeNull();
    expect(onSave).not.toHaveBeenCalled();
  });

  test("opens and saves the selected Session when another Session has the same brief revision", async () => {
    const fixture = createWorkbenchFixture();
    const first = { ...fixture.taskBrief, sessionId: "session_a", revision: 1, objective: "Session A objective" };
    const second = { ...fixture.taskBrief, sessionId: "session_b", revision: 1, objective: "Session B objective" };
    const onSave = vi.fn(async (_brief: typeof fixture.taskBrief) => true);
    const view = render(
      <ProductI18nProvider locale="zh-CN">
        <TaskBriefBar presentation="button" brief={first} editingDisabled={false} onSave={onSave} />
      </ProductI18nProvider>,
    );
    await userEvent.click(screen.getByRole("button", { name: "查看目标" }));
    expect((screen.getByRole("textbox", { name: "目标" }) as HTMLTextAreaElement).value)
      .toBe("Session A objective");
    await userEvent.click(screen.getByRole("button", { name: "取消" }));
    view.rerender(
      <ProductI18nProvider locale="zh-CN">
        <TaskBriefBar presentation="button" brief={second} editingDisabled={false} onSave={onSave} />
      </ProductI18nProvider>,
    );
    await userEvent.click(screen.getByRole("button", { name: "查看目标" }));
    expect((screen.getByRole("textbox", { name: "目标" }) as HTMLTextAreaElement).value)
      .toBe("Session B objective");
    await userEvent.click(screen.getByRole("button", { name: "保存目标" }));
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
    expect(onSave).toHaveBeenCalledWith(expect.objectContaining({
      sessionId: "session_b", revision: 1, objective: "Session B objective",
    }));
  });

  test("closes after the authoritative revision advances during save", async () => {
    const fixture = createWorkbenchFixture();
    function Harness() {
      const [brief, setBrief] = useState(fixture.taskBrief);
      return (
        <ProductI18nProvider locale="zh-CN">
          <textarea aria-label="Composer" defaultValue="ambient composer" />
          <TaskBriefBar
            brief={brief}
            editingDisabled={false}
            onSave={async (draft) => {
              setBrief({ ...draft, revision: draft.revision + 1 });
              return true;
            }}
          />
        </ProductI18nProvider>
      );
    }
    render(<Harness />);

    await userEvent.click(screen.getByRole("button", { name: "编辑目标" }));
    await userEvent.click(screen.getByRole("button", { name: "保存目标" }));

    await waitFor(() => expect(screen.queryByRole("heading", { name: "编辑目标" })).toBeNull());
    expect(document.querySelector("[role='dialog'][data-open] [data-task-brief-dialog]")).toBeNull();
    expect(screen.getByRole("textbox", { name: "Composer" })).toBeTruthy();
  });
});
