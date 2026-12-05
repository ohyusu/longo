import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { CircleX, LoaderCircle, RefreshCw } from "lucide-react";
import { cx } from "@/foundation/ui/cx";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function ConnectionNotice({ projection }: { readonly projection: ProjectionSnapshot }) {
  const { t } = useProductI18n();
  if (projection.connection.status === "ready") return null;
  const status = projection.connection.status;
  const message = status === "reconnecting"
    ? t("connection.reconnecting")
    : status === "resyncing"
      ? t("connection.resyncing")
      : status === "closed"
        ? t("connection.closed")
        : t("connection.connecting");
  const icon = status === "closed"
    ? <CircleX aria-hidden="true" className="size-3.5" />
    : status === "resyncing"
      ? <RefreshCw aria-hidden="true" className="size-3.5 animate-spin" />
      : <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin" />;
  const tone = status === "closed" ? "danger" : status === "reconnecting" ? "warning" : "progress";
  return (
    <div
      className={cx(
        "shrink-0 border-b px-3 py-2 text-xs text-[var(--foreground)]",
        tone === "danger" && "border-[var(--danger)]/35 bg-[var(--danger)]/[0.07] text-[var(--danger)]",
        tone === "warning" && "border-[var(--warning)]/30 bg-[var(--warning)]/[0.07]",
        tone === "progress" && "border-[var(--primary)]/25 bg-[var(--primary)]/[0.055]",
      )}
      role={status === "closed" ? "alert" : "status"}
      data-connection-status={status}
      data-tone={tone}
    >
      <span className="mx-auto flex w-fit items-center gap-2">{icon}{message}</span>
    </div>
  );
}
