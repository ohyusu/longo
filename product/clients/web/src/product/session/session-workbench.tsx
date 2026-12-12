import type { PlatformBridge } from "@ohyusu/longo-app-client/platform";
import { SettingsUpdateSection, type UpdateState } from "@/product/settings/settings-update-section";
import { useEffect, useState, useSyncExternalStore, type SyntheticEvent } from "react";
import { useSessionI18n } from "@/product/i18n/session-authority-i18n";
import { sessionObject, sessionText, type SessionDeliveryCommitResult, type SessionDeliveryPreviewResult } from "@ohyusu/longo-app-client/client";
import { taskReference } from "./session-task-reference";
import { SessionResults } from "./session-results";
import { SessionPauseControls } from "./session-pause-controls";
import { PreparedOperationReview } from "./prepared-operation-review";
import { SESSION_CONTROL_OFFER_LIMIT, type SessionCommandCard, type SessionControlStore } from "./session-control-store";

/** Session control UI bound to original authority references, without a local approval broker or implicit retry. */
export function SessionWorkbench({ store, platform }: { readonly store: SessionControlStore; readonly platform?: PlatformBridge }) {
  const { t } = useSessionI18n();
  const state = useSyncExternalStore(store.subscribe, store.getSnapshot);
  useEffect(() => store.observe(), [store]);
  const [update, setUpdate] = useState<UpdateState>();
  const checkUpdate = async () => {
    if (!platform || update?.phase === "installing" || update?.phase === "checking") return;
    setUpdate({ phase: "checking" });
    try {
      const result = await platform.checkUpdate();
      setUpdate(result.supported ? { phase: result.value.available ? "available" : "current", version: result.value.version }
        : { phase: "error", reason: result.reason });
    } catch { setUpdate({ phase: "error", reason: "desktop.updateCheckFailed" }); }
  };
  const [switching, setSwitching] = useState(false);
  const [blockedSwitch, setBlockedSwitch] = useState(false);
  useEffect(() => platform?.onWorkspaceTransition(event => setSwitching(event.status === "started")), [platform]);
  const transitioning = switching || update?.phase === "installing";
  const [copiedReference, setCopiedReference] = useState<string>();
  const [referenceInput, setReferenceInput] = useState("");
  const reference = taskReference(state.selection, state.deliveryIntents);
  function updateDownload(event: SyntheticEvent<HTMLAnchorElement>) {
    const current = store.exportReference();
    if (current === undefined) {
      event.preventDefault();
    } else {
      event.currentTarget.href = referenceUrl(current);
    }
  }
  const [commitDrafts, setCommitDrafts] = useState<ReadonlyMap<string, string>>(() => new Map());
  const preview = state.deliveryPreview;
  const draftKey = preview?.outcome === "READY"
    ? JSON.stringify([state.parentScope, preview.scope, preview.sessionId, preview.reviewRef, preview.previewDigest]) : "";
  const commitMessage = commitDrafts.get(draftKey) ?? "";
  function setCommitMessage(text: string, key = draftKey) {
    setCommitDrafts(current => {
      const next = new Map(current);
      if (text.length > 0) next.set(key, text);
      else next.delete(key);
      return next;
    });
  }
  // Only the exact message saved with an original delivery is recoverable.
  // A failed journal write or a later edit must keep its own draft.
  useEffect(() => {
    setCommitDrafts(current => {
      const next = new Map(current);
      for (const item of state.deliveryIntents) {
        const key = JSON.stringify([state.parentScope, item.scope, item.sessionId, item.reviewRef, item.previewDigest]);
        if (next.get(key)?.trim() === item.message) next.delete(key);
      }
      return next.size === current.size ? current : next;
    });
  }, [state.deliveryIntents, state.parentScope]);
  const owner = store.instructionDraftOwner();
  const hasDraft = owner !== undefined || commitDrafts.size > 0;
  function transitionBlocked() {
    const latest = store.getSnapshot();
    return transitioning || latest.busy || latest.controlsInFlight.length > 0
      || store.instructionDraftOwner() !== undefined || commitDrafts.size > 0;
  }
  const blocked = transitionBlocked();
  const reason = t(hasDraft ? "session.control.pendingDraft" : "session.control.pendingTransition");
  useEffect(() => platform?.onMenuCommand((command) => {
    if (command === "open-updates") void checkUpdate();
    if (command === "reveal-project") void platform.revealWorkspace();
    if (command === "select-project") {
      const stop = transitionBlocked();
      setBlockedSwitch(stop);
      if (!stop) void platform.selectWorkspace();
    }
    if (command === "new-task" && !transitioning && !store.getSnapshot().busy) void store.create();
  }), [platform, store, update, switching, commitDrafts]);
  const [scope, setScope] = useState(""); const [session, setSession] = useState(""); const [turn, setTurn] = useState("");
  const progress = state.turn === undefined ? undefined : sessionObject(sessionObject(state.turn.turn).progress);
  const originals = state.deliveryIntents.filter(p => p.scope === state.selection?.scope && p.sessionId === state.selection.sessionId);
  const committedPreview = state.deliveryPreview?.outcome === "ALREADY_COMMITTED" ? state.deliveryPreview : undefined;
  const previewReceipt = committedPreview?.receipt[0];
  const controlCapacityReached = state.controlsInFlight.length >= SESSION_CONTROL_OFFER_LIMIT;
  const cancelPending = state.controlsInFlight.some(original => original.method === "turn/cancel"
    && original.params.scope === state.selection?.scope && original.params.sessionId === state.selection.sessionId
    && "turnId" in state.selection && original.params.turnId === state.selection.turnId);
  return <main className="mx-auto flex min-h-screen max-w-5xl flex-col gap-6 p-8">
    <header className="flex items-center justify-between gap-4">
      <div><h1 className="text-2xl font-semibold">{t("product.name")}</h1>
        <p>{state.authority.mode === "MANAGED" ? t("session.control.managed") : t("session.control.local")}</p></div>
      <button type="button" disabled={state.busy} onClick={() => void store.create()}>{t("session.new")}</button>
    </header>
    {update && platform && <SettingsUpdateSection state={update} onCheck={checkUpdate}
      restartBlocked={blocked} restartBlockedMessage={reason}
      onInstall={() => {
        if (update.phase !== "available" || transitionBlocked()) return;
        setUpdate({ phase: "installing", version: update.version });
        void platform.restartToUpdate().then((result) => {
          if (!result.supported) setUpdate({ phase: "error", reason: result.reason });
        }).catch(() => setUpdate({ phase: "error", reason: "desktop.updateInstallFailed" }));
      }} />}
    {blocked && blockedSwitch && update?.phase !== "available" && <p role="status">{reason}</p>}
    {(blockedSwitch || update?.phase === "available") && <>
      {owner && (owner.scope !== state.selection?.scope || owner.sessionId !== state.selection.sessionId) &&
        <button type="button" disabled={state.busy} onClick={() => void store.select(owner)}>{t("session.control.openDraft")}</button>}
      {Array.from(commitDrafts, ([key, text]) => key !== draftKey &&
        <label key={key}>{t("session.control.savedMessage")}
          <input value={text} onChange={event => setCommitMessage(event.target.value, key)} />
        </label>)}
    </>}
    {state.diagnostic !== undefined && <p role="alert">{state.diagnostic}</p>}
    <section className="flex flex-col gap-3 rounded-lg border p-5" aria-label={t("session.control.current")}>
      <h2 className="text-lg font-medium">{state.selection === undefined ? t("session.control.choose") : t("session.control.task", { sessionId: state.selection.sessionId })}</h2>
      {state.selection !== undefined && <details>
        <summary>{t("session.control.reference")}</summary>
        <p>{t("session.control.referenceDetail")}</p>
        <pre className="overflow-auto whitespace-pre-wrap">{reference === undefined ? "" : JSON.stringify(JSON.parse(reference), null, 2)}</pre>
        <button type="button" onClick={() => {
          const current = store.exportReference();
          if (current === undefined) { setCopiedReference(undefined); return; }
          void navigator.clipboard.writeText(current).then(() => setCopiedReference(current), () => setCopiedReference(undefined));
        }}>
          {t("session.control.copyReference")}</button>
        <a download="longo-session.json" href={referenceUrl(reference!)} onClick={updateDownload} onAuxClick={updateDownload} onContextMenu={updateDownload}>
          {t("session.control.saveReference")}</a>
        {copiedReference === reference && <p role="status">{t("session.control.referenceCopied")}</p>}
      </details>}
      {state.snapshot !== undefined && <p>{t("session.control.lifecycle", { state: sessionText(state.snapshot.lifecycle) })}</p>}
      {progress !== undefined && <p>{t("session.control.turn", { state: sessionText(progress.state) })}
        {progress.termination === undefined ? "" : ` · ${sessionText(sessionObject(progress.termination).reason)}`}</p>}
      <div className="flex gap-4">
        <button type="button" disabled={state.busy || state.selection === undefined} onClick={() => void store.refresh()}>{t("session.control.refresh")}</button>
        <button type="button" disabled={controlCapacityReached || cancelPending || state.selection === undefined || !("turnId" in state.selection)}
          onClick={() => void store.cancel()}>{t("session.control.cancel")}</button>
      </div>
      <p>{t("session.control.cancelDetail")}</p>
      <SessionPauseControls store={store} state={state} />
      <form className="flex flex-col gap-3" onSubmit={event => { event.preventDefault(); void store.submit(state.instructionDraft); }}>
        <label htmlFor="session-input">{t("session.control.instruction")}</label>
        <textarea id="session-input" value={state.instructionDraft} disabled={transitioning || state.selection === undefined} onChange={event => store.editInstruction(event.target.value)} rows={4} />
        <button type="submit" disabled={state.busy || state.selection === undefined || state.instructionDraft.length === 0 || state.submissionReadiness !== "READY"}>{t("session.control.submit")}</button>
      </form>
      {state.submissionReadiness !== "READY" && <p>{t("session.control.notReady")}</p>}
    </section>
    {state.modelProgress !== undefined && <section className="flex flex-col gap-3 rounded-lg border p-5" aria-label={t("session.preview.heading")}>
      <h2 className="text-lg font-medium">{t("session.preview.heading")}</h2>
      <p>{t("session.preview.description")}</p>
      <pre className="max-h-64 overflow-auto whitespace-pre-wrap break-words">{state.modelProgress.text}</pre>
      {state.modelProgress.truncated && <p>{t("session.preview.truncated")}</p>}
      {state.modelProgress.observationClosed && <p>{t("session.preview.closed")}</p>}
    </section>}
    <SessionResults {...(state.turn === undefined ? {} : { turn: state.turn })} outputs={state.outputs} />
    {state.authority.mode === "MANAGED" && <section className="flex flex-col gap-3 rounded-lg border p-5" aria-label={t("session.workspace.region")}>
      <h2 className="text-lg font-medium">{t("session.workspace.heading")}</h2>
      <p>{t("session.workspace.description")}</p>
      <button type="button" disabled={state.busy || state.selection === undefined} onClick={() => void store.reviewWorkspace()}>{t("session.workspace.review")}</button>
      {state.workspaceReview !== undefined && <>
        <p>{t("session.workspace.baseVerification", { base: state.workspaceReview.baseCommit, status: state.workspaceReview.verification.status })}</p>
        {state.workspaceReview.verification.status === "VERIFIED"
          ? <p>{t("session.workspace.verifiedTurn", { kind: state.workspaceReview.verification.kind, turnId: state.workspaceReview.verification.turnId })}</p>
          : <p>{state.workspaceReview.verification.reasonCode}</p>}
        {state.workspaceReview.files.map(file => <details key={file.path} className="rounded border p-3">
          <summary>{file.path} · +{file.additions} −{file.deletions}</summary><pre className="overflow-auto whitespace-pre-wrap">{file.patch || t("session.workspace.patchUnavailable")}</pre>
        </details>)}
        <button type="button" disabled={state.busy || state.workspaceReview.verification.status !== "VERIFIED"}
          onClick={() => void store.previewDelivery()}>{t("session.delivery.preview")}</button>
      </>}
      {state.deliveryPreview !== undefined && <div>
        {previewReceipt === undefined && <p>{t("session.delivery.previewOutcome", { outcome: state.deliveryPreview.outcome })}</p>}
        {committedPreview && previewReceipt && !sameDelivery(previewReceipt, state.deliveryResult) &&
          <SessionDeliveryStatus result={committedPreview} previewOperationId={previewReceipt.operationId} />}
        {state.deliveryPreview.explanation && <p>{state.deliveryPreview.explanation}</p>}
        {state.deliveryPreview.outcome === "READY" && <form className="flex flex-col gap-3" onSubmit={event => {
          event.preventDefault(); void store.commitDelivery(commitMessage || state.deliveryPreview!.suggestedMessage);
        }}>
          <p>{t("session.delivery.commitDescription", { count: state.deliveryPreview.files.length, branch: state.deliveryPreview.branch })}</p>
          <label>{t("session.delivery.message")}<input disabled={transitioning} value={commitMessage} placeholder={state.deliveryPreview.suggestedMessage} onChange={event => setCommitMessage(event.target.value)} /></label>
          <button type="submit" disabled={state.busy || state.deliveryIntents.some(p => p.scope === state.selection?.scope && p.sessionId === state.selection.sessionId && p.reviewRef === state.workspaceReview?.reviewRef)}>{t("session.delivery.commit")}</button>
        </form>}
      </div>}
      {originals.map(original => {
        const label = t("session.delivery.original", { operationId: original.operationId });
        return <div key={original.operationId} role="group" aria-label={label}>
          <p>{label}</p><p>{original.message}</p>
          <button type="button" disabled={state.busy} onClick={() => void store.reconcileDelivery(original)}>{t("session.delivery.observe")}</button>
          <button type="button" disabled={state.busy} onClick={() => void store.retryDelivery(original)}>{t("session.delivery.retry")}</button>
          {state.deliveryResult && sameDelivery(original, state.deliveryResult) && <SessionDeliveryStatus result={state.deliveryResult} />}
        </div>;
      })}
    </section>}
    {state.interactions.map(observed => {
      const interaction = sessionObject(observed.interaction); const ref = sessionObject(interaction.interactionRef);
      const target = sessionObject(ref.turnRef); const sessionRef = sessionObject(target.sessionRef);
      const responding = state.controlsInFlight.some(original => original.method === "interaction/respond"
        && original.params.scope === sessionRef.scope && original.params.sessionId === sessionRef.sessionId
        && original.params.turnId === target.turnId && original.params.interactionId === ref.interactionId);
      return <section key={sessionText(ref.interactionId)} className="rounded-lg border p-5" aria-label={t("session.control.pending")}>
        <h2>{t("session.control.pending")}</h2><p>{sessionText(interaction.state)}</p>
        {state.reviews.find(review => review.interaction === observed) === undefined
          ? <button type="button" disabled={state.busy} onClick={() => void store.review(observed)}>{t("session.control.reviewOriginal")}</button>
          : state.reviews.filter(review => review.interaction === observed).map(review => <PreparedOperationReview
            key={`${sessionText(interaction.preparedCallViewRef)}:${sessionText(interaction.revision)}`}
            review={review} busy={controlCapacityReached || responding} onApprove={() => void store.approve(review)} />)}
        <button type="button" disabled={controlCapacityReached || responding || interaction.state !== "PENDING"} onClick={() => void store.reject(observed)}>{t("session.control.reject")}</button>
      </section>;
    })}
    <section className="flex flex-col gap-3" aria-label={t("session.control.commands")}>
      <h2 className="text-lg font-medium">{t("session.control.history")}</h2>
      {state.commands.map(card => <article key={card.original.params.commandKey} className="rounded-lg border p-4">
        <p>{card.original.method} · {card.accepted?.disposition ?? card.result?.disposition ?? t("session.control.retained")}</p>
        {card.accepted !== undefined && <p>{t(card.original.method === "turn/pause" || card.original.method === "turn/resume"
          ? "session.pause.accepted" : "session.control.accepted")}</p>}
        {(card.accepted?.projectionFailure || card.result?.projectionFailure) && <p>{t("session.control.projectionFailure")}</p>}
        <CommandObservation card={card} />
        {card.accepted === undefined && <p>{t("session.control.retainedSubmission")}</p>}
        {card.retired && <p>{t("session.control.retired")}</p>}
        {card.accepted !== undefined && <button type="button" disabled={state.busy} onClick={() => void store.openCommand(card.original)}>{t("session.control.open")}</button>}
        <div className="flex gap-4">
          <button type="button" disabled={state.busy} onClick={() => void store.lookup(card.original)}>{t("session.control.lookup")}</button>
          <button type="button" disabled={card.original.method === "turn/cancel" || card.original.method === "interaction/respond"
            || card.original.method === "turn/pause" || card.original.method === "turn/resume"
            ? controlCapacityReached || state.controlsInFlight.some(original => original.params.commandKey === card.original.params.commandKey)
            : state.busy} onClick={() => void store.retry(card.original)}>{t("session.control.retry")}</button>
        </div>
      </article>)}
    </section>
    <details className="rounded-lg border p-5"><summary>{t("session.control.openReference")}</summary>
      <form className="mt-4 flex flex-col gap-3" onSubmit={event => { event.preventDefault(); void store.openReference(referenceInput); }}>
        <label htmlFor="task-reference">{t("session.control.pasteReference")}</label>
        <textarea id="task-reference" rows={5} value={referenceInput} onChange={event => setReferenceInput(event.target.value)} />
        <button type="submit" disabled={state.busy || referenceInput.length === 0}>{t("session.control.importReference")}</button>
      </form>
      <p>{t("session.control.manualReference")}</p>
      <form className="mt-4 flex flex-col gap-3" onSubmit={event => { event.preventDefault(); void store.select({ scope, sessionId: session,
        ...(turn.length === 0 ? {} : { turnId: turn }) }); }}>
        <label>{t("session.control.scope")}<input value={scope} onChange={event => setScope(event.target.value)} required /></label>
        <label>{t("session.control.session")}<input value={session} onChange={event => setSession(event.target.value)} required /></label>
        <label>{t("session.control.optionalTurn")}<input value={turn} onChange={event => setTurn(event.target.value)} /></label>
        <button type="submit" disabled={state.busy}>{t("session.control.open")}</button>
      </form>
    </details>
  </main>;
}

