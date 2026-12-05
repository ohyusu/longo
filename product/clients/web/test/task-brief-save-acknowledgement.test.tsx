import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { TaskBriefBar } from "@/product/task/task-brief";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { describe, expect, test, vi } from "vitest";

describe("TaskBrief save acknowledgement", () => {
  test.each([false, true])(
    "keeps the latest visible objective after the original save settles (later edit: %s)",
    async (laterEdit) => {
      const user = userEvent.setup();
      const fixture = createWorkbenchFixture();
      type Brief = typeof fixture.taskBrief;
      let releaseReply!: () => void;
      const reply = new Promise<void>((resolve) => { releaseReply = resolve; });
      const submitted = vi.fn<(brief: Brief) => void>();
      const published: Brief[] = [];
      let saveCompletion: Promise<boolean> | undefined;

      function Harness() {
        const [brief, setBrief] = useState(fixture.taskBrief);
        const save = async (draft: Brief) => {
          submitted(draft);
          await reply;
          // The real runtime publishes result.brief before returning result.applied.
          // Match the existing authoritative-revision component test, while
          // holding only that normal reply long enough for real user input.
          const retained = { ...draft, revision: draft.revision + 1 };
          published.push(retained);
          setBrief(retained);
          return true;
        };
        return (
          <ProductI18nProvider locale="zh-CN">
            <TaskBriefBar
              brief={brief}
              editingDisabled={false}
              onSave={(draft) => {
                saveCompletion = save(draft);
                return saveCompletion;
              }}
            />
          </ProductI18nProvider>
        );
      }

      render(<Harness />);
      await user.click(screen.getByRole("button", { name: "编辑目标" }));
      const objective = screen.getByRole("textbox", { name: "目标" }) as HTMLTextAreaElement;
      await user.clear(objective);
      await user.type(objective, "保存原始任务目标");
      await user.click(screen.getByRole("button", { name: "保存目标" }));
      await waitFor(() => expect(submitted).toHaveBeenCalledTimes(1));
      expect(submitted.mock.calls[0]?.[0]).toMatchObject({
        sessionId: fixture.taskBrief.sessionId,
        revision: fixture.taskBrief.revision,
        objective: "保存原始任务目标",
      });
      expect(published).toHaveLength(0);

      if (laterEdit) {
        // A read-only control may reject this edit. If it accepts the input,
        // that visible draft must remain available after the older receipt.
        await user.type(objective, "，再补充未提交的新目标");
      }
      const visibleBeforeReceipt = objective.value;
      expect(submitted).toHaveBeenCalledTimes(1);
      expect(submitted.mock.calls[0]?.[0].objective).toBe("保存原始任务目标");

      await act(async () => {
        releaseReply();
        await saveCompletion;
      });
      await waitFor(() => expect(published).toHaveLength(1));
      expect(published[0]).toMatchObject({
        sessionId: fixture.taskBrief.sessionId,
        revision: fixture.taskBrief.revision + 1,
        objective: "保存原始任务目标",
      });

      const dialogWasOpenAfterReceipt =
        screen.queryByRole("textbox", { name: "目标" }) !== null;
      if (!laterEdit) expect(dialogWasOpenAfterReceipt).toBe(false);
      if (!dialogWasOpenAfterReceipt) {
        await user.click(screen.getByRole("button", { name: "编辑目标" }));
      }
      const visibleAfterReceipt =
        (screen.getByRole("textbox", { name: "目标" }) as HTMLTextAreaElement).value;
      expect(
        { visibleAfterReceipt },
        `The original acknowledged revision must not discard accepted edits; dialog stayed open: ${dialogWasOpenAfterReceipt}`,
      ).toEqual({ visibleAfterReceipt: visibleBeforeReceipt });
      expect(submitted).toHaveBeenCalledTimes(1);
    },
  );
});
