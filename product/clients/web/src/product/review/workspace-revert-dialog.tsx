import type {
  WorkspaceRevertParams,
  WorkspaceRevertPreviewResult,
  WorkspaceRevertResult,
} from "@ohyusu/longo-app-client/client";
import { secureRandomUuid } from "@ohyusu/longo-app-client/client";
import { AlertTriangle, CheckCircle2, LoaderCircle, RotateCcw } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { Dialog } from "@/foundation/ui/dialog";
import { DiagnosticDisclosure } from "@/product/errors/diagnostic-disclosure";
import { technicalFailureEvidence } from "@/product/errors/technical-evidence";
import { useProductI18n } from "@/product/i18n/product-i18n";

interface WorkspaceRevertDialogProps {
  readonly sessionId: string;
  readonly runId: string;
  readonly onOpenChange: (open: boolean) => void;
  readonly onPreview: (sessionId: string, runId: string) => Promise<WorkspaceRevertPreviewResult>;
  readonly onApply: (params: WorkspaceRevertParams) => Promise<WorkspaceRevertResult>;
  readonly onReconcile: (params: WorkspaceRevertParams) => Promise<WorkspaceRevertResult>;
  readonly onDone: () => void;
}

export function WorkspaceRevertDialog(props: WorkspaceRevertDialogProps) {
  // Each original target owns its preview and pending replies. Unmounting its
  // view does not cancel the Java operation; reopening reads the retained owner.
  return <WorkspaceRevertTargetDialog key={JSON.stringify([props.sessionId, props.runId])} {...props} />;
}

