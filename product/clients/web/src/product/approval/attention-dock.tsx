import type { ApprovalRow } from "@ohyusu/longo-app-client/projection";
import type { ApprovalScope } from "@ohyusu/longo-app-client/client";
import { ChevronLeft, ChevronRight, ShieldAlert } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { ActionMenuOption } from "@/foundation/ui/action-menu";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { Dialog } from "@/foundation/ui/dialog";
import { DeferredActionMenu } from "@/product/loading/deferred-action-menu";
import { governedEffectLabel, useProductI18n, type ProductI18n } from "@/product/i18n/product-i18n";
import {
  approvalCautions,
  approvalRequestTitle,
  approvalSummary,
  approvalSummaryIsTruncated,
  approvalTargetLabel,
} from "./approval-presentation";
import { ApprovalCallDetails } from "./approval-call-details";

export function AttentionDock({
  approvals,
  pendingDecision,
  onApprove,
  onDeny,
}: {
  readonly approvals: readonly ApprovalRow[];
  readonly pendingDecision: {
    readonly approvalId: string;
    readonly action: "deny" | ApprovalScope;
  } | undefined;
  readonly onApprove: (approvalId: string, scope: ApprovalScope, reason: string) => void;
  readonly onDeny: (approvalId: string, reason: string) => Promise<boolean>;
}) {
  const i18n = useProductI18n();
  const [selectedApprovalId, setSelectedApprovalId] = useState(
    approvals[0]?.approvalId ?? "",
  );
  const [denialApprovalId, setDenialApprovalId] = useState<string>();
  const [denialReason, setDenialReason] = useState("");
  const [denialSubmitting, setDenialSubmitting] = useState(false);
  const [denialFailed, setDenialFailed] = useState(false);
  const denialInput = useRef<HTMLTextAreaElement>(null);
  const denialRequest = useRef<object | undefined>(undefined);
  const selectedIndex = Math.max(0, approvals.findIndex(
    (candidate) => candidate.approvalId === selectedApprovalId,
  ));
  const approval = approvals[selectedIndex];
  useEffect(() => {
    if (pendingDecision !== undefined) {
      setSelectedApprovalId(pendingDecision.approvalId);
      return;
    }
    if (!approvals.some((candidate) => candidate.approvalId === selectedApprovalId)) {
      setSelectedApprovalId(approvals[0]?.approvalId ?? "");
    }
  }, [approvals, pendingDecision, selectedApprovalId]);
  useEffect(() => {
    if (denialApprovalId !== undefined
      && !approvals.some((candidate) => candidate.approvalId === denialApprovalId)) {
      setDenialApprovalId(undefined);
      setDenialReason("");
      setDenialFailed(false);
    }
  }, [approvals, denialApprovalId]);
  useEffect(() => {
    denialRequest.current = undefined;
    setDenialSubmitting(false);
    return () => { denialRequest.current = undefined; };
  }, [denialApprovalId]);
  if (approval === undefined) return null;
  const decisionPending = pendingDecision !== undefined;
  const selectedDecision = pendingDecision?.approvalId === approval.approvalId
    ? pendingDecision.action
    : undefined;
  const reusableGrants = grantOptions(approval, i18n, onApprove);
  const selectedSummary = approvalSummary(approval, i18n);
  const selectedSummaryTruncated = approvalSummaryIsTruncated(approval, i18n);
  const denialApproval = approvals.find((candidate) => candidate.approvalId === denialApprovalId);
  const submitDenial = async () => {
    if (denialApproval === undefined || denialRequest.current !== undefined || denialSubmitting || decisionPending) return;
    const request = {};
    denialRequest.current = request;
    setDenialSubmitting(true);
    setDenialFailed(false);
    try {
      const reason = denialReason.trim() || i18n.t("approval.reason.denied");
      const accepted = await onDeny(denialApproval.approvalId, reason);
      if (denialRequest.current !== request) return;
      if (accepted) {
        setDenialApprovalId(undefined);
        setDenialReason("");
      } else {
        setDenialFailed(true);
      }
    } catch {
      if (denialRequest.current === request) setDenialFailed(true);
    } finally {
      if (denialRequest.current === request) {
        denialRequest.current = undefined;
        setDenialSubmitting(false);
      }
    }
  };
  return (
    <>
      <section
        className="z-20 mx-auto mb-2 flex max-h-[min(26rem,50dvh)] w-[calc(100%_-_2rem)] max-w-[50rem] shrink-0 flex-col rounded-[var(--radius-xl)] border border-[color-mix(in_srgb,var(--warning)_45%,transparent)] bg-[var(--popover)] p-3 shadow-[var(--shadow-3)]"
        aria-label={i18n.t("approval.pending")}
      data-approval-dock
      data-approval-tool-name={approval.toolName}
      data-approval-session-id={approval.sessionId}
      >
      <span className="sr-only" role="status" aria-live="assertive">
        {i18n.t("approval.announcement", { count: approvals.length })}
      </span>
      <div className="min-h-0 overflow-y-auto pr-1" data-approval-scroll>
        <div className="flex items-start gap-3">
        <div className="grid size-8 shrink-0 place-items-center rounded-[var(--radius)] bg-[color-mix(in_srgb,var(--warning)_14%,transparent)] text-[var(--warning)]">
          <ShieldAlert className="size-4" />
        </div>
        <div className="min-w-0 flex-1">
          <div className="flex min-w-0 items-center gap-2">
            <p className="m-0 min-w-0 flex-1 truncate text-[0.875rem] font-semibold">{approvalRequestTitle(approval, i18n)}</p>
            {approvals.length > 1 && (
              <div className="flex shrink-0 items-center gap-0.5" aria-label={i18n.t("approval.queue")}>
                <span className="min-w-10 text-center text-xs tabular-nums text-[var(--muted-foreground)]" data-approval-position>
                  {i18n.t("approval.position", { current: selectedIndex + 1, total: approvals.length })}
                </span>
                <Button
                  variant="ghost"
                  size="icon"
                  aria-label={i18n.t("approval.previous")}
                  disabled={decisionPending || selectedIndex === 0}
                  onClick={() => setSelectedApprovalId(approvals[selectedIndex - 1]?.approvalId ?? approval.approvalId)}
                >
                  <ChevronLeft className="size-3.5" />
                </Button>
                <Button
                  variant="ghost"
                  size="icon"
                  aria-label={i18n.t("approval.next")}
                  disabled={decisionPending || selectedIndex >= approvals.length - 1}
                  onClick={() => setSelectedApprovalId(approvals[selectedIndex + 1]?.approvalId ?? approval.approvalId)}
                >
                  <ChevronRight className="size-3.5" />
                </Button>
              </div>
            )}
          </div>
          <p
            className={cx(
              "mb-0 mt-1 line-clamp-2 break-all text-[0.75rem] font-medium leading-5 text-[var(--foreground)]",
              approval.toolName === "run_command" && "font-[var(--font-mono)]",
            )}
            data-approval-summary
            data-approval-summary-truncated={selectedSummaryTruncated || undefined}
          >
            {selectedSummary}
            {selectedSummaryTruncated && (
              <span className="sr-only"> {i18n.t("approval.summary.truncated")}</span>
            )}
          </p>
          <div className="mt-1.5 flex items-center gap-1.5 text-xs" data-approval-effect>
            <span className="text-[var(--muted-foreground)]">{i18n.t("approval.effect")}</span>
            <span className="rounded-full border border-[color-mix(in_srgb,var(--warning)_35%,transparent)] bg-[color-mix(in_srgb,var(--warning)_8%,transparent)] px-2 py-0.5 font-medium text-[var(--foreground)]">
              {governedEffectLabel(i18n, approval.effect)}
            </span>
          </div>
          {approval.targets.length > 0 && (
            <div className="mt-1 flex max-h-16 flex-wrap gap-1 overflow-auto" aria-label={i18n.t("approval.targets")}>
              {approval.targets.map((target) => (
                <span key={target} className="rounded-[var(--radius-sm)] bg-[color-mix(in_srgb,var(--warning)_10%,transparent)] px-1.5 py-0.5 text-xs text-[var(--foreground)]">{approvalTargetLabel(approval, target, i18n)}</span>
              ))}
            </div>
          )}
          {approvalCautions(approval, i18n).map((caution) => (
            <p key={caution} className="mb-0 mt-1 text-[0.75rem] font-semibold text-[var(--warning)]">{caution}</p>
          ))}
        </div>
        </div>
      </div>
      <div className="mt-2 flex shrink-0 flex-wrap items-end justify-between gap-2 border-t border-[color-mix(in_srgb,var(--warning)_25%,transparent)] pt-2">
        <ApprovalCallDetails
          key={approval.approvalId}
          toolName={approval.toolName}
          command={approval.command}
          argumentsSha256={approval.argumentsSha256}
          effect={approval.effect}
          expiresAt={approval.expiresAt}
        />
        <div className="ml-auto flex flex-wrap justify-end gap-1.5">
          <Button
            size="sm"
            variant="ghost"
            disabled={decisionPending}
            onClick={() => {
              setDenialApprovalId(approval.approvalId);
              setDenialReason("");
              setDenialFailed(false);
            }}
          >
            {selectedDecision === "deny" ? i18n.t("approval.submitting") : i18n.t("approval.deny")}
          </Button>
          <Button size="sm" variant="primary" disabled={decisionPending} onClick={() => onApprove(approval.approvalId, "ONCE", i18n.t("approval.reason.once"))}>
            {selectedDecision === "ONCE" ? i18n.t("approval.submitting") : i18n.t("approval.once")}
          </Button>
          <DeferredActionMenu
            label={selectedDecision === "SESSION" || selectedDecision === "PROJECT"
              ? i18n.t("approval.submitting")
              : i18n.t("approval.reusable")}
            ariaLabel={i18n.t("approval.reusableAria")}
            disabled={decisionPending}
            options={reusableGrants}
          />
        </div>
      </div>
      </section>
      {denialApproval !== undefined && <Dialog
        open={denialApproval !== undefined}
        onOpenChange={(open) => {
          if (open || denialSubmitting) return;
          setDenialApprovalId(undefined);
          setDenialReason("");
          setDenialFailed(false);
        }}
        title={i18n.t("approval.denyDialog.title")}
        description={i18n.t("approval.denyDialog.description")}
        closeLabel={i18n.t("common.close")}
        icon={<ShieldAlert aria-hidden="true" className="size-4" />}
        initialFocus={denialInput}
      >
        <form
          className="space-y-4 p-4"
          onSubmit={(event) => {
            event.preventDefault();
            void submitDenial();
          }}
        >
          {denialApproval !== undefined && (
            <div className="rounded-[var(--radius)] border border-[var(--border)]/60 bg-[var(--accent)]/55 px-3 py-2.5">
              <p className="m-0 text-[0.75rem] font-semibold">{approvalRequestTitle(denialApproval, i18n)}</p>
              <p className="mb-0 mt-1 break-all text-[0.75rem] leading-5 text-[var(--muted-foreground)]">
                {approvalSummary(denialApproval, i18n)}
              </p>
            </div>
          )}
          <label className="block space-y-1.5">
            <span className="text-[0.75rem] font-medium">{i18n.t("approval.denyDialog.feedback")}</span>
            <textarea
              ref={denialInput}
              value={denialReason}
              maxLength={1024}
              rows={4}
              disabled={denialSubmitting || decisionPending}
              placeholder={i18n.t("approval.denyDialog.placeholder")}
              onChange={(event) => {
                setDenialReason(event.target.value);
                setDenialFailed(false);
              }}
              aria-describedby={denialFailed ? "approval-denial-error" : "approval-denial-help"}
              aria-invalid={denialFailed || undefined}
              className="w-full resize-y rounded-[var(--radius)] border border-[var(--border)]/70 bg-[var(--input)] px-3 py-2 text-[0.875rem] leading-6 outline-none transition-colors focus:border-[var(--ring)] focus-visible:ring-2 focus-visible:ring-[var(--brand)]/15 disabled:opacity-60"
            />
          </label>
          <div className="flex items-start justify-between gap-3">
            <p id="approval-denial-help" className="m-0 text-[0.75rem] leading-5 text-[var(--muted-foreground)]">
              {i18n.t("approval.denyDialog.help")}
            </p>
            <span className="shrink-0 text-xs tabular-nums text-[var(--muted-foreground)]">
              {i18n.t("approval.denyDialog.count", {
                current: denialReason.length,
                maximum: 1024,
              })}
            </span>
          </div>
          {denialFailed && (
            <p id="approval-denial-error" role="alert" className="m-0 text-[0.75rem] text-[var(--danger)]">
              {i18n.t("approval.denyDialog.failed")}
            </p>
          )}
          <div className="flex justify-end gap-2">
            <Button type="button" variant="ghost" disabled={denialSubmitting || decisionPending} onClick={() => setDenialApprovalId(undefined)}>
              {i18n.t("common.cancel")}
            </Button>
            <Button type="submit" variant="danger" disabled={denialSubmitting || decisionPending}>
              {denialSubmitting || selectedDecision === "deny"
                ? i18n.t("approval.submitting")
                : i18n.t("approval.denyDialog.confirm")}
            </Button>
          </div>
        </form>
      </Dialog>}
    </>
  );
}

