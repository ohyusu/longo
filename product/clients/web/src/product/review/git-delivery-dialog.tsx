import type { GitDeliveryView } from "@ohyusu/longo-app-client/projection";
import {
  AlertTriangle,
  CheckCircle2,
  CloudUpload,
  GitPullRequest,
  GitCommitHorizontal,
  LoaderCircle,
  RefreshCw,
} from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { Button } from "@/foundation/ui/button";
import { cx } from "@/foundation/ui/cx";
import { Dialog } from "@/foundation/ui/dialog";
import { DiagnosticDisclosure } from "@/product/errors/diagnostic-disclosure";
import { useProductI18n } from "@/product/i18n/product-i18n";
import { deliverySummary } from "@/projection/verification-presentation";
import { resolvePlatformBridge } from "@/platform/platform-bridge";

export function GitDeliveryDialog({
  open,
  onOpenChange,
  delivery,
  onCommit,
  onRefresh,
  onReconcile,
  onPreviewPush,
  onPush,
  onReconcilePush,
  onPreviewPullRequest,
  onCreatePullRequest,
  onReconcilePullRequest,
  onDone,
  executionEnvironment = "local",
}: {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly delivery: GitDeliveryView;
  readonly onCommit: (message: string) => Promise<boolean>;
  readonly onRefresh: () => Promise<boolean>;
  readonly onReconcile: () => Promise<boolean>;
  readonly onPreviewPush?: () => Promise<boolean>;
  readonly onPush?: () => Promise<boolean>;
  readonly onReconcilePush?: () => Promise<boolean>;
  readonly onPreviewPullRequest?: () => Promise<boolean>;
  readonly onCreatePullRequest?: (title: string, body: string, draft: boolean) => Promise<boolean>;
  readonly onReconcilePullRequest?: () => Promise<boolean>;
  readonly onDone?: () => void;
  readonly executionEnvironment?: "local" | "worktree";
}) {
  const { t, locale } = useProductI18n();
  const [message, setMessage] = useState("");
  const [pullRequestTitle, setPullRequestTitle] = useState("");
  const [pullRequestBody, setPullRequestBody] = useState("");
  const [pullRequestDraft, setPullRequestDraft] = useState(false);
  const preview = delivery.preview;
  const result = delivery.result;
  useEffect(() => {
    if (preview?.outcome === "READY") setMessage(preview.suggestedMessage);
  }, [preview?.outcome, preview?.previewDigest, preview?.suggestedMessage]);
  const pullRequest = delivery.pullRequest;
  useEffect(() => {
    if (pullRequest.preview?.outcome !== "READY") return;
    setPullRequestTitle(pullRequest.preview.suggestedTitle);
    setPullRequestBody(pullRequest.preview.suggestedBody);
  }, [pullRequest.preview?.outcome, pullRequest.preview?.previewDigest,
    pullRequest.preview?.suggestedTitle, pullRequest.preview?.suggestedBody]);

  const receipt = result?.receipt[0] ?? preview?.receipt[0];
  const settlement = result ?? preview;
  const complete = settlement?.deliveryComplete === true;
  const handoff = settlement?.targetHandoff;
  const verification = settlement?.targetVerification;
  const totals = useMemo(() => preview?.files.reduce((value, file) => ({
    additions: value.additions + file.additions,
    deletions: value.deletions + file.deletions,
  }), { additions: 0, deletions: 0 }), [preview?.files]);
  const busy = delivery.phase === "previewing"
    || delivery.phase === "committing"
    || delivery.phase === "reconciling";
  const worktree = executionEnvironment === "worktree";
  const push = delivery.push;
  const pushBusy = push.phase === "previewing" || push.phase === "pushing" || push.phase === "reconciling";
  const pullRequestBusy = pullRequest.phase === "previewing" || pullRequest.phase === "creating"
    || pullRequest.phase === "reconciling";

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={t(worktree ? "delivery.worktree.title" : "delivery.title")}
      description={t(worktree ? "delivery.worktree.description" : "delivery.description")}
      closeLabel={t("common.close")}
      icon={<GitCommitHorizontal className="size-4" aria-hidden="true" />}
    >
      <div className="p-4">
        {(delivery.phase === "previewing" || preview === null && delivery.error.length === 0) && (
          <div className="flex min-h-32 items-center justify-center gap-2 text-xs text-[var(--muted-foreground)]">
            <LoaderCircle className="size-4 animate-spin" aria-hidden="true" />
            {t("delivery.loading")}
          </div>
        )}

        {delivery.error.length > 0 && delivery.phase !== "unconfirmed" && (
          <DeliveryNotice
            tone="danger"
            title={t("delivery.error.title")}
            description={t("delivery.error.description")}
            evidence={delivery.error}
          />
        )}

        {preview?.outcome === "READY" && result === null
          && delivery.phase !== "unconfirmed" && delivery.phase !== "reconciling" && (
          <div className="space-y-4">
            <dl className="grid grid-cols-[6.5rem_minmax(0,1fr)] gap-x-3 gap-y-2 rounded-lg border bg-[var(--card)]/55 p-3 text-xs">
              <dt className="text-[var(--muted-foreground)]">{t("delivery.branch")}</dt>
              <dd className="truncate font-medium">{preview.branch}</dd>
              <dt className="text-[var(--muted-foreground)]">{t("delivery.files")}</dt>
              <dd className="font-medium">
                {preview.files.length} · {totals === undefined ? "" : t("delivery.fileStats", totals)}
              </dd>
            </dl>
            <ul className="max-h-44 space-y-1 overflow-y-auto rounded-lg border p-2" aria-label={t("delivery.files")}>
              {preview.files.map((file) => (
                <li key={file.path} className="flex items-center gap-2 rounded px-2 py-1.5 text-xs">
                  <span className="shrink-0 text-[0.68rem] font-medium text-[var(--muted-foreground)]">
                    {deliveryFileStatusLabel(file.status, t)}
                  </span>
                  <span className="min-w-0 flex-1 truncate font-mono">{file.path}</span>
                  <span className="shrink-0 tabular-nums text-[0.68rem]">
                    <span className="text-[var(--success)]">+{file.additions}</span>{" "}
                    <span className="text-[var(--danger)]">−{file.deletions}</span>
                  </span>
                </li>
              ))}
            </ul>
            <label className="block text-xs font-medium">
              {t("delivery.message")}
              <textarea
                className="mt-1.5 min-h-20 w-full resize-y rounded-lg border bg-[var(--background)] px-3 py-2 text-sm leading-5 outline-none focus:border-[var(--ring)] focus:ring-2 focus:ring-[var(--ring)]/20"
                value={message}
                maxLength={8_192}
                disabled={busy}
                onChange={(event) => setMessage(event.target.value)}
              />
            </label>
            <div className="flex justify-end gap-2">
              <Button variant="ghost" onClick={() => onOpenChange(false)} disabled={busy}>
                {t("common.cancel")}
              </Button>
              <Button
                variant="primary"
                disabled={message.trim().length === 0 || busy}
                onClick={() => void onCommit(message.trim())}
              >
                {delivery.phase === "committing" && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                {delivery.phase === "committing"
                  ? t(worktree ? "delivery.worktree.applying" : "delivery.committing")
                  : t(worktree ? "delivery.worktree.apply" : "delivery.commit")}
              </Button>
            </div>
          </div>
        )}

        {complete && receipt !== undefined
          && push.phase === "idle" && pullRequest.phase === "idle" && (
          <DeliveryNotice
            tone="success"
            title={handoff?.kind === "MANAGED"
              ? t("delivery.worktree.applied.title")
              : result?.outcome === "COMMITTED" ? t("delivery.committed.title")
              : t("delivery.already.title")}
            description={handoff?.kind === "MANAGED"
              ? t("delivery.worktree.applied.description", { branch: handoff.targetBranch })
              : result?.outcome === "COMMITTED" ? t("delivery.committed.description", { branch: receipt.branch })
              : t("delivery.already.description")}
            detail={t("delivery.commitId", { oid: receipt.commitOid.slice(0, 12) })}
            action={(
              <div className="flex flex-wrap gap-2">
                {onPreviewPush !== undefined && push.phase === "idle" && (
                  <Button size="sm" variant="primary" onClick={() => void onPreviewPush()}>
                    <CloudUpload className="size-3.5" aria-hidden="true" />
                    {t("delivery.push.action")}
                  </Button>
                )}
                {onDone !== undefined && (
                  <Button size="sm" variant={onPreviewPush === undefined ? "primary" : "ghost"} onClick={onDone}>
                    {t("delivery.returnTask")}
                  </Button>
                )}
              </div>
            )}
          />
        )}

        {push.phase === "previewing" && (
          <div className="mt-3 flex min-h-20 items-center justify-center gap-2 rounded-lg border text-xs text-[var(--muted-foreground)]">
            <LoaderCircle className="size-4 animate-spin" aria-hidden="true" />
            {t("delivery.push.loading")}
          </div>
        )}

        {push.error.length > 0 && push.phase !== "unconfirmed" && (
          <div className="mt-3">
            <DeliveryNotice tone="danger" title={t("delivery.push.error.title")}
              description={t("delivery.push.error.description")} evidence={push.error} />
          </div>
        )}

        {push.preview?.outcome === "READY" && push.result === null
          && push.phase !== "unconfirmed" && push.phase !== "reconciling" && (
          <div className="mt-3">
            <DeliveryNotice
              tone="warning"
              title={t("delivery.push.ready.title")}
              description={t("delivery.push.ready.description", {
                branch: push.preview.branch,
                remote: push.preview.remoteLocation,
              })}
              detail={`${push.preview.remoteLocation} · ${push.preview.branch} · ${push.preview.localOid.slice(0, 12)}`}
              action={onPush === undefined ? undefined : (
                <Button size="sm" variant="primary" onClick={() => void onPush()} disabled={pushBusy || !complete}>
                  {push.phase === "pushing" && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                  {t(push.phase === "pushing" ? "delivery.push.pushing" : "delivery.push.confirm", {
                    remote: push.preview.remoteLocation,
                  })}
                </Button>
              )}
            />
          </div>
        )}

        {(push.result?.outcome === "PUSHED" || push.result?.outcome === "ALREADY_PUSHED"
          || push.preview?.outcome === "ALREADY_PUSHED") && pullRequest.phase === "idle" && (
          <div className="mt-3">
            <DeliveryNotice
              tone="success"
              title={t(push.result?.outcome === "PUSHED"
                ? "delivery.push.success.title" : "delivery.push.already.title")}
              description={t(push.result?.outcome === "PUSHED"
                ? "delivery.push.success.description" : "delivery.push.already.description", {
                branch: push.result?.receipt[0]?.branch ?? push.preview?.receipt[0]?.branch ?? "",
                remote: push.result?.receipt[0]?.remoteLocation
                  ?? push.preview?.receipt[0]?.remoteLocation ?? "",
              })}
              action={onPreviewPullRequest === undefined && onDone === undefined ? undefined : (
                <div className="flex flex-wrap gap-2">
                  {onPreviewPullRequest !== undefined && pullRequest.phase === "idle" && (
                    <Button size="sm" variant="primary" onClick={() => void onPreviewPullRequest()}>
                      <GitPullRequest className="size-3.5" aria-hidden="true" />
                      {t("delivery.pullRequest.action")}
                    </Button>
                  )}
                  {onDone !== undefined && (
                    <Button size="sm" variant="ghost" onClick={onDone}>
                      {t("delivery.returnTask")}
                    </Button>
                  )}
                </div>
              )}
            />
          </div>
        )}

        {push.preview?.outcome === "UNAVAILABLE" && (
          <div className="mt-3">
            <DeliveryNotice tone="warning" title={t("delivery.push.unavailable.title")}
              description={t("delivery.push.unavailable.description")}
              evidence={technicalDeliveryEvidence(push.preview.reasonCode, push.preview.explanation)}
              action={onPreviewPush === undefined ? undefined
                : <Button size="sm" onClick={() => void onPreviewPush()}>{t("delivery.push.refresh")}</Button>} />
          </div>
        )}

        {(push.result?.outcome === "STALE" || push.result?.outcome === "NOT_PUSHED") && (
          <div className="mt-3">
            <DeliveryNotice tone="warning" title={t(push.result.outcome === "STALE"
              ? "delivery.push.stale.title" : "delivery.push.notPushed.title")}
              description={t(push.result.outcome === "STALE"
                ? "delivery.push.stale.description" : "delivery.push.notPushed.description")}
              evidence={technicalDeliveryEvidence(push.result.reasonCode, push.result.explanation)}
              action={onPreviewPush === undefined ? undefined
                : <Button size="sm" onClick={() => void onPreviewPush()}>{t("delivery.push.refresh")}</Button>} />
          </div>
        )}

        {(push.result?.outcome === "UNKNOWN" || push.phase === "unconfirmed"
          || push.phase === "reconciling" && push.result === null) && (
          <div className="mt-3">
            <DeliveryNotice tone="warning" title={t("delivery.push.unknown.title")}
              description={t("delivery.push.unknown.description")}
              evidence={push.result?.outcome === "UNKNOWN"
                ? technicalDeliveryEvidence(push.result.reasonCode, push.result.explanation) : push.error}
              action={onReconcilePush === undefined ? undefined : (
                <Button size="sm" onClick={() => void onReconcilePush()} disabled={pushBusy}>
                  {push.phase === "reconciling"
                    && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                  {t(push.phase === "reconciling" ? "delivery.push.reconciling" : "delivery.push.reconcile")}
                </Button>
              )} />
          </div>
        )}

        {pullRequest.phase === "previewing" && (
          <div className="mt-3 flex min-h-20 items-center justify-center gap-2 rounded-lg border text-xs text-[var(--muted-foreground)]">
            <LoaderCircle className="size-4 animate-spin" aria-hidden="true" />
            {t("delivery.pullRequest.loading")}
          </div>
        )}

        {pullRequest.error.length > 0 && pullRequest.phase !== "unconfirmed" && (
          <div className="mt-3">
            <DeliveryNotice
              tone="danger"
              title={t("delivery.pullRequest.error.title")}
              description={t("delivery.pullRequest.error.description")}
              evidence={pullRequest.error}
            />
          </div>
        )}

        {pullRequest.preview?.outcome === "READY" && pullRequest.result === null
          && pullRequest.phase !== "unconfirmed" && pullRequest.phase !== "reconciling" && (
          <section className="mt-3 space-y-4 rounded-lg border bg-[var(--card)]/55 p-4">
            <div>
              <div className="flex items-center gap-2">
                <GitPullRequest className="size-4 text-[var(--accent-foreground)]" aria-hidden="true" />
                <h3 className="text-sm font-semibold">{t("delivery.pullRequest.ready.title")}</h3>
              </div>
              <p className="mt-1 text-xs leading-5 text-[var(--muted-foreground)]">
                {t("delivery.pullRequest.ready.description", {
                  repository: pullRequest.preview.repository,
                  base: pullRequest.preview.baseBranch,
                  head: pullRequest.preview.headBranch,
                })}
              </p>
            </div>
            <label className="block text-xs font-medium">
              {t("delivery.pullRequest.title")}
              <input
                className="mt-1.5 w-full rounded-lg border bg-[var(--background)] px-3 py-2 text-sm outline-none focus:border-[var(--ring)] focus:ring-2 focus:ring-[var(--ring)]/20"
                value={pullRequestTitle}
                maxLength={256}
                disabled={pullRequestBusy}
                onChange={(event) => setPullRequestTitle(event.target.value)}
              />
            </label>
            <label className="block text-xs font-medium">
              {t("delivery.pullRequest.body")}
              <textarea
                className="mt-1.5 min-h-28 w-full resize-y rounded-lg border bg-[var(--background)] px-3 py-2 text-sm leading-5 outline-none focus:border-[var(--ring)] focus:ring-2 focus:ring-[var(--ring)]/20"
                value={pullRequestBody}
                maxLength={32_768}
                disabled={pullRequestBusy}
                onChange={(event) => setPullRequestBody(event.target.value)}
              />
            </label>
            <label className="flex items-center gap-2 text-xs text-[var(--muted-foreground)]">
              <input
                type="checkbox"
                className="size-4 rounded border accent-[var(--primary)]"
                checked={pullRequestDraft}
                disabled={pullRequestBusy}
                onChange={(event) => setPullRequestDraft(event.target.checked)}
              />
              {t("delivery.pullRequest.draft")}
            </label>
            <div className="flex justify-end gap-2">
              <Button size="sm" variant="ghost" onClick={() => onOpenChange(false)} disabled={pullRequestBusy}>
                {t("common.cancel")}
              </Button>
              <Button
                size="sm"
                variant="primary"
                disabled={pullRequestTitle.trim().length === 0 || pullRequestBusy || onCreatePullRequest === undefined}
                onClick={() => void onCreatePullRequest?.(
                  pullRequestTitle.trim(),
                  pullRequestBody.trim(),
                  pullRequestDraft,
                )}
              >
                {pullRequest.phase === "creating"
                  && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                {t(pullRequest.phase === "creating"
                  ? "delivery.pullRequest.creating" : "delivery.pullRequest.confirm")}
              </Button>
            </div>
          </section>
        )}

        {(pullRequest.result?.outcome === "CREATED" || pullRequest.result?.outcome === "ALREADY_CREATED"
          || pullRequest.preview?.outcome === "ALREADY_EXISTS")
          && (pullRequest.result?.receipt[0] ?? pullRequest.preview?.receipt[0]) !== undefined && (() => {
            const pullRequestReceipt = pullRequest.result?.receipt[0] ?? pullRequest.preview?.receipt[0];
            if (pullRequestReceipt === undefined) return null;
            return (
              <div className="mt-3">
                <DeliveryNotice
                  tone="success"
                  title={t(pullRequest.result?.outcome === "CREATED"
                    ? "delivery.pullRequest.success.title" : "delivery.pullRequest.already.title")}
                  description={t("delivery.pullRequest.success.description", {
                    number: pullRequestReceipt.number,
                    title: pullRequestReceipt.title,
                  })}
                  detail={`${pullRequestReceipt.repository} · ${pullRequestStateLabel(pullRequestReceipt.state, t)} · ${pullRequestReceipt.baseBranch} ← ${pullRequestReceipt.headBranch}`}
                  action={(
                    <div className="flex flex-wrap gap-2">
                      <Button size="sm" variant="primary"
                        onClick={() => void resolvePlatformBridge().openExternalUrl(pullRequestReceipt.url)}>
                        <GitPullRequest className="size-3.5" aria-hidden="true" />
                        {t("delivery.pullRequest.open")}
                      </Button>
                      {onDone !== undefined && (
                        <Button size="sm" variant="ghost" onClick={onDone}>
                          {t("delivery.returnTask")}
                        </Button>
                      )}
                    </div>
                  )}
                />
              </div>
            );
          })()}

        {pullRequest.preview?.outcome === "UNAVAILABLE" && (
          <div className="mt-3">
            <DeliveryNotice
              tone="warning"
              title={t("delivery.pullRequest.unavailable.title")}
              description={t("delivery.pullRequest.unavailable.description")}
              evidence={technicalDeliveryEvidence(
                pullRequest.preview.reasonCode,
                pullRequest.preview.explanation,
              )}
              action={onPreviewPullRequest === undefined ? undefined : (
                <Button size="sm" onClick={() => void onPreviewPullRequest()}>
                  {t("delivery.pullRequest.refresh")}
                </Button>
              )}
            />
          </div>
        )}

        {(pullRequest.result?.outcome === "STALE" || pullRequest.result?.outcome === "NOT_CREATED") && (
          <div className="mt-3">
            <DeliveryNotice
              tone="warning"
              title={t(pullRequest.result.outcome === "STALE"
                ? "delivery.pullRequest.stale.title" : "delivery.pullRequest.notCreated.title")}
              description={t(pullRequest.result.outcome === "STALE"
                ? "delivery.pullRequest.stale.description" : "delivery.pullRequest.notCreated.description")}
              evidence={technicalDeliveryEvidence(
                pullRequest.result.reasonCode,
                pullRequest.result.explanation,
              )}
              action={onPreviewPullRequest === undefined ? undefined : (
                <Button size="sm" onClick={() => void onPreviewPullRequest()}>
                  {t("delivery.pullRequest.refresh")}
                </Button>
              )}
            />
          </div>
        )}

        {(pullRequest.result?.outcome === "UNKNOWN" || pullRequest.phase === "unconfirmed"
          || pullRequest.phase === "reconciling" && pullRequest.result === null) && (
          <div className="mt-3">
            <DeliveryNotice
              tone="warning"
              title={t("delivery.pullRequest.unknown.title")}
              description={t("delivery.pullRequest.unknown.description")}
              evidence={pullRequest.result?.outcome === "UNKNOWN"
                ? technicalDeliveryEvidence(pullRequest.result.reasonCode, pullRequest.result.explanation) : pullRequest.error}
              action={onReconcilePullRequest === undefined ? undefined : (
                <Button size="sm" onClick={() => void onReconcilePullRequest()} disabled={pullRequestBusy}>
                  {pullRequest.phase === "reconciling"
                    && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                  {t(pullRequest.phase === "reconciling"
                    ? "delivery.pullRequest.reconciling" : "delivery.pullRequest.reconcile")}
                </Button>
              )}
            />
          </div>
        )}

        {!complete && handoff?.kind === "MANAGED" && receipt !== undefined
          && delivery.phase !== "unconfirmed" && (
          <DeliveryNotice
            tone={verification?.status === "FAILED" ? "danger" : "warning"}
            title={t(handoff.status === "UNKNOWN" ? "delivery.target.unknown.title"
              : handoff.status !== "CONFIRMED" ? "delivery.worktree.pending.title"
              : verification?.status === "UNAVAILABLE" ? "delivery.target.unavailable.title"
              : verification?.status === "FAILED" ? "delivery.target.failed.title"
              : verification?.status === "UNKNOWN" ? "delivery.target.verificationUnknown.title"
              : "delivery.target.verifying.title")}
            description={t(handoff.status === "UNKNOWN" ? "delivery.target.unknown.description"
              : handoff.status !== "CONFIRMED" ? "delivery.worktree.pending.description"
              : verification?.status === "UNAVAILABLE" ? "delivery.target.unavailable.description"
              : verification?.status === "FAILED" ? "delivery.target.failed.description"
              : verification?.status === "UNKNOWN" ? "delivery.target.verificationUnknown.description"
              : "delivery.target.verifying.description")}
            detail={t("delivery.commitId", { oid: receipt.commitOid.slice(0, 12) })}
            evidence={[technicalDeliveryEvidence(handoff.reasonCode, handoff.explanation),
              technicalDeliveryEvidence(verification?.reasonCode ?? "", verification?.explanation ?? "")]
              .filter(Boolean).join("\n")}
            action={(
              <div className="flex flex-wrap gap-2">
                {(handoff.status === "NOT_STARTED" || handoff.status === "OBJECTS_IMPORTED")
                  && verification?.status === "NOT_STARTED" && (
                  <Button size="sm" variant="primary" onClick={() => void onCommit(receipt.message)} disabled={busy}>
                    {delivery.phase === "committing"
                      && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                    {delivery.phase === "committing"
                      ? t("delivery.worktree.applying") : t("delivery.worktree.apply")}
                  </Button>
                )}
                {handoff.status === "CONFIRMED" && verification?.status === "NOT_STARTED" && (
                  <Button size="sm" variant="primary" onClick={() => void onCommit(receipt.message)} disabled={busy}>
                    {delivery.phase === "committing"
                      && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                    {t("delivery.target.verify")}
                  </Button>
                )}
                <Button size="sm" onClick={() => void onReconcile()} disabled={busy}>
                  {delivery.phase === "reconciling"
                    && <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />}
                  {t(delivery.phase === "reconciling" ? "delivery.reconciling" : "delivery.target.reconcile")}
                </Button>
                {onDone !== undefined && (
                  <Button size="sm" variant="ghost" onClick={onDone}>{t("delivery.returnTask")}</Button>
                )}
              </div>
            )}
          />
        )}

        {preview?.outcome === "UNAVAILABLE" && (
          <DeliveryNotice
            tone="warning"
            title={t("delivery.unavailable.title")}
            description={deliverySummary(preview.reasonCode, t("delivery.unavailable.description"), locale)}
            evidence={technicalDeliveryEvidence(preview.reasonCode, preview.explanation)}
            action={<Button size="sm" onClick={() => void onRefresh()}>{t("delivery.refresh")}</Button>}
          />
        )}

        {result?.outcome === "STALE" && (
          <DeliveryNotice
            tone="warning"
            title={t("delivery.stale.title")}
            description={deliverySummary(result.reasonCode, t("delivery.stale.description"), locale)}
            evidence={technicalDeliveryEvidence(result.reasonCode, result.explanation)}
            action={<Button size="sm" onClick={() => void onRefresh()}>{t("delivery.refresh")}</Button>}
          />
        )}

        {(result?.outcome === "UNKNOWN" || delivery.phase === "unconfirmed"
          || delivery.phase === "reconciling" && result === null) && (
          <DeliveryNotice
            tone="warning"
            title={t("delivery.unknown.title")}
            description={t("delivery.unknown.description")}
            evidence={result?.outcome === "UNKNOWN"
                ? technicalDeliveryEvidence(result.reasonCode, result.explanation) : delivery.error}
            action={(
              <Button size="sm" onClick={() => void onReconcile()} disabled={busy}>
                {delivery.phase === "reconciling"
                  ? <LoaderCircle className="size-3.5 animate-spin" aria-hidden="true" />
                  : <RefreshCw className="size-3.5" aria-hidden="true" />}
                {delivery.phase === "reconciling" ? t("delivery.reconciling") : t("delivery.reconcile")}
              </Button>
            )}
          />
        )}

        {result?.outcome === "NOT_COMMITTED" && (
          <DeliveryNotice
            tone="danger"
            title={t("delivery.failed.title")}
            description={deliverySummary(result.reasonCode, t("delivery.failed.description"), locale)}
            evidence={technicalDeliveryEvidence(result.reasonCode, result.explanation)}
            action={<Button size="sm" onClick={() => void onRefresh()}>{t("delivery.refresh")}</Button>}
          />
        )}
      </div>
    </Dialog>
  );
}

function deliveryFileStatusLabel(
  status: "ADDED" | "MODIFIED" | "DELETED",
  t: ReturnType<typeof useProductI18n>["t"],
): string {
  switch (status) {
    case "ADDED": return t("review.file.status.added");
    case "DELETED": return t("review.file.status.deleted");
    case "MODIFIED": return t("review.file.status.modified");
  }
}

function pullRequestStateLabel(
  state: string,
  t: ReturnType<typeof useProductI18n>["t"],
): string {
  switch (state) {
    case "OPEN": return t("delivery.pullRequest.state.open");
    case "CLOSED": return t("delivery.pullRequest.state.closed");
    case "MERGED": return t("delivery.pullRequest.state.merged");
    default: return state;
  }
}

function technicalDeliveryEvidence(reasonCode: string, explanation: string): string {
  return [reasonCode.trim(), explanation.trim()].filter((value) => value.length > 0).join("\n");
}

function DeliveryNotice({
  tone,
  title,
  description,
  detail,
  evidence,
  action,
}: {
  readonly tone: "success" | "warning" | "danger";
  readonly title: string;
  readonly description: string;
  readonly detail?: string;
  readonly evidence?: string;
  readonly action?: React.ReactNode;
}) {
  const Icon = tone === "success" ? CheckCircle2 : AlertTriangle;
  return (
    <section className={cx(
      "rounded-lg border p-4",
      tone === "success" && "border-[var(--success)]/30 bg-[var(--success)]/8",
      tone === "warning" && "border-[var(--warning)]/30 bg-[var(--warning)]/8",
      tone === "danger" && "border-[var(--danger)]/30 bg-[var(--danger)]/8",
    )}>
      <div className="flex items-start gap-3">
        <Icon className={cx(
          "mt-0.5 size-4 shrink-0",
          tone === "success" ? "text-[var(--success)]" : tone === "warning" ? "text-[var(--warning)]" : "text-[var(--danger)]",
        )} aria-hidden="true" />
        <div className="min-w-0 flex-1">
          <h3 className="text-sm font-semibold">{title}</h3>
          <p className="mt-1 text-xs leading-5 text-[var(--muted-foreground)]">{description}</p>
          {detail !== undefined && detail.length > 0 && (
            <p className="mt-2 break-words font-mono text-[0.68rem] text-[var(--muted-foreground)]">{detail}</p>
          )}
          {evidence !== undefined && evidence.length > 0 && (
            <DiagnosticDisclosure evidence={evidence} className="mt-2" />
          )}
          {action !== undefined && <div className="mt-3">{action}</div>}
        </div>
      </div>
    </section>
  );
}
