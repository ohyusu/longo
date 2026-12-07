import { ProjectionStore, type AssistantMessageRow } from "@ohyusu/longo-app-client/projection";
import { act, render, screen } from "@testing-library/react";
import { Fragment, type ReactNode } from "react";
import { describe, expect, it, vi } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { TimelineView, type TimelineRenderItem } from "@/product/timeline/timeline-view";
import { ProjectionProvider, useProjectionWithoutLiveAssistantText } from "@/projection/react/projection-context";

const { renderList } = vi.hoisted(() => ({ renderList: vi.fn() }));
vi.mock("@/foundation/timeline/agent-timeline", () => ({
  AgentTimeline({ items, renderRow }: {
    items: readonly TimelineRenderItem[];
    renderRow: (row: TimelineRenderItem) => ReactNode;
  }) {
    renderList();
    return items.map((row) => <Fragment key={row.id}>{renderRow(row)}</Fragment>);
  },
}));

function TaskTimeline() {
  return <TimelineView projection={useProjectionWithoutLiveAssistantText()} />;
}

describe("volatile assistant text", () => {
  it.each(["final", "commentary"] as const)(
    "updates a %s row without rendering the history list again", (phase) => {
      const store = new ProjectionStore();
      const row: AssistantMessageRow = {
        id: "answer", kind: "assistant", sessionId: "task", runId: "run",
        occurredAt: "2026-08-02T10:00:00Z", phase, streaming: true, markdown: "First",
      };
      // The commentary row joins this earlier step in an expanded progress group.
      store.replaceAuthoritative({
        ...store.getSnapshot(), selectedSessionId: "task",
        committedRows: [{ ...row, id: "earlier", phase: "commentary", streaming: false, markdown: "History" }],
        liveAssistant: row,
      });
      render(<ProjectionProvider store={store}><ProductI18nProvider locale="en-US">
        <TaskTimeline />
      </ProductI18nProvider></ProjectionProvider>);
      expect(screen.getByText("First")).toBeTruthy();
      const initialRenders = renderList.mock.calls.length;
      act(() => store.appendAssistantDelta(row, " chunk"));
      expect(screen.getByText("First chunk")).toBeTruthy();
      expect(renderList.mock.calls.length).toBe(initialRenders);
      act(() => store.commitLiveAssistant({ ...row, phase: "final", markdown: "Saved" }));
      expect(screen.getByText("Saved")).toBeTruthy();
      expect(screen.queryByText("First chunk")).toBeNull();
      expect(renderList.mock.calls.length).toBeGreaterThan(initialRenders);
    },
  );
});
