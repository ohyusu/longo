import { LoaderCircle, X } from "lucide-react";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { Dialog } from "@/foundation/ui/dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";
import type { ProductMessageKey } from "@/product/i18n/product-messages-zh";
import { DeferredFeatureFailure } from "@/product/loading/deferred-feature-failure";

export function TaskRailFallback({
  label,
  monogram,
  productName,
  newTaskLabel,
  projectLabel,
  taskLabel,
  loadingLabel,
  presentation = "panel",
  onRetry,
}: {
  readonly label: string;
  readonly monogram: string;
  readonly productName: string;
  readonly newTaskLabel: string;
  readonly projectLabel: string;
  readonly taskLabel: string;
  readonly loadingLabel: string;
  readonly presentation?: "panel" | "sheet";
  readonly onRetry?: () => void;
}) {
  return (
    <aside
      data-task-rail-fallback
      aria-busy={onRetry === undefined}
      aria-label={label}
      className={cx(
        "flex min-h-0 flex-col bg-[var(--sidebar)]",
        presentation === "panel"
          ? "w-[var(--session-width)] border-r max-[960px]:hidden"
          : "w-full flex-1",
      )}
    >
      <div className="flex h-[var(--header-height)] shrink-0 items-center gap-2.5 px-3.5">
        <span aria-hidden="true" className="grid size-7 place-items-center rounded-[0.55rem] bg-[var(--foreground)] text-[0.65rem] font-bold text-[var(--background)]">
          {monogram}
        </span>
        <span className="truncate text-[0.9375rem] font-semibold">{productName}</span>
      </div>
      {onRetry !== undefined ? (
        <DeferredFeatureFailure label={label} onRetry={onRetry} />
      ) : <>
      <div className="px-2.5 pb-2 pt-2.5">
        <div className="flex h-10 items-center gap-2.5 px-2.5 text-sm font-semibold text-[var(--muted-foreground)]">
          <span aria-hidden="true" className="text-base font-normal">＋</span>
          {newTaskLabel}
        </div>
      </div>
      <div className="min-h-0 flex-1 px-3.5 pt-2" aria-hidden="true">
        <p className="mb-3 text-[0.6875rem] font-medium text-[var(--muted-foreground)]">{projectLabel}</p>
        <div className="grid gap-3">
          <div className="h-3 w-32 animate-pulse rounded-full bg-[var(--border)]" />
          <p className="text-[0.6875rem] text-[var(--muted-foreground)]">{taskLabel}</p>
          <div className="h-11 animate-pulse rounded-[var(--radius)] bg-[var(--accent)]/70" />
          <div className="h-11 animate-pulse rounded-[var(--radius)] bg-[var(--accent)]/70 opacity-70" />
          <div className="h-11 animate-pulse rounded-[var(--radius)] bg-[var(--accent)]/70 opacity-50" />
        </div>
      </div>
      <div className="px-3.5 pb-4">
        <span className="inline-flex items-center gap-2 text-xs text-[var(--muted-foreground)]" role="status">
          <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin" />
          {loadingLabel}
        </span>
      </div>
      </>}
    </aside>
  );
}

export function PanelResizeFallback() {
  return <div aria-hidden="true" className="w-px shrink-0 max-[1099px]:hidden" />;
}

export function ReviewPanelFallback({
  presentation,
  onRetry,
}: {
  readonly presentation: "panel" | "sheet" | "workspace";
  readonly onRetry?: () => void;
}) {
  const i18n = useProductI18n();
  const loading = onRetry !== undefined ? (
    <DeferredFeatureFailure label={i18n.t("review.label")} onRetry={onRetry} />
  ) : (
    <span
      className="m-auto inline-flex items-center gap-2 text-xs text-[var(--muted-foreground)]"
      role="status"
    >
      <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />
      {i18n.t("review.loading")}
    </span>
  );
  if (presentation === "panel") {
    return (
      <aside
        data-review-surface
        aria-busy={onRetry === undefined}
        aria-label={i18n.t("review.label")}
        className="flex min-h-0 w-[var(--review-width)] border-l bg-[var(--panel)] max-[1099px]:hidden"
      >
        {loading}
      </aside>
    );
  }
  return (
    <div
      data-review-surface
      aria-busy={onRetry === undefined}
      className={cx(
        "flex min-h-0 flex-1 bg-[var(--workspace)]",
        presentation === "sheet" && "w-full",
      )}
    >
      {loading}
    </div>
  );
}


