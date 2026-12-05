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
  return streaming && isPlainStreamingText(markdown)
    ? <PlainMarkdown {...props} />
    : <MarkdownRenderer {...props} />;
});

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
