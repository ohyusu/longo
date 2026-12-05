import { cjk } from "@streamdown/cjk";
import type { CodeHighlighterPlugin } from "@streamdown/code";
import { useEffect, useState } from "react";
import { Streamdown, defaultRehypePlugins, type Components } from "streamdown";
import { cx } from "../ui/cx";
import { markdownUrlTransform, SafeMarkdownLink } from "./markdown-security";

let codePlugin: Promise<CodeHighlighterPlugin> | undefined;

const markdownComponents = {
  a: SafeMarkdownLink,
} satisfies Components;

// Keep structural sanitization and the existing HTML policy, but let our final
// URL transform and link component own destinations: upstream hardening only
// understands web URLs, not task-scoped file intents (including :line links).
const markdownRehypePlugins = Object.entries(defaultRehypePlugins)
  .filter(([name]) => name !== "harden")
  .map(([name, plugin]) => name === "sanitize" && Array.isArray(plugin)
    ? [plugin[0], { ...plugin[1], protocols: { ...plugin[1].protocols, href: undefined } }] as typeof plugin
    : plugin);

export default function MarkdownRenderer({
  markdown,
  streaming,
  className,
}: {
  readonly markdown: string;
  readonly streaming: boolean;
  readonly className?: string;
}) {
  const needsCode = needsCodeHighlighter(markdown);
  const [highlighter, setHighlighter] = useState<CodeHighlighterPlugin>();
  useEffect(() => {
    if (!needsCode || highlighter !== undefined) return;
    let active = true;
    const loading = codePlugin ??= import("./code-highlighter").then((module) => module.loadCodeHighlighter());
    void loading.then((loaded) => {
      if (active) setHighlighter(loaded);
    }, () => {
      // Keep unhighlighted code readable and permit a later mount to retry.
      if (codePlugin === loading) codePlugin = undefined;
    });
    return () => {
      active = false;
    };
  }, [highlighter, needsCode]);
  return (
    <Streamdown
      className={cx("text-[0.92rem] leading-7 text-[var(--foreground)]", className)}
      plugins={highlighter === undefined ? { cjk } : { code: highlighter, cjk }}
      mode={streaming ? "streaming" : "static"}
      // Streaming mode already repairs incomplete Markdown. Per-character
      // animation adds decorative AST work to every live-row commit and can
      // monopolize Chromium's main thread during sustained model output.
      isAnimating={false}
      skipHtml
      disallowedElements={["img", "iframe", "script", "style", "video", "audio"]}
      components={markdownComponents}
      rehypePlugins={markdownRehypePlugins}
      urlTransform={markdownUrlTransform}
      controls={{
        code: { copy: true, download: false },
        table: { copy: true, download: false, fullscreen: false },
      }}
    >
      {markdown}
    </Streamdown>
  );
}

export function needsCodeHighlighter(markdown: string): boolean {
  return /(?:^|\n)[\t ]*(?:```|~~~)/u.test(markdown);
}