export function SessionRailModuleFallback({
  presentation = "panel",
  onRetry,
}: {
  readonly presentation?: "panel" | "sheet";
  readonly onRetry?: () => void;
}) {
  const i18n = useProductI18n();
  return <TaskRailFallback
    label={i18n.t("work.navigation")}
    monogram={i18n.t("product.monogram")}
    productName={i18n.t("product.name")}
    newTaskLabel={i18n.t("session.new")}
    projectLabel={i18n.t("project.heading")}
    taskLabel={i18n.t("session.heading")}
    loadingLabel={i18n.t("session.list.loadingMore")}
    presentation={presentation}
    {...(onRetry === undefined ? {} : { onRetry })}
  />;
}

export function CompactWorkbenchFeatureFailure({
  feature,
  onRetry,
}: {
  readonly feature: "usage" | "goal";
  readonly onRetry: () => void;
}) {
  const { t } = useProductI18n();
  return <DeferredFeatureFailure
    label={t(feature === "usage" ? "header.usage.open" : "taskBrief.title")}
    onRetry={onRetry}
    compact
  />;
}

export function DeferredDockFailure({
  feature,
  onRetry,
}: {
  readonly feature: ProductMessageKey;
  readonly onRetry: () => void;
}) {
  const i18n = useProductI18n();
  return <div className="mx-auto mb-2 w-[calc(100%_-_2rem)] max-w-[50rem] rounded-xl border bg-[var(--popover)]">
    <DeferredFeatureFailure label={i18n.t(feature)} onRetry={onRetry} />
  </div>;
}

export function TerminalPanelFallback({
  onClose,
  onRetry,
}: {
  readonly onClose: () => void;
  readonly onRetry?: () => void;
}) {
  const i18n = useProductI18n();
  return <section
    id="compileflow-terminal-panel"
    data-terminal-panel-fallback
    aria-label={i18n.t("terminal.label")}
    aria-busy={onRetry === undefined}
    style={{
      display: "flex",
      flexDirection: "column",
      flex: "0 0 auto",
      height: "min(clamp(12rem, 30vh, 26rem), max(8rem, calc(100dvh - 32rem)))",
      borderTop: "1px solid var(--border)",
      background: "var(--panel)",
      fontSize: ".75rem",
    }}
  >
    <header className="flex shrink-0 items-center justify-between border-b px-3 py-1">
      <span>{i18n.t("terminal.label")}</span>
      <Button variant="ghost" size="icon" aria-label={i18n.t("terminal.hide")} onClick={onClose}>
        <X className="size-4" aria-hidden="true" />
      </Button>
    </header>
    {onRetry === undefined
      ? <LoaderCircle className="m-auto size-4 animate-spin" aria-hidden="true" />
      : <DeferredFeatureFailure label={i18n.t("terminal.label")} onRetry={onRetry} />}
  </section>;
}

export function SettingsDialogFallback({ onClose }: { readonly onClose: () => void }) {
  const { t } = useProductI18n();
  return (
    <Dialog
      open
      onOpenChange={(open) => { if (!open) onClose(); }}
      title={t("settings.title")}
      description={t("settings.loading")}
      closeLabel={t("common.close")}
      icon={<LoaderCircle className="size-4 animate-spin" aria-hidden="true" />}
      size="wide"
    >
      <div data-settings-fallback aria-busy="true">
        <div className="grid h-[min(42rem,calc(100dvh-7.5rem))] min-h-0 grid-cols-[10.5rem_minmax(0,1fr)] max-sm:grid-cols-1 max-sm:grid-rows-[auto_minmax(0,1fr)]" aria-hidden="true">
          <div className="border-r bg-[var(--sidebar)] p-3 max-sm:border-b max-sm:border-r-0">
            <div className="h-9 animate-pulse rounded-[var(--radius)] bg-[var(--accent)]" />
          </div>
          <div className="flex flex-col gap-3 p-5">
            <div className="h-4 w-32 animate-pulse rounded-full bg-[var(--border)]" />
            <div className="h-20 animate-pulse rounded-[var(--radius)] bg-[var(--secondary)]" />
            <div className="h-32 animate-pulse rounded-[var(--radius)] bg-[var(--secondary)] opacity-70" />
          </div>
        </div>
      </div>
    </Dialog>
  );
}