type DeliveryIdentity = Pick<SessionDeliveryCommitResult, "scope" | "sessionId" | "reviewRef" | "operationId">;
function sameDelivery(a: DeliveryIdentity, b: DeliveryIdentity | undefined): boolean {
  return b !== undefined && a.scope === b.scope && a.sessionId === b.sessionId && a.reviewRef === b.reviewRef && a.operationId === b.operationId;
}

function SessionDeliveryStatus({ result, previewOperationId }: {
  readonly result: SessionDeliveryCommitResult | SessionDeliveryPreviewResult;
  readonly previewOperationId?: string;
}) {
  const { t } = useSessionI18n();
  const { targetHandoff, targetVerification } = result;
  return <div role="status">
    {previewOperationId && <p>{t("session.delivery.previewOriginal", { operationId: previewOperationId })}</p>}
    <p>{t("session.delivery.outcome", { outcome: result.outcome, target: targetHandoff.status, verification: targetVerification.status })}</p>
    <p>{t(result.deliveryComplete ? "session.delivery.complete" : "session.delivery.unconfirmed")}</p>
    {result.explanation && <p>{t("session.delivery.sourceDetail", { code: result.reasonCode, detail: result.explanation })}</p>}
    {targetHandoff.explanation && <p>{t("session.delivery.handoffDetail", { code: targetHandoff.reasonCode, detail: targetHandoff.explanation })}</p>}
    {targetVerification.explanation && <p>{t("session.delivery.verificationDetail", { code: targetVerification.reasonCode, detail: targetVerification.explanation })}</p>}
  </div>;
}

/** Lookup cuts come from the authority; failed reads are timed only by this browser. */
function CommandObservation({ card }: { readonly card: SessionCommandCard }) {
  const { t } = useSessionI18n();
  const cut = card.lookup?.readCut;
  const serverObservedAt = cut === undefined ? undefined : sessionObject(cut).observedAt;
  return <>
    {card.diagnostic && <p role="status">
      {card.diagnosticObservation?.source === "BROWSER_LOOKUP" && <>
        {t("session.control.lookupBrowserDiagnostic")}{" "}
        <time dateTime={card.diagnosticObservation.observedAt}>{card.diagnosticObservation.observedAt}</time>{" · "}
      </>}
      {card.diagnostic}
    </p>}
    {card.lookup !== undefined && <p>{t("session.control.lookupStatus", { status: sessionText(card.lookup.status) })}
      {typeof serverObservedAt === "string" && <>{" · "}{t("session.control.lookupServerObservedAt")}{" "}
        <time dateTime={serverObservedAt}>{serverObservedAt}</time></>}
    </p>}
  </>;
}

function referenceUrl(reference: string): string {
  return `data:application/json;charset=utf-8,${encodeURIComponent(reference)}`;
}
