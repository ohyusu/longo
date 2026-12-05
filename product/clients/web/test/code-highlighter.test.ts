import { describe, expect, test, vi } from "vitest";
import type { CodeHighlighterPlugin, HighlightResult } from "@streamdown/code";
import {
  createBoundedCodeHighlighter,
  loadCodeHighlighter,
  normalizeCodeLanguage,
  plainCode,
  SUPPORTED_CODE_LANGUAGES,
} from "@/foundation/markdown/code-highlighter";

function highlight(plugin: CodeHighlighterPlugin, code: string, language = "java"): Promise<HighlightResult> {
  return new Promise(resolve => {
    const ready = plugin.highlight({ code, language: language as "java", themes: plugin.getThemes() }, resolve);
    if (ready !== null) resolve(ready);
  });
}
const text = (result: HighlightResult) => result.tokens.map(line => line.map(token => token.content).join("")).join("\n");

describe("bounded Markdown code projection", () => {
  test("never substitutes code with the same prefix, suffix and length", async () => {
    const plugin = await loadCodeHighlighter();
    const wrap = (value: number) => "//" + "a".repeat(100) + `\nconst value = ${value};\n//` + "z".repeat(100);
    expect(text(await highlight(plugin, wrap(1), "javascript"))).toBe(wrap(1));
    expect(text(await highlight(plugin, wrap(2), "javascript"))).toBe(wrap(2));
    expect(plugin.supportsLanguage("js" as "javascript")).toBe(true);
  });

  test("covers common coding stacks, normalizes aliases and rejects unknown grammars", async () => {
    const plugin = await loadCodeHighlighter();
    expect(SUPPORTED_CODE_LANGUAGES).toEqual(expect.arrayContaining([
      "java", "kotlin", "typescript", "python", "go", "rust", "cpp", "csharp",
      "swift", "shellscript", "sql", "docker", "hcl", "yaml",
    ]));
    expect(normalizeCodeLanguage(" TS ")).toBe("typescript");
    expect(normalizeCodeLanguage("Dockerfile")).toBe("docker");
    expect(normalizeCodeLanguage("zsh")).toBe("bash");
    expect(normalizeCodeLanguage("brainfuck")).toBeNull();
    expect(plugin.supportsLanguage("kts" as "kotlin")).toBe(true);
    expect(plugin.supportsLanguage("brainfuck" as "java")).toBe(false);
    expect(text(await highlight(plugin, "+++ b/file\n+new", "diff"))).toBe("+++ b/file\n+new");
    expect(text(await highlight(plugin, "keep();", "brainfuck"))).toBe("keep();");
  });

  test("shares pending requests and refreshes LRU order", async () => {
    const tokenize = vi.fn(async ({ code }: { code: string }) => plainCode(code));
    const plugin = createBoundedCodeHighlighter(tokenize, () => ["java"], () => true, { entries: 2, bytes: 100_000 });
    await Promise.all([highlight(plugin, "a"), highlight(plugin, "a")]);
    expect(tokenize).toHaveBeenCalledTimes(1);
    await highlight(plugin, "b");
    await highlight(plugin, "a");
    await highlight(plugin, "c");
    await highlight(plugin, "a");
    expect(tokenize).toHaveBeenCalledTimes(3);
    await highlight(plugin, "b");
    expect(tokenize).toHaveBeenCalledTimes(4);
  });

  test("does not retain results larger than the cache byte budget", async () => {
    const tokenize = vi.fn(async ({ code }: { code: string }) => plainCode(code));
    const plugin = createBoundedCodeHighlighter(tokenize, () => ["java"], () => true, { entries: 100, bytes: 1 });
    await highlight(plugin, "class Main {}");
    await highlight(plugin, "class Main {}");
    expect(tokenize).toHaveBeenCalledTimes(2);
  });

  test("evicts by byte weight even before the entry limit and distinguishes themes", async () => {
    const tokenize = vi.fn(async ({ code }: { code: string }) => plainCode(code));
    const plugin = createBoundedCodeHighlighter(tokenize, () => ["java"], () => true, { entries: 100, bytes: 500 });
    await highlight(plugin, "a");
    await highlight(plugin, "b");
    await highlight(plugin, "a");
    expect(tokenize).toHaveBeenCalledTimes(3);
    const themed = createBoundedCodeHighlighter(tokenize, () => ["java"], () => true);
    await highlight(themed, "a");
    await new Promise(resolve => themed.highlight({code:"a", language:"java", themes:["github-light-high-contrast", "github-dark"]}, resolve));
    expect(tokenize).toHaveBeenCalledTimes(5);
  });

  test("preserves all text for large, long-line and unknown blocks without tokenizing", async () => {
    const tokenize = vi.fn(async ({ code }: { code: string }) => plainCode(code));
    const plugin = createBoundedCodeHighlighter(tokenize, () => ["java"], lang => lang === "java");
    for (const code of ["x".repeat(2001), "line\n".repeat(4000)]) {
      expect(text(await highlight(plugin, code))).toBe(code);
    }
    expect(text(await highlight(plugin, "a\n\n", "unknown"))).toBe("a\n\n");
    expect(tokenize).not.toHaveBeenCalled();
  });

  test("bounds pending work and retains exact code if tokenizing fails", async () => {
    let release!: () => void;
    const gate = new Promise<void>(resolve => { release = resolve; });
    const tokenize = vi.fn(async ({ code }: { code: string }) => { await gate; return plainCode(code); });
    const plugin = createBoundedCodeHighlighter(tokenize, () => ["java"], () => true);
    const results = Array.from({ length: 30 }, (_, i) => highlight(plugin, String(i)));
    await Promise.resolve();
    expect(tokenize).toHaveBeenCalledTimes(16);
    release();
    expect((await Promise.all(results)).map(text)).toEqual(Array.from({length:30}, (_, i) => String(i)));
    const failing = createBoundedCodeHighlighter(async () => { throw new Error("grammar unavailable"); }, () => ["java"], () => true);
    expect(text(await highlight(failing, "class Main {}"))).toBe("class Main {}");
  });
});
