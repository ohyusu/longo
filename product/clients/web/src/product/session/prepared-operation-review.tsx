import { useState } from "react";
import { useSessionI18n } from "@/product/i18n/session-authority-i18n";
import { sessionObject, sessionText, type SessionDocument } from "@ohyusu/longo-app-client/client";
import type { SessionOperationReview } from "./session-control-store";

/** Render only fields in the original public view. Private content identities are never fetched or executed. */
export function PreparedOperationReview({ review, busy, onApprove }: {
  readonly review: SessionOperationReview; readonly busy: boolean; readonly onApprove: () => void;
}) {
  const { t } = useSessionI18n();
  const [confirmed, setConfirmed] = useState(false);
  const view = review.view;
  const interaction = sessionObject(review.interaction.interaction);
  const expired = Date.parse(sessionText(view.approvalDeadline)) <= Date.now();
  return <div className="my-4 flex flex-col gap-3 border-l-2 pl-4">
    <h3 className="font-semibold">{view.kind === "WORKSPACE_MUTATION" ? t("session.operation.files")
      : view.kind === "WORKSPACE_COMMAND" ? t("session.operation.command")
        : view.kind === "BUSINESS_QUERYABLE_WRITE" ? t("session.business.heading") : t("session.operation.heading")}</h3>
    <p>{t("session.operation.tool")} <code>{sessionText(view.toolBindingId)}</code></p>
    {view.kind === "WORKSPACE_MUTATION" && Array.isArray(view.changes) && <table>
      <thead><tr><th>{t("session.operation.file")}</th><th>{t("session.operation.before")}</th><th>{t("session.operation.after")}</th></tr></thead>
      <tbody>{view.changes.map((value, index) => {
        const change = sessionObject(value);
        return <tr key={index}><td><code>{sessionText(change.path)}</code></td>
          <td><FileIdentity value={sessionObject(change.before)} /></td><td><FileIdentity value={sessionObject(change.after)} /></td></tr>;
      })}</tbody>
    </table>}
    {view.kind === "WORKSPACE_MUTATION" && Array.isArray(view.createdDirectories) && view.createdDirectories.length > 0
      && <p>{t("session.operation.directories", { paths: view.createdDirectories.map(sessionText).join(", ") })}</p>}
    {view.kind === "WORKSPACE_COMMAND" && <CommandSummary command={sessionObject(view.command)} />}
    {view.kind === "PG_REFUND_EXACT" && <dl>
      <dt>{t("session.operation.resource")}</dt><dd><pre>{JSON.stringify(view.resource, null, 2)}</pre></dd>
      <dt>{t("session.operation.parameters")}</dt><dd><pre>{JSON.stringify(view.finalParameters, null, 2)}</pre></dd>
      <dt>{t("session.operation.operation")}</dt><dd><pre>{JSON.stringify(view.operation, null, 2)}</pre></dd>
    </dl>}
    {view.kind === "BUSINESS_QUERYABLE_WRITE" && <BusinessSummary view={view} />}
    <p>{t("session.operation.deadline")} <time>{sessionText(view.approvalDeadline)}</time></p>
    <details><summary>{t("session.operation.identity")}</summary>
      <p>{t("session.operation.prepared")} <code className="break-all">{sessionText(view.preparedCallRef)}</code></p>
      <p>{t("session.operation.disclosure")} <code className="break-all">{sessionText(interaction.preparedCallViewRef)}</code></p>
      <p>{t("session.operation.revision", { revision: sessionText(view.interactionRevision) })}</p>
      {view.kind === "BUSINESS_QUERYABLE_WRITE" && <>
        <p>{t("session.business.release")} <code className="break-all">{sessionText(view.releaseRef)}</code></p>
        <p>{t("session.business.artifact")} <code className="break-all">{sessionText(view.implementationArtifactRef)}</code></p>
        <p>{t("session.business.entrypoint")} <code className="break-all">{sessionText(view.implementationEntrypoint)}</code></p>
        <p>{t("session.business.abi")} <code>{sessionText(view.implementationAbi)}</code></p>
      </>}
      {view.expectedWorkspaceDigest !== undefined && <p>{t("session.operation.workspace")} <code className="break-all">{sessionText(view.expectedWorkspaceDigest)}</code></p>}
    </details>
    <label><input type="checkbox" checked={confirmed} onChange={event => setConfirmed(event.target.checked)} disabled={busy || expired} />
      {t(view.kind === "BUSINESS_QUERYABLE_WRITE" ? "session.business.confirm" : "session.operation.confirm")}</label>
    <button type="button" disabled={busy || !confirmed || expired || interaction.state !== "PENDING"} onClick={onApprove}>
      {t("session.operation.approve")}
    </button>
    {expired && <p>{t("session.operation.expired")}</p>}
  </div>;
}
function BusinessSummary({ view }: { readonly view: SessionDocument }) {
  const { t } = useSessionI18n();
  const target = sessionObject(view.target);
  const labels = {
    authorityId: "session.business.authority", tenantId: "session.business.tenant", applicationId: "session.business.application",
    accountId: "session.business.account", namespace: "session.business.namespace", kind: "session.business.kind", resourceId: "session.business.resource",
  } as const;
  return <div className="flex flex-col gap-3">
    <h4 className="font-medium">{t("session.business.target")}</h4>
    <dl className="grid gap-2 sm:grid-cols-2">
      {Object.entries(labels).map(([key, label]) => <div key={key}><dt>{t(label)}</dt><dd><code className="break-all">{sessionText(target[key])}</code></dd></div>)}
    </dl>
    <dl className="flex flex-col gap-3">
      <div><dt>{t("session.business.scope")}</dt><dd><pre className="whitespace-pre-wrap break-words">{sessionText(view.businessScope)}</pre></dd></div>
      <div><dt>{t("session.business.key")}</dt><dd><pre aria-label={t("session.business.key")} className="whitespace-pre-wrap break-words">{sessionText(view.businessKey)}</pre></dd></div>
      <div><dt>{t("session.business.input")}</dt><dd><pre aria-label={t("session.business.input")} className="max-h-80 overflow-auto whitespace-pre-wrap break-words">{sessionText(view.finalInput)}</pre></dd></div>
      <div><dt>{t("session.business.digest")}</dt><dd><code className="break-all">{sessionText(view.intentDigest)}</code></dd></div>
    </dl>
  </div>;
}
function FileIdentity({ value }: { readonly value: SessionDocument }) {
  const { t } = useSessionI18n();
  if (value.kind === "ABSENT") return <span>{t("session.operation.absent")}</span>;
  const content = sessionObject(value.content);
  return <div><p>{t("session.operation.fileBytes", { bytes: sessionText(content.byteLength) })}</p>
    <code className="break-all">{sessionText(content.digest)}</code>
    <p>{t("session.operation.permissions", { permissions: Array.isArray(value.permissions) && value.permissions.length > 0 ? value.permissions.map(sessionText).join(", ") : "000" })}</p>
  </div>;
}
function CommandSummary({ command }: { readonly command: SessionDocument }) {
  const { t } = useSessionI18n();
  return <div className="flex flex-col gap-2"><p>{t("session.operation.mode", { mode: sessionText(command.mode) })} · {t("session.operation.cwd")} <code>{sessionText(command.cwd)}</code></p>
    <ol>{Array.isArray(command.argv) && command.argv.map((value, index) => <li key={index}><code>{sessionText(value)}</code></li>)}</ol>
    <p>{t("session.operation.timeouts", { requested: sessionText(command.requestedTimeout), effective: sessionText(command.effectiveTimeout) })}</p>
    <p>{t("session.operation.timeoutSource", { source: sessionText(command.timeoutSource) })}</p>
    <details><summary>{t("session.operation.privateInputs")}</summary>{["stdin", "environment", "runner"].map(name => {
      const value = sessionObject(command[name]);
      return <p key={name}>{t("session.operation.inputBytes", { name, bytes: sessionText(value.byteLength) })} · <code className="break-all">{sessionText(value.digest)}</code></p>;
    })}</details>
  </div>;
}
