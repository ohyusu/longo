import { describe, expect, test } from "vitest";
import { isPlainStreamingText } from "@/foundation/markdown/markdown-view";
import { needsCodeHighlighter } from "@/foundation/markdown/markdown-renderer";
import {
  markdownUrlTransform,
  safeExternalMarkdownUrl,
} from "@/foundation/markdown/markdown-security";

describe("Markdown code highlighter admission", () => {
  test("loads Shiki only for fenced code instead of ordinary prose or inline code", () => {
    expect(needsCodeHighlighter("普通回复，包含 `inline()`。")).toBe(false);
    expect(needsCodeHighlighter("```java\nclass Main {}\n```")).toBe(true);
    expect(needsCodeHighlighter("answer\n  ~~~json\n{}\n  ~~~")).toBe(true);
  });
});

describe("streaming Markdown admission", () => {
  test("keeps ordinary prose on the live text-node path", () => {
    expect(isPlainStreamingText("正在检查调用路径。\n接下来运行测试。"))
      .toBe(true);
  });

  test.each([
    "**重点**",
    "`OrderService`",
    "[查看结果](https://example.com)",
    "# 标题",
    "| 状态 | 结果 |",
    "<em>内容</em>",
    "\\* 转义内容",
  ])("routes possible Markdown through Streamdown: %s", (markdown) => {
    expect(isPlainStreamingText(markdown)).toBe(false);
  });
});

describe("Markdown URL admission", () => {
  test("admits only bounded absolute HTTP(S) links without embedded credentials", () => {
    expect(safeExternalMarkdownUrl("https://example.com/review?q=1")).toBe(
      "https://example.com/review?q=1",
    );
    expect(safeExternalMarkdownUrl("http://127.0.0.1:8080/result")).toBe(
      "http://127.0.0.1:8080/result",
    );
    expect(safeExternalMarkdownUrl("javascript:alert(1)")).toBeNull();
    expect(safeExternalMarkdownUrl("data:text/html,<script>alert(1)</script>")).toBeNull();
    expect(safeExternalMarkdownUrl("file:///Users/example/.ssh/id_ed25519")).toBeNull();
    expect(safeExternalMarkdownUrl("https://user:secret@example.com/")).toBeNull();
    expect(safeExternalMarkdownUrl("//tracker.example/pixel")).toBeNull();
    expect(safeExternalMarkdownUrl("README.md")).toBeNull();
    expect(safeExternalMarkdownUrl(`https://example.com/${"a".repeat(4_100)}`)).toBeNull();
  });

  test("never turns image or other resource attributes into network requests", () => {
    expect(markdownUrlTransform("https://example.com/docs", "href")).toBe(
      "https://example.com/docs",
    );
    expect(markdownUrlTransform("https://tracker.example/pixel", "src")).toBeNull();
  });
});
