import { render, screen } from "@testing-library/react";
import { describe, expect, test, vi } from "vitest";
import { MarkdownView } from "@/foundation/markdown/markdown-view";

vi.mock("@/foundation/markdown/markdown-renderer", () => ({
  default: ({ markdown }: { markdown: string }) => <div data-testid="parsed">{markdown}</div>,
}));

describe("settled Markdown paragraphs", () => {
  test("renders plain text and short inline code without loading the parser", () => {
    const { container, rerender } = render(<MarkdownView markdown="Review complete." />);
    expect(container.querySelector("p")?.textContent).toBe("Review complete.");
    rerender(<MarkdownView markdown="核对 `OrderService` 和 `retry()`。" />);
    expect(container.querySelector("p")?.textContent).toBe("核对 OrderService 和 retry()。");
    expect([...container.querySelectorAll("code")].map((code) => code.textContent))
      .toEqual(["OrderService", "retry()"]);
    expect(screen.queryByTestId("parsed")).toBeNull();
  });

  test.each([
    "1. ordered list", "www.example.com", "foo@example.com", "a &amp; b",
    "    indented code", "a\nb", "[file](path)", "**bold**", "unmatched `code",
    "`a``b`", "two ` code ` spaces", "- item",
  ])("preserves full Markdown parsing for %j", async (markdown) => {
    render(<MarkdownView markdown={markdown} />);
    expect((await screen.findByTestId("parsed")).textContent).toBe(markdown);
  });
});
