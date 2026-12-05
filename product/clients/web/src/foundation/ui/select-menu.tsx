import { Select as BaseSelect } from "@base-ui/react/select";
import { Check, ChevronDown } from "lucide-react";
import { Fragment, type ReactNode } from "react";
import { selectTriggerClass, type SelectMenuProps, type SelectOption } from "./select-presentation";

export function SelectMenu<Value extends string>({
  value,
  options,
  ariaLabel,
  title,
  leadingIcon,
  composerModel = false,
  tone = "default",
  disabled = false,
  onValueChange,
  open,
  onOpenChange,
}: SelectMenuProps<Value> & {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  return (
    <BaseSelect.Root
      value={value}
      disabled={disabled}
      open={open}
      onOpenChange={onOpenChange}
      onValueChange={(next) => next !== null && onValueChange(next)}
    >
      <BaseSelect.Trigger
        className={selectTriggerClass(tone)}
        aria-label={ariaLabel}
        title={title}
        data-composer-model={composerModel || undefined}
      >
        {leadingIcon}
        <BaseSelect.Value>
          {(selected: Value | null) => options.find((option) => option.value === selected)?.label}
        </BaseSelect.Value>
        <BaseSelect.Icon>
          <ChevronDown aria-hidden="true" className="size-3" />
        </BaseSelect.Icon>
      </BaseSelect.Trigger>
      <BaseSelect.Portal>
        <BaseSelect.Positioner side="top" align="start" sideOffset={6} className="z-50 outline-none">
          <BaseSelect.Popup className="w-64 origin-[var(--transform-origin)] rounded-[var(--radius-lg)] border border-[var(--border)]/70 bg-[var(--popover)] p-1 text-[var(--popover-foreground)] shadow-[var(--shadow-3)] outline-none">
            {options.map((option, index) => (
              <Fragment key={option.value}>
                {option.group !== undefined && option.group !== options[index - 1]?.group ? (
                  <div className="px-3 pb-1 pt-2 text-[0.65rem] font-semibold uppercase tracking-wide text-[var(--muted-foreground)]">
                    {option.group}
                  </div>
                ) : null}
                <SelectMenuItem option={option} />
              </Fragment>
            ))}
          </BaseSelect.Popup>
        </BaseSelect.Positioner>
      </BaseSelect.Portal>
    </BaseSelect.Root>
  );
}

function SelectMenuItem<Value extends string>({
  option,
}: {
  readonly option: SelectOption<Value>;
}) {
  return (
    <BaseSelect.Item
      value={option.value}
      className="grid cursor-default grid-cols-[1rem_1fr] gap-x-2 rounded-[var(--radius-sm)] px-2 py-2 outline-none transition-colors data-[highlighted]:bg-[var(--accent)]"
    >
      <span className="mt-0.5 block size-4" aria-hidden="true">
        <BaseSelect.ItemIndicator className="text-[var(--brand)]">
          <Check className="size-3.5" />
        </BaseSelect.ItemIndicator>
      </span>
      <div className="min-w-0">
        <BaseSelect.ItemText className="block text-[0.8125rem] font-medium">
          {option.label as ReactNode}
        </BaseSelect.ItemText>
        {option.description !== undefined && (
          <p className="mb-0 mt-0.5 text-xs leading-4 text-[var(--muted-foreground)]">
            {option.description}
          </p>
        )}
        {option.metadata !== undefined && (
          <p className="mb-0 mt-0.5 text-xs leading-4 text-[var(--muted-foreground)] [font-variant-numeric:tabular-nums]">
            {option.metadata}
          </p>
        )}
      </div>
    </BaseSelect.Item>
  );
}
