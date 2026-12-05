import type { ChangeFileView } from "@ohyusu/longo-app-client/projection";
import { FileCode2 } from "lucide-react";
import { FixedVirtualList } from "@/foundation/virtual/fixed-virtual-list";
import { useProductI18n } from "@/product/i18n/product-i18n";

const SUMMARY_ROW_HEIGHT = 49;
const WORKSPACE_ROW_HEIGHT = 48;

export function ChangedFileList({
  changes,
  selectedPath,
  onSelect,
  variant,
  commentCounts = new Map(),
}: {
  readonly changes: readonly ChangeFileView[];
  readonly selectedPath: string;
  readonly onSelect: (path: string) => void;
  readonly variant: "summary" | "workspace";
  readonly commentCounts?: ReadonlyMap<string, number>;
}) {
  const { t } = useProductI18n();
  const rowHeight = variant === "summary" ? SUMMARY_ROW_HEIGHT : WORKSPACE_ROW_HEIGHT;

  return (
    <FixedVirtualList
      items={changes}
      getKey={(change) => change.path}
      itemSize={rowHeight}
      initialRectHeight={variant === "summary" ? 640 : 720}
      {...(variant === "summary" ? { maxHeight: 640 } : {})}
      className={variant === "summary"
        ? "overflow-auto"
        : "min-h-0 flex-1 overflow-auto p-1.5"}
      data-change-file-list
      data-total-rows={changes.length}
      renderRow={(change) => {
          const segments = change.path.split("/");
          const name = segments.pop() ?? change.path;
          const directory = segments.join("/");
          const active = selectedPath === change.path;
          const commentCount = commentCounts.get(change.path) ?? 0;
          return (
            <button
              data-change-file-row
              type="button"
              aria-label={change.path}
              aria-current={active ? "true" : undefined}
              onClick={() => onSelect(change.path)}
              className={variant === "summary"
                ? `flex h-full w-full items-center gap-3 border-b px-4 py-3 text-left text-[0.8125rem] outline-none last:border-b-0 hover:bg-[var(--accent)]/60 focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-[var(--ring)]/55 ${active ? "bg-[var(--accent)]/70" : ""}`
                : `flex h-full w-full items-start gap-2 rounded-md px-2 py-2 text-left outline-none hover:bg-[var(--accent)]/55 focus-visible:ring-2 focus-visible:ring-[var(--ring)] ${active ? "bg-[var(--accent)] text-[var(--foreground)]" : "text-[var(--muted-foreground)]"}`}
            >
              <FileCode2 aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 text-[var(--muted-foreground)]" />
              <span className="flex min-w-0 flex-1 items-baseline gap-2 truncate">
                <span className="shrink-0 text-xs font-medium text-[var(--foreground)]">{name}</span>
                {directory.length > 0 && (
                  <span className="truncate text-xs text-[var(--muted-foreground)]">{directory}/</span>
                )}
              </span>
              {change.lineCountsKnown === false ? (
                <span className={change.deleted ? "text-[var(--danger)]" : "text-[var(--primary)]"}>
                  {change.deleted ? t("review.file.deleted") : t("review.file.changed")}
                </span>
              ) : (
                <span className="shrink-0 text-xs tabular-nums">
                  <span className="text-[var(--success)]">+{change.additions}</span>{" "}
                  <span className="text-[var(--danger)]">−{change.deletions}</span>
                </span>
              )}
              {commentCount > 0 && (
                <span
                  className="shrink-0 rounded-full bg-[var(--primary)] px-1.5 py-0.5 text-[0.62rem] font-semibold text-[var(--primary-foreground)]"
                  aria-label={t("review.feedback.fileCount", { count: commentCount })}
                >
                  {commentCount}
                </span>
              )}
            </button>
          );
      }}
    />
  );
}
