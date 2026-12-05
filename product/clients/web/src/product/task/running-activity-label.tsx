import { useEffect, useState } from "react";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function RunningActivityLabel({ label, detail, startedAt, lastProgressAt, slowLabel, retryDelayMillis }: {
  readonly label: string;
  readonly detail?: string;
  readonly startedAt: string;
  readonly lastProgressAt?: string;
  readonly slowLabel: string;
  readonly retryDelayMillis?: number;
}) {
  const i18n = useProductI18n();
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    // A new model turn can start after the last clock tick. Timestamp validity,
    // not its order against that stale tick, owns the timer lifecycle. Keep
    // ticking through small Host/browser clock differences after reattachment.
    if (!Number.isFinite(Date.parse(startedAt))) return;
    setNow(Date.now());
    const timer = window.setInterval(() => setNow(Date.now()), 1_000);
    return () => window.clearInterval(timer);
  }, [startedAt]);
  const duration = elapsedDuration(i18n, startedAt, now);
  const lastProgress = lastProgressAt === undefined ? Number.NaN : Date.parse(lastProgressAt);
  const waiting = retryDelayMillis !== undefined && Number.isFinite(lastProgress);
  const remaining = waiting ? Math.max(0, Math.ceil((lastProgress + retryDelayMillis - now) / 1_000)) : 0;
  const visiblySlow = Number.isFinite(lastProgress) && now - lastProgress >= (retryDelayMillis ?? 0) + 60_000;
  return (
    <span className={`min-w-0 flex-1 font-medium ${waiting ? "break-words" : "truncate"}`} data-model-response-slow={visiblySlow || undefined}>
      {visiblySlow ? slowLabel : label}
      {!visiblySlow && detail !== undefined && detail.length > 0
        ? <span className="text-[var(--muted-foreground)]"> · {detail}</span>
        : null}
      {waiting && !visiblySlow ? <>
        <span aria-hidden="true" className="tabular-nums text-[var(--muted-foreground)]" data-retry-countdown>
          {" · "}{i18n.t(remaining > 0 ? "context.running.retryCountdown" : "context.running.retryDue", { seconds: remaining })}
        </span>
        <span className="sr-only"> · {i18n.t("context.running.retryPlanned", { seconds: Math.ceil(retryDelayMillis / 1_000) })}</span>
      </> : null}
      {duration.length > 0 && (!waiting || visiblySlow)
        ? <span aria-hidden="true" className="tabular-nums text-[var(--muted-foreground)]"> · {duration}</span>
        : null}
    </span>
  );
}

export function formatDurationMillis(i18n: ReturnType<typeof useProductI18n>, durationMs: number): string {
  if (!Number.isFinite(durationMs) || durationMs < 0) return "";
  if (durationMs < 60_000) {
    return i18n.t("context.running.duration.secondsDecimal", { count: (durationMs / 1_000).toFixed(1) });
  }
  return formatDurationSeconds(i18n, Math.floor(durationMs / 1_000));
}

function elapsedDuration(i18n: ReturnType<typeof useProductI18n>, startedAt: string, now: number): string {
  const started = Date.parse(startedAt);
  if (!Number.isFinite(started) || started > now) return "";
  const totalSeconds = Math.max(0, Math.floor((now - started) / 1_000));
  return formatDurationSeconds(i18n, totalSeconds);
}

function formatDurationSeconds(i18n: ReturnType<typeof useProductI18n>, totalSeconds: number): string {
  const hours = Math.floor(totalSeconds / 3_600);
  const minutes = Math.floor((totalSeconds % 3_600) / 60);
  const seconds = totalSeconds % 60;
  if (hours > 0) return minutes > 0
    ? i18n.t("context.running.duration.hoursMinutes", { hours, minutes })
    : i18n.t("context.running.duration.hours", { count: hours });
  if (minutes > 0) return seconds > 0
    ? i18n.t("context.running.duration.minutesSeconds", { minutes, seconds })
    : i18n.t("context.running.duration.minutes", { count: minutes });
  return i18n.t("context.running.duration.seconds", { count: seconds });
}