function WorkspaceRevertTargetDialog({
  sessionId, runId, onOpenChange, onPreview, onApply, onReconcile, onDone,
}: WorkspaceRevertDialogProps) {
  const { t } = useProductI18n();
  const [preview, setPreview] = useState<WorkspaceRevertPreviewResult>();
  const [result, setResult] = useState<WorkspaceRevertResult>();
  const [errorEvidence, setErrorEvidence] = useState("");
  const [transportUnknown, setTransportUnknown] = useState(false);
  const [phase, setPhase] = useState<"previewing" | "ready" | "applying" | "reconciling" | "settled">("previewing");
  const params = useRef<WorkspaceRevertParams | undefined>(undefined);
  useEffect(() => {
    let active = true;
    void onPreview(sessionId, runId).then((value) => {
      if (!active) return;
      params.current = value.operation[0];
      setPreview(value);
      setPhase(value.outcome === "READY" ? "ready" : "settled");
    }).catch((failure: unknown) => {
      if (!active) return;
      setErrorEvidence(technicalFailureEvidence(failure));
      setPhase("settled");
    });
    return () => { active = false; };
  }, [onPreview, runId, sessionId]);

  const apply = async () => {
    if (preview?.outcome !== "READY" || phase !== "ready") return;
    const exact = preview.operation[0] ?? {
      operationId: secureRandomUuid(), sessionId, runId, previewDigest: preview.previewDigest,
    } satisfies WorkspaceRevertParams;
    params.current = exact;
    setErrorEvidence("");
    setTransportUnknown(false);
    setPhase("applying");
    try {
      setResult(await onApply(exact));
    } catch (failure: unknown) {
      setErrorEvidence(technicalFailureEvidence(failure));
      // The Host may have completed the mutation even when its reply was lost.
      // Keep the operation identity and require reconciliation; never offer a blind retry.
      setTransportUnknown(true);
    } finally {
      setPhase("settled");
    }
  };
  const reconcile = async () => {
    const exact = params.current;
    if (exact === undefined || phase === "reconciling") return;
    setErrorEvidence("");
    setPhase("reconciling");
    let nextPhase: "ready" | "settled" = "settled";
    try {
      const value = await onReconcile(exact);
      setResult(value);
      setTransportUnknown(false);
      if (value.outcome === "NOT_REVERTED") {
        // Only the Host can establish that an explicit retry is safe and return
        // its retained identity. Reading a new preview never dispatches it.
        setPhase("previewing");
        try {
          const next = await onPreview(exact.sessionId, exact.runId);
          params.current = next.operation[0];
          setPreview(next);
          setResult(undefined);
          nextPhase = next.outcome === "READY" ? "ready" : "settled";
        } catch (failure: unknown) {
          setErrorEvidence(technicalFailureEvidence(failure));
        }
      }
    } catch (failure: unknown) {
      setErrorEvidence(technicalFailureEvidence(failure));
      setTransportUnknown(true);
    } finally { setPhase(nextPhase); }
  };
  const recoveryRequired = result?.outcome === "UNKNOWN" || transportUnknown
    || result === undefined && preview?.outcome === "RECOVERY_REQUIRED";
  const recoveryFacts = result ?? preview;
  const receipt = result?.receipt[0] ?? preview?.receipt[0];
  const settled = result?.outcome === "REVERTED" || result?.outcome === "ALREADY_REVERTED"
    || preview?.outcome === "ALREADY_REVERTED";
  return (
    <Dialog open onOpenChange={onOpenChange} title={t("revert.title")} description={t("revert.description")}
      closeLabel={t("common.close")} icon={<RotateCcw className="size-4" aria-hidden="true" />}>
      <div className="space-y-4 p-4">
        {phase === "previewing" && <div className="flex min-h-28 items-center justify-center gap-2 text-xs text-[var(--muted-foreground)]">
          <LoaderCircle className="size-4 animate-spin" aria-hidden="true" />{t("revert.loading")}
        </div>}
        {preview?.outcome === "READY" && result === undefined && !transportUnknown && <>
          <p className="text-sm font-medium">{t("revert.files", { count: preview.files.length })}</p>
          <ul className="max-h-52 space-y-1 overflow-y-auto rounded-lg border p-2">
            {preview.files.map((file) => <li key={file.path} className="flex gap-2 rounded px-2 py-1.5 text-xs">
              <span className="shrink-0 text-[0.68rem] font-medium text-[var(--muted-foreground)]">{revertFileStatusLabel(file.status, t)}</span>
              <span className="min-w-0 flex-1 truncate font-mono">{file.path}</span>
            </li>)}
          </ul>
          <div className="flex justify-end gap-2">
            <Button variant="ghost" disabled={phase === "applying"} onClick={() => onOpenChange(false)}>{t("common.cancel")}</Button>
            <Button variant="danger" disabled={phase === "applying"} onClick={() => void apply()}>
              {phase === "applying" && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
              {phase === "applying" ? t("revert.applying") : t("revert.confirm")}
            </Button>
          </div>
        </>}
        {settled && receipt !== undefined && <Notice icon={<CheckCircle2 className="size-4 text-[var(--success)]" />}
          title={t("revert.success")} detail={t("revert.successDescription")}>
          <Button size="sm" variant="primary" onClick={onDone}>{t("revert.close")}</Button>
        </Notice>}
        {preview?.outcome === "UNAVAILABLE" && <Notice icon={<AlertTriangle className="size-4 text-[var(--warning)]" />}
          title={t("revert.unavailable")} detail={t("revert.unavailableDescription")}
          evidence={`${preview.reasonCode}\n${preview.explanation}`} />}
        {(result?.outcome === "STALE" || result?.outcome === "NOT_REVERTED") && <Notice
          icon={<AlertTriangle className="size-4 text-[var(--warning)]" />} title={t("revert.stale")}
          detail={t("revert.staleDescription")} evidence={`${result.reasonCode}\n${result.explanation}`} />}
        {recoveryRequired && <Notice
          icon={<AlertTriangle className="size-4 text-[var(--warning)]" />}
          title={t("revert.unknown")} detail={t("revert.unknownDescription")}
          evidence={`${recoveryFacts?.reasonCode ? `${recoveryFacts.reasonCode}\n${recoveryFacts.explanation}` : ""}${errorEvidence
            ? `${recoveryFacts?.reasonCode ? "\n" : ""}${errorEvidence}` : ""}`}>
          <Button size="sm" disabled={phase === "reconciling"} onClick={() => void reconcile()}>
            {phase === "reconciling" && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
            {t("revert.reconcile")}
          </Button>
        </Notice>}
        {errorEvidence.length > 0 && !recoveryRequired && <Notice icon={<AlertTriangle className="size-4 text-[var(--danger)]" />}
          title={t("revert.unavailable")} detail={t("revert.failedDescription")} evidence={errorEvidence} />}
      </div>
    </Dialog>
  );
}

function revertFileStatusLabel(
  status: "ADDED" | "MODIFIED" | "DELETED",
  t: ReturnType<typeof useProductI18n>["t"],
): string {
  switch (status) {
    case "ADDED": return t("review.file.status.added");
    case "DELETED": return t("review.file.status.deleted");
    case "MODIFIED": return t("review.file.status.modified");
  }
}

function Notice({ icon, title, detail, evidence, children }: {
  readonly icon: React.ReactNode;
  readonly title: string;
  readonly detail: string;
  readonly evidence?: string;
  readonly children?: React.ReactNode;
}) {
  return <section className="rounded-lg border p-4"><div className="flex items-start gap-3">{icon}<div className="min-w-0 flex-1">
    <h3 className="text-sm font-semibold">{title}</h3>
    <p className="mt-1 whitespace-pre-wrap text-xs leading-5 text-[var(--muted-foreground)]">{detail}</p>
    {evidence !== undefined && evidence.length > 0 && <DiagnosticDisclosure evidence={evidence} className="mt-2" />}
    {children !== undefined && <div className="mt-3">{children}</div>}
  </div></div></section>;
}
