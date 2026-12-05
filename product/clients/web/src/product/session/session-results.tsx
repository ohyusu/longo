import { sessionObject, sessionText, type SessionDocument } from "@ohyusu/longo-app-client/client";
import { useSessionI18n } from "@/product/i18n/session-authority-i18n";
import type { SessionOutputView } from "./session-control-store";

/** Authority-approved content is rendered as text. Resource locators are never fetched or embedded. */
export function SessionResults({ turn, outputs }: { readonly turn?: SessionDocument; readonly outputs: readonly SessionOutputView[] }) {
  const { t } = useSessionI18n();
  const value = turn === undefined ? undefined : sessionObject(turn.turn);
  const progress = value === undefined ? undefined : sessionObject(value.progress);
  const termination = progress?.termination === undefined ? undefined : sessionObject(progress.termination);
  const failed = termination !== undefined && termination.reason !== "COMPLETED";
  const verification = value?.verification === undefined ? undefined : sessionObject(value.verification);
  const delivery = value?.delivery === undefined ? undefined : sessionObject(value.delivery);
  return <section className="flex flex-col gap-3 rounded-lg border p-5" aria-label={t("session.results.heading")}>
    <h2 className="text-lg font-medium">{t("session.results.heading")}</h2>
    {failed && <p role="alert">{t("session.results.ended", { reason: sessionText(termination.reason) })}
      {typeof termination.code === "string" ? ` · ${termination.code}` : ""}</p>}
    {progress?.state === "BLOCKED" && <p role="alert">{t("session.results.blocked", { reason: sessionText(progress.reasonCode) })}</p>}
    {verification !== undefined && <p>{t("session.results.verification", { state: sessionText(verification.state) })}</p>}
    {delivery !== undefined && <p>{t("session.results.delivery", { state: sessionText(delivery.state) })}</p>}
    {outputs.length === 0 && <p>{t("session.results.empty")}</p>}
    {outputs.map(output => {
      const id = sessionText(output.reference.outputId);
      const kind = sessionText(output.reference.kind);
      const body = <>
        {output.unavailable !== undefined && <p role="status">{t("session.results.unavailable")} {output.unavailable}</p>}
        {output.content !== undefined && <Content value={output.content} />}
        <details><summary>{t("session.results.reference")}</summary>
          <p className="break-all">{sessionText(output.reference.contentRef)}</p>
          <p>{sessionText(output.reference.mediaType)} · {t("session.results.bytes", { count: sessionText(output.reference.byteLength) })}</p>
        </details>
      </>;
      return kind === "TOOL_RESULT"
        ? <details key={id} className="rounded border p-3"><summary>{t("session.results.tool")}</summary>{body}</details>
        : <article key={id} className="rounded border p-3" aria-label={kind === "ARTIFACT" ? t("session.results.artifact") : t("session.results.answer")}>{body}</article>;
    })}
  </section>;
}
function Content({ value }: { readonly value: SessionDocument }) {
  const { t } = useSessionI18n();
  if (value.schema === "compileflow-agent.output-artifact/v1") return <>
    <h3>{sessionText(value.artifactId)}</h3><p>{sessionText(value.mediaType)} · {t("session.results.bytes", { count: sessionText(value.byteLength) })}</p>
    <p className="break-all">{sessionText(sessionObject(value.locator).uri)}</p>
    <p>{t("session.results.external")}</p>
  </>;
  const parts = value.schema === "compileflow-agent.message-payload/v1" ? value.content : value.parts;
  return <>
    {Array.isArray(parts) && parts.map((part, index) => {
      const item = sessionObject(part);
      if (item.type === "text") return <pre className="overflow-auto whitespace-pre-wrap break-words font-sans" key={index}>{sessionText(item.text)}</pre>;
      if (item.type === "resource") {
        const descriptor = sessionObject(item.descriptor);
        return <p key={index}>{typeof descriptor.name === "string" ? descriptor.name : t("session.results.artifact")} · {sessionText(descriptor.mediaType)}</p>;
      }
      return <p key={index}>{t("session.results.unsupported")}</p>;
    })}
    {typeof value.structuredJson === "string" && <pre className="overflow-auto whitespace-pre-wrap">{value.structuredJson}</pre>}
  </>;
}
