import { RotateCcw } from "lucide-react";
import { Button } from "@/foundation/ui/button";
import { useProductI18n } from "@/product/i18n/product-i18n";

export function DeferredFeatureFailure({
  label,
  onRetry,
  compact = false,
}: {
  readonly label: string;
  readonly onRetry: () => void;
  readonly compact?: boolean;
}) {
  const i18n = useProductI18n();
  const detail = i18n.t("deferredFeature.loadFailed", { feature: label });
  const retry = (
    <Button variant="ghost" size="sm" onClick={onRetry}
      aria-label={i18n.t("deferredFeature.retryLabel", { feature: label })}
      title={detail}>
      <RotateCcw className="size-3.5 shrink-0" aria-hidden="true" />
      <span>{compact ? label : i18n.t("deferredFeature.retry")}</span>
    </Button>
  );
  if (compact) return retry;
  return <div className="m-auto flex flex-col items-center gap-2 p-4 text-center text-xs" role="status">
    <p className="m-0 text-[var(--muted-foreground)]">{detail}</p>
    {retry}
  </div>;
}
