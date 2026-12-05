import { AlertTriangle, Info, X } from "lucide-react";
import { useSyncExternalStore } from "react";
import { cx } from "@/foundation/ui/cx";
import type { ProductNoticeStore } from "./product-notice-store";
import { projectionCopy, useProductI18n } from "@/product/i18n/product-i18n";
import { DiagnosticCopyAction } from "@/product/errors/diagnostic-copy-action";

export function NotificationCenter({ store }: { readonly store: ProductNoticeStore }) {
  const i18n = useProductI18n();
  const { t } = i18n;
  const notices = useSyncExternalStore(store.subscribe, store.getSnapshot, store.getSnapshot);
  if (notices.length === 0) return null;
  return (
    <aside
      className="pointer-events-none fixed right-3 top-[calc(var(--header-height)+0.75rem)] z-50 grid w-[min(24rem,calc(100vw-1.5rem))] gap-2"
      aria-label={t("notification.label")}
    >
      {notices.map((notice) => (
        <section
          key={notice.id}
          className={cx(
            "pointer-events-auto rounded-xl border bg-[var(--popover)] p-3 shadow-2xl backdrop-blur-xl",
            notice.tone === "warning" && "border-[var(--warning)]/40",
            notice.tone === "danger" && "border-[var(--danger)]/40",
          )}
          role={notice.tone === "danger" ? "alert" : "status"}
        >
          <div className="flex items-start gap-2.5">
            {notice.tone === "neutral"
              ? <Info aria-hidden="true" className="mt-0.5 size-4 shrink-0 text-[var(--primary)]" />
              : <AlertTriangle aria-hidden="true" className="mt-0.5 size-4 shrink-0 text-[var(--warning)]" />}
            <div className="min-w-0 flex-1">
              <p className="m-0 text-sm font-semibold">{projectionCopy(i18n, notice.titleCopy, notice.title)}</p>
              <p className="mb-0 mt-1 text-xs leading-5 text-[var(--muted-foreground)]">
                {projectionCopy(i18n, notice.detailCopy, notice.detail)}
              </p>
              {notice.detailCopy !== undefined && notice.detail.length > 0 ? (
                <DiagnosticCopyAction evidence={notice.detail} className="mt-1" />
              ) : null}
            </div>
            <button
              type="button"
              className="grid size-7 shrink-0 place-items-center rounded-md text-[var(--muted-foreground)] hover:bg-[var(--accent)] hover:text-[var(--foreground)] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
              aria-label={t("notification.close")}
              onClick={() => store.dismiss(notice.id)}
            >
              <X aria-hidden="true" className="size-3.5" />
            </button>
          </div>
        </section>
      ))}
    </aside>
  );
}
