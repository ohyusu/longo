import { describe, expect, test } from "vitest";
import { bundledLanguages, bundledThemes, createHighlighter } from "@/foundation/diff/pierre-shiki";
import { pierreThemes, shikiThemes } from "@/foundation/diff/pierre-themes";
import { SUPPORTED_CODE_LANGUAGES } from "@/foundation/markdown/code-highlighter";

describe("Pierre syntax bundle boundary", () => {
  test("keeps a broad coding language catalog without the full Shiki registry", () => {
    expect(Object.keys(bundledLanguages)).toEqual(expect.arrayContaining([
      "java", "kotlin", "typescript", "python", "go", "rust", "cpp", "csharp",
      "swift", "shellscript", "sql", "docker", "hcl", "yaml",
    ]));
    expect(Object.keys(bundledLanguages)).toHaveLength(44);
    expect(Object.keys(bundledLanguages)).toEqual([...SUPPORTED_CODE_LANGUAGES]);
    expect("emacs-lisp" in bundledLanguages).toBe(false);
    expect("wolfram" in bundledLanguages).toBe(false);
  });

  test("exposes only product-selected Shiki themes to Pierre", () => {
    expect(Object.keys(bundledThemes).sort()).toEqual([
      "github-dark",
      "github-dark-high-contrast",
      "github-light",
      "github-light-high-contrast",
    ]);
    expect(shikiThemes.getThemeNames()).toEqual([
      "github-light-high-contrast",
      "github-dark-high-contrast",
    ]);
    expect(pierreThemes.getThemeNames()).toEqual([]);
  });

  test("retains Shiki's bundled highlighter contract for registered languages", async () => {
    const highlighter = await createHighlighter({
      engine: (await import("shiki/engine/javascript")).createJavaScriptRegexEngine(),
      langs: ["java"],
      themes: ["github-light", "github-dark"],
    });
    try {
      const result = highlighter.codeToTokens("class Main {}", {
        lang: "java",
        themes: { light: "github-light", dark: "github-dark" },
      });
      expect(result.tokens.flat().map(token => token.content).join(""))
        .toBe("class Main {}");
    } finally {
      highlighter.dispose();
    }
  });
});
