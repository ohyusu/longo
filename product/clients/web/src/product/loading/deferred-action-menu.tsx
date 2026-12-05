import type { ComponentProps, ComponentType, ReactNode } from "react";
import { Button } from "@/foundation/ui/button";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { useProductI18n } from "@/product/i18n/product-i18n";

type ActionMenuProps = ComponentProps<typeof import("@/foundation/ui/action-menu").ActionMenu>;

export function createDeferredActionMenu(
  load: () => Promise<ComponentType<ActionMenuProps>>,
): ComponentType<ActionMenuProps> {
  return createDeferredComponent(load, {
    pending: (props) => props.options.length === 0 ? null : <ActionMenuLoadFallback
      label={props.label} ariaLabel={props.ariaLabel} icon={props.icon} disabled />,
    failed: (props, onRetry) => props.options.length === 0 ? null : <ActionMenuLoadFallback
      label={props.label} ariaLabel={props.ariaLabel} icon={props.icon}
      disabled={props.disabled ?? false} onRetry={onRetry} />,
  });
}

export const DeferredActionMenu = createDeferredActionMenu(
  () => import("@/foundation/ui/action-menu").then((module) => module.ActionMenu),
);

function ActionMenuLoadFallback({
  label, ariaLabel, icon, disabled, onRetry,
}: {
  readonly label: string;
  readonly ariaLabel: string;
  readonly icon: ReactNode;
  readonly disabled: boolean;
  readonly onRetry?: () => void;
}) {
  const i18n = useProductI18n();
  return <Button
    variant="ghost"
    size={icon === undefined ? "sm" : "icon"}
    disabled={disabled || onRetry === undefined}
    aria-hidden={onRetry === undefined}
    aria-label={onRetry === undefined ? ariaLabel
      : i18n.t("deferredFeature.retryLabel", { feature: ariaLabel })}
    title={onRetry === undefined ? ariaLabel
      : i18n.t("deferredFeature.loadFailed", { feature: ariaLabel })}
    onClick={onRetry}
  >
    {icon ?? label}
  </Button>;
}
