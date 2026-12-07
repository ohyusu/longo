import type { ArtifactRef, AssistantMessageRow, TimelineRow } from "@ohyusu/longo-app-client/projection";
import { AlertTriangle, Check, ChevronRight, History, LoaderCircle } from "lucide-react";
import { memo } from "react";
import { cx } from "@/foundation/ui/cx";
import {
  projectionCopy,
  useProductI18n,
  type ProductI18n,
} from "@/product/i18n/product-i18n";
import { TimelineRowView } from "./timeline-row-view";

export interface RunProgressItem {
  readonly kind: "run-progress";
  readonly id: string;
  readonly sessionId: string;
  readonly runId: string;
  readonly occurredAt: string;
  readonly status: "active" | "complete";
  readonly hasFailure: boolean;
  readonly rows: readonly TimelineRow[];
}

export const RunProgressGroup = memo(function RunProgressGroup({
  item,
  liveAssistant,
  diagnostics,
  expanded,
  failureNeedsAttention = item.hasFailure,
  onExpandedChange,
  onOpenReview,
  onOpenOutput,
}: {
  readonly item: RunProgressItem;
  readonly liveAssistant?: AssistantMessageRow | undefined;
  readonly diagnostics: boolean;
  readonly expanded: boolean;
  readonly failureNeedsAttention?: boolean;
  readonly onExpandedChange: (expanded: boolean) => void;
  readonly onOpenReview?: (path?: string) => void;
  readonly onOpenOutput?: (artifacts: readonly ArtifactRef[]) => void;
}) {
  const i18n = useProductI18n();
  const { t } = i18n;

  const presentation = progressPresentation(item, i18n);
  const currentFailure = item.hasFailure && failureNeedsAttention;
  const title = item.hasFailure
    ? item.status === "active"
      ? t("timeline.progress.active")
      : currentFailure
        ? t("timeline.progress.needsReview")
        : t("timeline.progress.historicalFailure")
    : presentation.title;
  const statusDetail = item.hasFailure
    ? currentFailure || item.status === "active"
      ? t("timeline.progress.withFailure")
      : t("timeline.progress.historicalFailureDetail")
    : presentation.detail;

  return (
    <article
      data-run-progress
      data-expanded={expanded}
      data-status={item.status}
      className="relative px-2 py-2.5"
    >
      <button
        type="button"
        data-run-progress-disclosure
        className="flex w-full min-w-0 items-center gap-2 rounded-[var(--radius-sm)] text-left outline-none focus-visible:ring-2 focus-visible:ring-[var(--ring)]/55"
        aria-expanded={expanded}
        onClick={() => {
          onExpandedChange(!expanded);
        }}
      >
        <span className={cx(
          "grid size-5 shrink-0 place-items-center rounded-full",
          currentFailure || item.status === "active" && item.hasFailure
            ? "text-[var(--warning)]"
            : item.status === "active"
              ? "text-[var(--brand)]"
              : "text-[var(--positive)]",
        )}>
          {currentFailure || item.status === "active" && item.hasFailure
            ? <AlertTriangle className="size-3.5" aria-hidden="true" />
            : item.hasFailure
              ? <History className="size-3.5" aria-hidden="true" />
            : item.status === "active"
              ? <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />
              : <Check className="size-3.5" aria-hidden="true" />}
        </span>
        <span className="shrink-0 text-[0.8125rem] font-semibold text-[var(--foreground)]">
          {title}
        </span>
        {statusDetail.length > 0 && (
          <span className="ml-auto min-w-0 truncate text-[0.75rem] text-[var(--muted-foreground)]">
            {statusDetail}
          </span>
        )}
        <ChevronRight
          className={cx("size-3.5 shrink-0 text-[var(--muted-foreground)] transition-transform", expanded && "rotate-90")}
          aria-hidden="true"
        />
      </button>
      {expanded && (
        <div className="ml-2.5 mt-2 grid border-l border-[var(--border)]/70 pl-3" data-run-progress-details>
          {item.rows.map((row) => (
            <TimelineRowView
              key={row.id}
              row={row}
              live={row === liveAssistant}
              diagnostics={diagnostics}
              compactProgress
              {...(onOpenReview === undefined ? {} : { onOpenReview })}
              {...(onOpenOutput === undefined ? {} : { onOpenOutput })}
            />
          ))}
        </div>
      )}
    </article>
  );
});

function progressPresentation(
  item: RunProgressItem,
  i18n: ProductI18n,
): { readonly title: string; readonly detail: string } {
  const { t } = i18n;
  const commandRows = item.rows.filter((row) => row.kind === "command");
  const changeRows = item.rows.filter((row) => row.kind === "change");
  const workRows = item.rows.filter((row) => row.kind === "work-group");
  const groupedCommand = workRows.length === 1
    && commandRows.length === 0
    && changeRows.length === 0
    ? commandOperation(workRows[0]!)
    : undefined;
  if (groupedCommand !== undefined) {
    return {
      title: groupedCommand.status === "active"
        ? t("timeline.progress.running")
        : t("timeline.progress.ran"),
      detail: groupedCommand.primaryPath
        || projectionCopy(i18n, groupedCommand.labelCopy, groupedCommand.label),
    };
  }
  if (commandRows.length === 1 && changeRows.length === 0 && workRows.length === 0) {
    const command = commandRows[0]!;
    return {
      title: command.status === "running"
        ? t("timeline.progress.running")
        : item.status === "active" ? t("timeline.progress.active") : t("timeline.progress.ran"),
      detail: command.command,
    };
  }
  if (changeRows.length === 1 && commandRows.length === 0 && workRows.length === 0) {
    const change = changeRows[0]!;
    return {
      title: item.status === "active" ? t("timeline.progress.changing") : t("timeline.progress.changed"),
      detail: change.paths.length === 1 ? change.paths[0]! : t("timeline.progress.files", { count: change.files }),
    };
  }
  if (
    workRows.length === 1
    && commandRows.length === 0
    && changeRows.length === 0
    && workRows[0]!.operations.every((operation) => operation.kind !== "other")
  ) {
    return {
      title: item.status === "active" ? t("timeline.progress.exploring") : t("timeline.progress.explored"),
      detail: projectionCopy(i18n, workRows[0]!.labelCopy, workRows[0]!.label),
    };
  }

  let operations = 0;
  let commands = 0;
  let files = 0;
  for (const row of item.rows) {
    if (row.kind === "work-group") operations += row.operations.length;
    if (row.kind === "command") commands += 1;
    if (row.kind === "change") files += row.files;
  }
  return {
    title: item.status === "active" ? t("timeline.progress.active") : t("timeline.progress.complete"),
    detail: [
      operations > 0 ? t("timeline.progress.operations", { count: operations }) : "",
      commands > 0 ? t("timeline.progress.commands", { count: commands }) : "",
      files > 0 ? t("timeline.progress.files", { count: files }) : "",
    ].filter(Boolean).join(" · "),
  };
}

function commandOperation(row: Extract<TimelineRow, { kind: "work-group" }>) {
  if (row.operations.length !== 1) return undefined;
  const operation = row.operations[0]!;
  const copyKey = operation.labelCopy?.key ?? "";
  return operation.label.toLowerCase() === "run_command"
    || copyKey === "timeline.tool.runCommand"
    || copyKey === "timeline.tool.runTests"
    || copyKey === "timeline.tool.build"
    || copyKey === "timeline.tool.check"
    ? operation
    : undefined;
}
