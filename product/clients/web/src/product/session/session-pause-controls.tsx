import { sessionObject } from "@ohyusu/longo-app-client/client";
import { useSessionI18n } from "@/product/i18n/session-authority-i18n";
import { SESSION_CONTROL_OFFER_LIMIT, type SessionControlState, type SessionControlStore } from "./session-control-store";

const gateMessages = {
  OPEN: "session.pause.open", PAUSE_REQUESTED: "session.pause.requested", PAUSED: "session.pause.paused",
  STOPPING: "session.pause.stopping", TERMINAL: "session.pause.terminal",
} as const;
const sourceMessages = {
  SESSION_AUTHORITY: "session.pause.sourceSession", LOCAL_RUN: "session.pause.sourceLocal", CF_RUN: "session.pause.sourceManaged",
} as const;

/** User controls consume the current original cause. The authority binds the actor and decides whether it may be released. */
export function SessionPauseControls({ store, state }: { readonly store: SessionControlStore; readonly state: SessionControlState }) {
  const { t } = useSessionI18n();
  const target = state.selection;
  if (target === undefined || !("turnId" in target) || state.pauseSupport !== "SUPPORTED") return null;
  const observed = state.pauseState;
  const full = state.controlsInFlight.length >= SESSION_CONTROL_OFFER_LIMIT;
  const pending = state.controlsInFlight.filter(original => (original.method === "turn/pause" || original.method === "turn/resume")
    && original.params.scope === target.scope && original.params.sessionId === target.sessionId && original.params.turnId === target.turnId);
  const terminal = state.turn !== undefined && sessionObject(sessionObject(state.turn.turn).progress).state === "TERMINAL";
  const canResume = !terminal && observed !== undefined && (observed.gate === "PAUSED" || observed.gate === "PAUSE_REQUESTED");
  return <section className="flex flex-col gap-2 rounded-md border p-4" aria-label={t("session.pause.heading")}>
    <h3 className="font-medium">{t("session.pause.heading")}</h3>
    <p role="status">{observed === undefined ? t(state.pauseDiagnostic === undefined ? "session.pause.confirming" : "session.pause.unavailable")
      : t(gateMessages[observed.gate])}</p>
    {observed?.gate === "PAUSE_REQUESTED" && <p>{t("session.pause.settling")}</p>}
    {observed?.systemBlocked && <p>{t("session.pause.systemBlocked")}</p>}
    <div className="flex flex-wrap gap-4">
      <button type="button" disabled={full || terminal || pending.length !== 0 || observed?.gate !== "OPEN"}
        onClick={() => void store.pause()}>{t("session.pause.pause")}</button>
      <button type="button" disabled={state.pauseRefreshing} onClick={() => void store.refreshPauseState()}>{t("session.pause.refresh")}</button>
    </div>
    {observed !== undefined && <>
      {observed.activeCauses.length > 0 && <>
        <p>{t("session.pause.resumeDetail")}</p>
        <ul className="flex flex-col gap-2">
          {observed.activeCauses.map((cause, index) => <li key={cause.pauseCommandRef.commandId} className="flex flex-wrap items-center gap-4">
            <span>{t("session.pause.cause", { number: index + 1 })}</span>
            <button type="button" disabled={full || !canResume || pending.length !== 0}
              onClick={() => void store.resume(cause)}>{t("session.pause.resume")}</button>
          </li>)}
        </ul>
      </>}
      <p className="text-sm">{t("session.pause.source", { source: t(sourceMessages[observed.source.kind]) })}{" · "}
        {t("session.pause.observedAt")} <time dateTime={observed.source.observedAt}>{observed.source.observedAt}</time></p>
      <details><summary>{t("session.pause.details")}</summary>
        <pre className="max-h-48 overflow-auto whitespace-pre-wrap break-words">{JSON.stringify(observed, null, 2)}</pre>
      </details>
    </>}
  </section>;
}
