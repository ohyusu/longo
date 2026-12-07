import { memo } from "react";
import { cx } from "../ui/cx";
import { createDeferredComponent } from "../ui/deferred-component";

const MarkdownRenderer = createDeferredComponent(
  () => import("./markdown-renderer").then((module) => module.default),
  {
    pending: (props) => <PlainMarkdown {...props} />,
    failed: (props) => <PlainMarkdown {...props} />,
  },
);

export const MarkdownView = memo(function MarkdownView({
  markdown,
  streaming = false,
  className,
}: {
  readonly markdown: string;
  readonly streaming?: boolean;
  readonly className?: string;
}) {
  const props = { markdown, streaming, ...(className === undefined ? {} : { className }) };
  if (streaming && isPlainStreamingText(markdown)) return <PlainMarkdown {...props} />;
  const spans = streaming ? undefined : simpleParagraph(markdown);
  if (spans === undefined) return <MarkdownRenderer {...props} />;
  return (
    <p className={cx("text-[0.92rem] leading-7 text-[var(--foreground)]", className)}>
      {spans.map((span, index) => index % 2 === 0 ? span : (
        <code key={index} data-streamdown="inline-code" className="rounded bg-muted px-1.5 py-0.5 font-mono text-sm">
          {span}
        </code>
      ))}
    </p>
  );
});

// Single paragraphs with simple code spans have a complete, unambiguous DOM.
// Lists, links, escapes, multiline text and rich markup use the full parser.
function simpleParagraph(markdown: string): readonly string[] | undefined {
  if (!markdown || markdown.length > 1_024 || markdown !== markdown.trim()
    || markdown.includes("``") || /^\d{1,9}\.(?: |$)/u.test(markdown) || /\bwww\./iu.test(markdown)) return undefined;
  const spans = markdown.split("`");
  if (spans.length % 2 === 0 || spans.length > 15) return undefined;
  return spans.every((span, index) => index % 2 === 0
    ? /^[\p{L}\p{M}\p{N} ,.!?;，。！？；：、“”‘’（）…—]*$/u.test(span)
    : /^[\p{L}\p{M}\p{N}_.()/:-]+$/u.test(span)) ? spans : undefined;
}

function PlainMarkdown({ markdown, className }: {
  readonly markdown: string;
  readonly className?: string;
}) {
  return <p className={cx(
    "whitespace-pre-wrap text-[0.92rem] leading-7 text-[var(--foreground)]",
    className,
  )}>{markdown}</p>;
}

/**
 * Admits only text that cannot change meaning when rendered without a Markdown
 * parser. This keeps ordinary model prose on one live text node while every
 * possible Markdown construct continues through Streamdown.
 */
export function isPlainStreamingText(markdown: string): boolean {
  return !/[\\`*_~[\]<>#|]/u.test(markdown);
}
