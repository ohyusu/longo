import { describe, expect, test } from "vitest";
import { readFile } from "node:fs/promises";
import { join } from "node:path";

describe("static startup shell", () => {
  test("paints a same-origin system-themed surface before the Product projection is ready", async () => {
    const [html, themeScript, stylesheet] = await Promise.all([
      readFile(join(process.cwd(), "index.html"), "utf8"),
      readFile(join(process.cwd(), "public/startup-theme.js"), "utf8"),
      readFile(join(process.cwd(), "public/startup.css"), "utf8"),
    ]);

    expect(html).toContain('<script src="/startup-theme.js"></script>');
    expect(html).toContain('<link rel="stylesheet" href="/startup.css" />');
    expect(html).toContain('class="startup-shell"');
    expect(html).toContain('aria-busy="true"');
    expect(html).not.toMatch(/<script(?![^>]+src=)[^>]*>/u);
    expect(themeScript).toContain('prefers-color-scheme: dark');
    expect(themeScript).not.toContain("localStorage");
    expect(stylesheet).toContain("prefers-reduced-motion: reduce");
    expect(stylesheet).not.toContain("url(");
  });
});
