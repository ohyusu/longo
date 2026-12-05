import type { CodeHighlighterPlugin } from "@streamdown/code";
import type { ReactNode } from "react";
import { act, render, screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import MarkdownRenderer from "@/foundation/markdown/markdown-renderer";

const { loadHighlighter } = vi.hoisted(() => ({ loadHighlighter: vi.fn() }));
vi.mock("@/foundation/markdown/code-highlighter", () => ({
  loadCodeHighlighter: loadHighlighter,
}));
vi.mock("streamdown", () => ({
  defaultRehypePlugins: {},
  Streamdown: ({ children, plugins }: {
    children: ReactNode;
    plugins: { code?: CodeHighlighterPlugin };
  }) => <pre data-code-highlighter={plugins.code === undefined ? "plain" : "ready"}>{children}</pre>,
}));

test("a failed optional highlighter leaves code readable and the next mount retries loading", async () => {
  loadHighlighter.mockRejectedValueOnce(new Error("Highlighter chunk unavailable"))
    .mockResolvedValueOnce({ name: "shiki", type: "code-highlighter" });
  const markdown = "\u0060\u0060\u0060ts\nconst original = 1;\n\u0060\u0060\u0060";
  const surface = (key: string) => <MarkdownRenderer key={key} markdown={markdown} streaming={false} />;
  const view = render(surface("initial"));
  await act(async () => { await vi.dynamicImportSettled(); });
  expect(screen.getByText(/const original = 1;/u).textContent).toBe(markdown);
  expect(document.querySelector("[data-code-highlighter]")?.getAttribute("data-code-highlighter")).toBe("plain");
  view.rerender(surface("retry"));
  await waitFor(() => expect(loadHighlighter).toHaveBeenCalledTimes(2));
  await waitFor(() => expect(document.querySelector("[data-code-highlighter]")
    ?.getAttribute("data-code-highlighter")).toBe("ready"));
  expect(screen.getByText(/const original = 1;/u).textContent).toBe(markdown);
});
