import type { PendingRunInputView } from "@ohyusu/longo-app-client/projection";
import { AlertTriangle, ArrowUp, CirclePause, CornerDownRight, ListEnd, LoaderCircle, Pencil, RefreshCw, RotateCcw, Trash2 } from "lucide-react";
import { useRef, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { ConfirmationDialog } from "@/foundation/ui/confirmation-dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function PendingInputDock({
  inputs,
  allowPromote = false,
  onEdit,
  onRestore,
  onPromote = async () => {},
  onDiscard = async () => {},
  onRefresh,
}: {
  readonly inputs: readonly PendingRunInputView[];
  /** Promotion is valid only while the authoritative run can still accept steering. */
  readonly allowPromote?: boolean;
  readonly onEdit?: (input: PendingRunInputView) => Promise<void>;
  readonly onRestore?: (input: PendingRunInputView) => Promise<void>;
  readonly onPromote?: (input: PendingRunInputView) => Promise<void>;
  readonly onDiscard?: (input: PendingRunInputView) => Promise<void>;
  readonly onRefresh?: () => Promise<void>;
}) {
  const i18n = useProductI18n();
  const [busyInputId, setBusyInputId] = useState("");
  const [refreshing, setRefreshing] = useState(false);
  const operationInFlight = useRef(false);
  const [discardTarget, setDiscardTarget] = useState<PendingRunInputView>();
  if (inputs.length === 0) return null;
  const busy = busyInputId.length > 0 || refreshing;
  const summaryStatus = inputs.some((input) => input.status === "not-applied")
    ? "not-applied"
    : inputs.some((input) => input.status === "paused")
      ? "paused"
      : inputs.some((input) => input.status === "reconciling")
        ? "reconciling"
        : inputs.some((input) => input.status === "claimed")
          ? "claimed"
          : "pending";

  const perform = async (
    input: PendingRunInputView,
    operation: ((value: PendingRunInputView) => Promise<void>) | undefined,
  ) => {
    if (operation === undefined || operationInFlight.current) return false;
    operationInFlight.current = true;
    setBusyInputId(input.id);
    try {
      await operation(input);
      return true;
    } finally {
      operationInFlight.current = false;
      setBusyInputId("");
    }
  };
  const refresh = async () => {
    if (onRefresh === undefined || operationInFlight.current) return;
    operationInFlight.current = true;
    setRefreshing(true);
    try {
      await onRefresh();
    } finally {
      operationInFlight.current = false;
      setRefreshing(false);
    }
  };

  return (<>
    <section
      className="z-10 mx-auto mb-2 w-[calc(100%_-_2rem)] max-w-[48rem] shrink-0 rounded-xl border border-[var(--border)] bg-[var(--popover)]/96 px-3 py-2 shadow-xl backdrop-blur-xl"
      aria-label={i18n.t("inputDock.label")}
      data-pending-input-dock
    >
      <span className="sr-only" role="status" aria-live="polite">
        {i18n.t("inputDock.pendingCount", { count: inputs.length })}
      </span>
      <div className="flex items-center gap-2 text-xs text-[var(--muted-foreground)]">
        <ListEnd className="size-3.5 shrink-0" aria-hidden="true" />
        <span className="font-medium text-[var(--foreground)]">
          {i18n.t("inputDock.pendingCount", { count: inputs.length })}
        </span>
        <span className="ml-auto hidden truncate text-xs sm:block">
          {i18n.t(statusCopyKey(summaryStatus))}
        </span>
        {onRefresh !== undefined && (
          <Button
            variant="ghost"
            size="sm"
            disabled={busy}
            aria-label={i18n.t("inputDock.refresh")}
            onClick={() => void refresh()}
          >
            {refreshing
              ? <LoaderCircle className="size-3 animate-spin" aria-hidden="true" />
              : <RefreshCw className="size-3" aria-hidden="true" />}
            {i18n.t(refreshing ? "inputDock.refreshing" : "inputDock.refresh")}
          </Button>
        )}
      </div>
      <ol className="m-0 mt-1.5 grid max-h-28 list-none gap-1 overflow-y-auto p-0" data-pending-input-list>
        {inputs.map((input) => (
          <li
            key={input.id}
            className="flex min-w-0 items-center gap-2 rounded-lg bg-[var(--muted)]/45 px-2 py-1.5"
            data-input-id={input.id}
            data-input-placement={input.placement}
            data-input-status={input.status}
          >
            <InputStatusIcon status={input.status} />
            <span className="shrink-0 rounded-full border border-[var(--border)] bg-[var(--background)] px-1.5 py-0.5 text-[0.62rem] font-medium text-[var(--muted-foreground)]">
              {i18n.t(input.placement === "steering"
                ? "inputDock.steering"
                : "inputDock.followUp")}
            </span>
            <span className="min-w-0 flex-1 truncate text-xs" title={input.preview}>
              {input.preview}
            </span>
            {input.truncated && (
              <span className="shrink-0 text-xs text-[var(--muted-foreground)]" title={i18n.t("inputDock.truncated")}>
                …
                <span className="sr-only">{i18n.t("inputDock.truncated")}</span>
              </span>
            )}
            {input.unsafeCharactersReplaced && (
              <span className="shrink-0 text-xs text-[var(--warning)]" title={i18n.t("inputDock.unsafeCharacters")}>
                !
                <span className="sr-only">{i18n.t("inputDock.unsafeCharacters")}</span>
              </span>
            )}
            <span className="sr-only">{i18n.t(statusCopyKey(input.status))}</span>
            {(input.status === "pending" || input.status === "paused") && (
              <Button
                variant="ghost"
                size="icon"
                className="size-6"
                aria-label={i18n.t("inputDock.edit")}
                title={i18n.t("inputDock.edit")}
                disabled={busy || onEdit === undefined}
                onClick={() => void perform(input, onEdit)}
              >
                {busyInputId === input.id
                  ? <LoaderCircle className="size-3 animate-spin motion-reduce:animate-none" aria-hidden="true" />
                  : <Pencil className="size-3" aria-hidden="true" />}
              </Button>
            )}
            {allowPromote && input.status === "pending" && input.placement === "follow-up" && (
              <Button
                variant="ghost"
                size="icon"
                className="size-6"
                aria-label={i18n.t("inputDock.promote")}
                title={i18n.t("inputDock.promoteHelp")}
                disabled={busy}
                onClick={() => void perform(input, onPromote)}
              >
                <ArrowUp className="size-3" aria-hidden="true" />
              </Button>
            )}
            {(input.status === "paused" || input.status === "not-applied") && (
              <Button
                variant="ghost"
                size="icon"
                className="size-6"
                aria-label={i18n.t("inputDock.restore")}
                title={i18n.t("inputDock.restoreHelp")}
                disabled={busy || onRestore === undefined}
                onClick={() => void perform(input, onRestore)}
              >
                <RotateCcw className="size-3" aria-hidden="true" />
              </Button>
            )}
            {(input.status === "pending"
              || input.status === "paused"
              || input.status === "not-applied") && (
              <Button
                variant="ghost"
                size="icon"
                className="size-6"
                aria-label={i18n.t("inputDock.discard")}
                title={i18n.t("inputDock.discard")}
                disabled={busy}
                onClick={() => setDiscardTarget(input)}
              >
                <Trash2 className="size-3" aria-hidden="true" />
              </Button>
            )}
          </li>
        ))}
      </ol>
    </section>
    <ConfirmationDialog
      open={discardTarget !== undefined}
      onOpenChange={(open) => {
        if (!open && !busy) setDiscardTarget(undefined);
      }}
      title={i18n.t("inputDock.discardTitle")}
      description={i18n.t("inputDock.discardDetail")}
      closeLabel={i18n.t("common.close")}
      cancelLabel={i18n.t("common.cancel")}
      confirmLabel={busy
        ? i18n.t("inputDock.discarding")
        : i18n.t("inputDock.discard")}
      busy={busy}
      destructive
      icon={<Trash2 className="size-4" aria-hidden="true" />}
      onConfirm={() => {
        const target = discardTarget;
        if (target === undefined) return;
        void perform(target, onDiscard).then((performed) => {
          if (performed) setDiscardTarget(undefined);
        });
      }}
    />
  </>);
}

function statusCopyKey(status: PendingRunInputView["status"]):
  | "inputDock.waiting"
  | "inputDock.claimed"
  | "inputDock.reconciling"
  | "inputDock.paused"
  | "inputDock.notApplied" {
  switch (status) {
    case "claimed": return "inputDock.claimed";
    case "reconciling": return "inputDock.reconciling";
    case "paused": return "inputDock.paused";
    case "not-applied": return "inputDock.notApplied";
    default: return "inputDock.waiting";
  }
}

function InputStatusIcon({
  status,
}: {
  readonly status: PendingRunInputView["status"];
}) {
  if (status === "not-applied") {
    return <AlertTriangle className="size-3 shrink-0 text-[var(--warning)]" aria-hidden="true" />;
  }
  if (status === "paused") {
    return <CirclePause className="size-3 shrink-0 text-[var(--muted-foreground)]" aria-hidden="true" />;
  }
  if (status === "claimed" || status === "reconciling") {
    return <LoaderCircle className="size-3 shrink-0 animate-spin text-[var(--accent)] motion-reduce:animate-none" aria-hidden="true" />;
  }
  return <CornerDownRight className="size-3 shrink-0 text-[var(--muted-foreground)]" aria-hidden="true" />;
}
