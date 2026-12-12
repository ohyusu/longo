import { useSettingsI18n } from "@/product/i18n/settings-surface-i18n";
import { Check, CircleAlert, Download, LoaderCircle, RefreshCw } from "lucide-react";
import { Button } from "@/foundation/ui/button";
import { platformReason } from "@/product/i18n/product-i18n";

export type UpdateState =
  | { readonly phase: "idle" }
  | { readonly phase: "checking" }
  | { readonly phase: "current" | "available" | "installing"; readonly version: string }
  | { readonly phase: "error"; readonly reason: string };

export function SettingsUpdateSection({
  appVersion,
  state,
  restartBlocked,
  restartBlockedMessage,
  onCheck,
  onInstall,
}: {
  readonly appVersion?: string;
  readonly state: UpdateState;
  readonly restartBlocked: boolean;
  readonly restartBlockedMessage?: string;
  readonly onCheck: () => Promise<void>;
  readonly onInstall: () => void;
}) {
  const i18n = useSettingsI18n();
  const { t } = i18n;
  return (
    <section aria-labelledby="updates-title">
      <h2 id="updates-title" className="mb-4 flex items-center gap-2 text-sm font-semibold">
        <RefreshCw className="size-3.5 text-[var(--primary)]" /> {t("settings.updates")}
      </h2>
      <p className="mb-3 mt-0 text-xs leading-5 text-[var(--muted-foreground)]">
        {t("settings.updatesDescription")}
      </p>
      <div className="grid gap-3 rounded-xl border bg-[var(--card)] p-4" data-update-settings>
        <div className="flex items-center justify-between gap-3">
          <span className="text-xs text-[var(--muted-foreground)]">{t("settings.currentVersion")}</span>
          <span className="font-mono text-xs font-medium">{appVersion ?? t("settings.versionUnknown")}</span>
        </div>
        <div className="h-px bg-[var(--border)]" aria-hidden="true" />
        <UpdateStatus state={state} />
        {restartBlocked && state.phase === "available" && (
          <p className="m-0 flex items-start gap-2 text-xs leading-5 text-[var(--warning)]" data-update-restart-blocked>
            <CircleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
            {restartBlockedMessage ?? t("settings.updateRestartBlocked")}
          </p>
        )}
        <div className="flex flex-wrap justify-end gap-2">
          <Button
            variant="secondary"
            size="sm"
            disabled={state.phase === "checking" || state.phase === "installing"}
            onClick={() => void onCheck()}
          >
            {state.phase === "checking"
              ? <LoaderCircle className="size-3.5 animate-spin" />
              : <RefreshCw className="size-3.5" />}
            {t(state.phase === "checking" ? "settings.updateChecking" : "settings.updateCheck")}
          </Button>
          {state.phase === "available" && (
            <Button variant="primary" size="sm" disabled={restartBlocked} onClick={onInstall}>
              <Download className="size-3.5" /> {t("settings.updateInstall")}
            </Button>
          )}
        </div>
      </div>
    </section>
  );
}

function UpdateStatus({ state }: { readonly state: UpdateState }) {
  const i18n = useSettingsI18n();
  const { t } = i18n;
  if (state.phase === "idle") {
    return <p className="m-0 text-xs text-[var(--muted-foreground)]" role="status">{t("settings.updateIdle")}</p>;
  }
  if (state.phase === "checking") {
    return <p className="m-0 text-xs text-[var(--muted-foreground)]" role="status">{t("settings.updateChecking")}</p>;
  }
  if (state.phase === "error") {
    return <p className="m-0 text-xs text-[var(--danger)]" role="status">{platformReason(i18n, state.reason)}</p>;
  }
  if (state.phase === "current") {
    return <p className="m-0 flex items-center gap-2 text-xs text-[var(--success)]" role="status"><Check className="size-3.5" />{t("settings.updateCurrent", { version: state.version })}</p>;
  }
  return (
    <p className="m-0 flex items-center gap-2 text-xs text-[var(--foreground)]" role="status">
      {state.phase === "installing"
        ? <LoaderCircle className="size-3.5 animate-spin text-[var(--primary)]" />
        : <Download className="size-3.5 text-[var(--primary)]" />}
      {t(state.phase === "installing" ? "settings.updateInstalling" : "settings.updateAvailable", { version: state.version })}
    </p>
  );
}
