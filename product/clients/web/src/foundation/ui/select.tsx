import { ChevronDown } from "lucide-react";
import { useEffect, useState } from "react";
import { selectTriggerClass, type SelectMenuProps } from "./select-presentation";

export type { SelectOption } from "./select-presentation";

let modulePromise: Promise<typeof import("./select-menu")> | undefined;
const loadMenu = () => modulePromise ??= import("./select-menu").catch((cause: unknown) => {
  modulePromise = undefined;
  throw cause;
});

/** Visible selection is immediate; only interaction loads the positioning engine. */
export function SelectMenu<Value extends string>(props: SelectMenuProps<Value> & { readonly loadErrorLabel: string }) {
  const [Menu, setMenu] = useState<typeof import("./select-menu").SelectMenu>();
  const [open, setOpen] = useState(false);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    if (!open || Menu !== undefined) return;
    let current = true;
    void loadMenu().then((module) => {
      if (current) setMenu(() => module.SelectMenu);
    }, () => {
      if (!current) return;
      setFailed(true);
      setOpen(false);
    });
    return () => { current = false; };
  }, [open, Menu]);
  const activate = () => {
    if (props.disabled) return;
    setFailed(false);
    setOpen(true);
  };
  if (Menu !== undefined) return <Menu {...props} open={open} onOpenChange={setOpen} />;
  return (
    <button
      type="button"
      role="combobox"
      aria-haspopup="listbox"
      aria-expanded={false}
      aria-label={props.ariaLabel}
      aria-busy={open || undefined}
      title={failed ? props.loadErrorLabel : props.title}
      disabled={props.disabled}
      className={selectTriggerClass(props.tone)}
      data-composer-model={props.composerModel || undefined}
      onPointerEnter={() => { if (!props.disabled) void loadMenu().catch(() => undefined); }}
      onFocus={() => { if (!props.disabled) void loadMenu().catch(() => undefined); }}
      onBlur={() => setOpen(false)}
      onClick={activate}
      onKeyDown={(event) => {
        if (event.key === "ArrowDown" || event.key === "ArrowUp") {
          event.preventDefault();
          activate();
        } else if (event.key === "Escape") {
          setOpen(false);
        }
      }}
    >
      {props.leadingIcon}
      <span>{props.options.find((option) => option.value === props.value)?.label}</span>
      {failed ? <span role="alert">{props.loadErrorLabel}</span> : null}
      <ChevronDown aria-hidden="true" className="size-3" />
    </button>
  );
}