function grantOptions(
  approval: ApprovalRow,
  i18n: ProductI18n,
  onApprove: (approvalId: string, scope: ApprovalScope, reason: string) => void,
): readonly ActionMenuOption[] {
  return Object.freeze([
    ...(approval.sessionGrant === undefined ? [] : [{
      id: "SESSION",
      label: grantLabel(approval, "SESSION", i18n),
      description: grantDescription(approval, "SESSION", i18n),
      onSelect: () => onApprove(approval.approvalId, "SESSION", i18n.t("approval.reason.session")),
    }]),
    ...(approval.projectGrant === undefined ? [] : [{
      id: "PROJECT",
      label: grantLabel(approval, "PROJECT", i18n),
      description: grantDescription(approval, "PROJECT", i18n),
      onSelect: () => onApprove(approval.approvalId, "PROJECT", i18n.t("approval.reason.project")),
    }]),
  ] satisfies ActionMenuOption[]);
}

function grantLabel(approval: ApprovalRow, scope: "SESSION" | "PROJECT", i18n: ProductI18n): string {
  const offer = scope === "SESSION" ? approval.sessionGrant : approval.projectGrant;
  if (scope === "SESSION") {
    if (offer?.kind === "TOOL") return i18n.t("approval.session.tool");
    return approval.toolName === "run_command"
      ? i18n.t("approval.session.command")
      : i18n.t("approval.session.call");
  }
  if (offer?.kind === "TOOL") return i18n.t("approval.project.tool");
  return approval.toolName === "run_command"
    ? i18n.t("approval.project.command")
    : i18n.t("approval.project.call");
}

function grantDescription(
  approval: ApprovalRow,
  scope: "SESSION" | "PROJECT",
  i18n: ProductI18n,
): string {
  const offer = scope === "SESSION" ? approval.sessionGrant : approval.projectGrant;
  const exact = offer?.kind === "EXACT_CALL";
  if (scope === "SESSION") {
    return exact
      ? i18n.t("approval.session.exactDescription")
      : i18n.t("approval.session.toolDescription");
  }
  return exact
    ? i18n.t("approval.project.exactDescription")
    : i18n.t("approval.project.toolDescription");
}
