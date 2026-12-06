import { act, render, screen } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import PierreDiffRenderer from "@/foundation/diff/pierre-diff-renderer";

const { preloadHighlighter, rerender } = vi.hoisted(() => ({
  preloadHighlighter: vi.fn<() => Promise<void>>(),
  rerender: vi.fn(),
}));

vi.mock("@pierre/diffs", () => ({
  getFiletypeFromFileName: () => "java",
  preloadHighlighter,
}));

vi.mock("@pierre/diffs/react", async () => {
  const { createElement, useLayoutEffect, useRef } = await import("react");
  return {
    WorkerPoolContextProvider: () => null,
    PatchDiff({ options }: {
      options: { onPostRender(node: HTMLElement, instance: unknown, phase: string): void };
    }) {
      const host = useRef<HTMLElement>(null);
      useLayoutEffect(() => {
        const node = host.current!;
        const shadow = node.attachShadow({ mode: "open" });
        const instance = {
          fileDiff: { name: "Review.java" },
          rerender() {
            rerender();
            const line = document.createElement("span");
            line.dataset.line = "1";
            shadow.append(line);
            options.onPostRender(node, instance, "update");
          },
        };
        options.onPostRender(node, instance, "mount");
        return () => options.onPostRender(node, instance, "unmount");
      }, []);
      return createElement("diffs-container", { ref: host });
    },
  };
});

test("renders the first interactive diff after a cold highlighter becomes ready", async () => {
  let release!: () => void;
  preloadHighlighter.mockReturnValue(new Promise<void>((resolve) => { release = resolve; }));
  const { container } = render(<PierreDiffRenderer patch="a small edit" pendingFallback={<span>Loading</span>} />);
  expect(screen.getByText("Loading").isConnected).toBe(true);
  expect(rerender).not.toHaveBeenCalled();

  await act(async () => { release(); });
  expect(rerender).toHaveBeenCalledTimes(1);
  expect(container.querySelector("diffs-container")?.shadowRoot?.querySelector("[data-line]")).toBeTruthy();
  expect(screen.queryByText("Loading")).toBeNull();
});
