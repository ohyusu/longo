import type { ComponentProps, MouseEvent } from "react";
import { useContext } from "react";
import { parseWorkspaceFileLink } from "./workspace-file-link";
import { WorkspaceFileLinkContext } from "./workspace-file-link-context";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { cx } from "../ui/cx";

const MAX_EXTERNAL_URL_LENGTH = 4_096;

/**
 * Markdown is fed by models, repositories, and tool output. Treat every URL as
 * hostile until it is proven to be an absolute HTTP(S) destination.
 */
export function safeExternalMarkdownUrl(value: string | undefined): string | null {
  if (value === undefined || value.length === 0 || value.length > MAX_EXTERNAL_URL_LENGTH) {
    return null;
  }
  if (/[\u0000-\u001f\u007f]/u.test(value)) return null;
  try {
    const parsed = new URL(value);
    if (parsed.protocol !== "https:" && parsed.protocol !== "http:") return null;
    if (parsed.username.length > 0 || parsed.password.length > 0) return null;
    return parsed.href;
  } catch {
    return null;
  }
}

export function markdownUrlTransform(value: string, key: string): string | null {
  if (key !== "href") return null;
  return safeExternalMarkdownUrl(value) ?? (parseWorkspaceFileLink(value) === null ? null : value);
}

export function SafeMarkdownLink({
  href,
  children,
  className,
  node: _node,
  ...props
}: ComponentProps<"a"> & { readonly node?: unknown }) {
  const safeUrl = safeExternalMarkdownUrl(href);
  const openFile = useContext(WorkspaceFileLinkContext);
  const file = safeUrl === null && openFile !== undefined ? parseWorkspaceFileLink(href) : null;
  if (safeUrl === null && file === null) {
    return <span data-markdown-link="blocked">{children}</span>;
  }

  const open = (event: MouseEvent<HTMLButtonElement>) => {
    event.preventDefault();
    if (file !== null) openFile?.(file);
    else if (safeUrl !== null) void resolvePlatformBridge().openExternalUrl(safeUrl);
  };
  return (
    <button
      {...buttonSafeProps(props)}
      className={cx(
        "inline cursor-pointer appearance-none border-0 bg-transparent p-0 text-left font-[inherit] font-medium text-[var(--primary)] underline underline-offset-2",
        "wrap-anywhere hover:no-underline focus-visible:rounded-sm focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[var(--ring)]",
        className,
      )}
      data-markdown-link={file === null ? "external" : "workspace"}
      onClick={open}
      title={file === null ? safeUrl ?? undefined : `${file.path}:${file.startLine}`}
      type="button"
    >
      {children}
    </button>
  );
}

function buttonSafeProps(props: Omit<ComponentProps<"a">, "href" | "children" | "className">) {
  return {
    "aria-label": props["aria-label"],
    dir: props.dir,
    lang: props.lang,
  };
}
