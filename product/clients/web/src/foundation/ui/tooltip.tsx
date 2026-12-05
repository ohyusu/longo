import { Tooltip as BaseTooltip } from "@base-ui/react/tooltip";
import type { ReactElement, ReactNode } from "react";

export function Tooltip({
  label,
  children,
}: {
  readonly label: string;
  readonly children: ReactElement;
}) {
  return (
    <BaseTooltip.Root>
      <BaseTooltip.Trigger render={children} />
      <BaseTooltip.Portal>
        <BaseTooltip.Positioner sideOffset={8}>
          <BaseTooltip.Popup
            role="tooltip"
            style={{ maxWidth: "20rem", whiteSpace: "normal", lineHeight: "1.25rem" }}
            className="z-50 rounded-[var(--radius-sm)] border border-[var(--border)]/70 bg-[var(--popover)] px-2.5 py-1.5 text-[0.75rem] text-[var(--popover-foreground)] shadow-[var(--shadow-2)]"
          >
            {label as ReactNode}
          </BaseTooltip.Popup>
        </BaseTooltip.Positioner>
      </BaseTooltip.Portal>
    </BaseTooltip.Root>
  );
}
