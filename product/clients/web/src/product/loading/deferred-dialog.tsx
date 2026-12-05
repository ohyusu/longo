import type { ComponentType, ReactNode } from "react";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { Button } from "@/foundation/ui/button";
import { Dialog } from "@/foundation/ui/dialog";
import { useProductI18n } from "@/product/i18n/product-i18n";

/** Dialog intent stays in the caller; retry loads code without replaying an action. */
export function createDeferredDialog<Props extends {
  readonly onOpenChange: (open: boolean) => void;
}>(
  load: () => Promise<ComponentType<Props>>,
  pending: (props: Props) => ReactNode = () => null,
): ComponentType<Props> {
  return createDeferredComponent(load, {
    pending,
    failed: (props, retry) => <DeferredDialogFailure
      onRetry={retry} onClose={() => props.onOpenChange(false)} />,
  });
}

function DeferredDialogFailure({
  onRetry, onClose,
}: {
  readonly onRetry: () => void;
  readonly onClose: () => void;
}) {
  const { t } = useProductI18n();
  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}
      title={t("deferredDialog.loadFailed")}
      description={t("deferredDialog.loadFailedDetail")}
      closeLabel={t("common.close")}>
      <div className="flex justify-end p-4">
        <Button variant="primary" onClick={onRetry}>{t("deferredDialog.retry")}</Button>
      </div>
    </Dialog>
  );
}
