import { Search } from "lucide-react";
import { useEffect, useMemo, useRef, useState, type KeyboardEvent } from "react";
import { Dialog } from "@/foundation/ui/dialog";
import { cx } from "@/foundation/ui/cx";
import { type CommandDefinition, type CommandId, CommandRegistry } from "./command-registry";

export interface CommandPaletteCopy {
  readonly title: string;
  readonly description: string;
  readonly close: string;
  readonly search: string;
  readonly empty: string;
  readonly unavailable: string;
  readonly escape: string;
}

export function CommandPalette({
  registry,
  open,
  onOpenChange,
  copy,
}: {
  readonly registry: CommandRegistry;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly copy: CommandPaletteCopy;
}) {
  const input = useRef<HTMLInputElement>(null);
  const [query, setQuery] = useState("");
  const [activeId, setActiveId] = useState<CommandId>();
  const commands = useMemo(() => {
    const normalized = normalizeQuery(query);
    return registry.list().filter((command) => command.id !== "app.commandPalette"
      && (normalized.length === 0
        || normalizeQuery(command.label).includes(normalized)
        || normalizeQuery(command.id).includes(normalized)));
  }, [query, registry, open]);
  const active = commands.find((command) => command.id === activeId && command.enabled())
    ?? commands.find((command) => command.enabled());

  useEffect(() => {
    if (open) return;
    setQuery("");
    setActiveId(undefined);
  }, [open]);

  const execute = (command: CommandDefinition | undefined) => {
    if (command === undefined || !command.enabled()) return;
    onOpenChange(false);
    queueMicrotask(() => void registry.execute(command.id));
  };
  const move = (direction: -1 | 1) => {
    const enabled = commands.filter((command) => command.enabled());
    if (enabled.length === 0) return;
    const index = active === undefined ? -1 : enabled.findIndex((command) => command.id === active.id);
    const next = direction === 1
      ? (index + 1 + enabled.length) % enabled.length
      : (index - 1 + enabled.length) % enabled.length;
    setActiveId(enabled[next]?.id);
    requestAnimationFrame(() => document.getElementById(commandOptionId(enabled[next]?.id))
      ?.scrollIntoView({ block: "nearest" }));
  };
  const onKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      move(event.key === "ArrowDown" ? 1 : -1);
      return;
    }
    if (event.key === "Enter") {
      event.preventDefault();
      execute(active);
    }
  };

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      title={copy.title}
      description={copy.description}
      closeLabel={copy.close}
      initialFocus={input}
      icon={<Search className="size-4" aria-hidden="true" />}
    >
      <div className="border-b p-3">
        <label className="flex h-10 items-center gap-2 rounded-lg border bg-[var(--background)] px-3 focus-within:ring-2 focus-within:ring-[var(--ring)]">
          <Search className="size-4 shrink-0 text-[var(--muted-foreground)]" aria-hidden="true" />
          <input
            ref={input}
            value={query}
            onChange={(event) => {
              setQuery(event.target.value);
              setActiveId(undefined);
            }}
            onKeyDown={onKeyDown}
            role="combobox"
            aria-label={copy.search}
            aria-expanded="true"
            aria-controls="compileflow-command-results"
            aria-activedescendant={active === undefined ? undefined : commandOptionId(active.id)}
            aria-autocomplete="list"
            placeholder={copy.search}
            autoComplete="off"
            spellCheck={false}
            className="min-w-0 flex-1 border-0 bg-transparent text-sm outline-none placeholder:text-[var(--muted-foreground)]"
          />
          <kbd className="rounded border bg-[var(--secondary)] px-1.5 py-0.5 text-[0.62rem] text-[var(--muted-foreground)]">{copy.escape}</kbd>
        </label>
      </div>
      <div
        id="compileflow-command-results"
        role="listbox"
        aria-label={copy.title}
        className="max-h-[min(24rem,55dvh)] overflow-y-auto p-2"
      >
        {commands.length === 0 ? (
          <p className="m-0 px-3 py-8 text-center text-sm text-[var(--muted-foreground)]">{copy.empty}</p>
        ) : commands.map((command) => {
          const enabled = command.enabled();
          const selected = active?.id === command.id;
          return (
            <button
              key={command.id}
              id={commandOptionId(command.id)}
              type="button"
              role="option"
              aria-label={command.label}
              aria-selected={selected}
              aria-disabled={!enabled}
              disabled={!enabled}
              onMouseMove={() => {
                if (enabled) setActiveId(command.id);
              }}
              onClick={() => execute(command)}
              className={cx(
                "flex w-full items-center gap-3 rounded-lg px-3 py-2.5 text-left outline-none",
                selected && enabled ? "bg-[var(--accent)]" : "hover:bg-[var(--accent)]/55",
                !enabled && "opacity-45",
                "focus-visible:ring-2 focus-visible:ring-[var(--ring)]",
              )}
            >
              <span className="min-w-0 flex-1">
                <span className="block truncate text-sm font-medium">{command.label}</span>
                {!enabled && (
                  <span className="mt-0.5 block text-[0.68rem] text-[var(--muted-foreground)]">{copy.unavailable}</span>
                )}
              </span>
              {command.shortcut !== undefined && (
                <kbd className="shrink-0 rounded border bg-[var(--secondary)] px-1.5 py-0.5 text-[0.62rem] text-[var(--muted-foreground)]">
                  {displayShortcut(command.shortcut)}
                </kbd>
              )}
            </button>
          );
        })}
      </div>
    </Dialog>
  );
}

function normalizeQuery(value: string): string {
  return value.trim().toLocaleLowerCase().replace(/\s+/gu, " ");
}

function commandOptionId(id: CommandId | undefined): string {
  return `compileflow-command-${id?.replaceAll(".", "-") ?? "none"}`;
}

export function displayShortcut(shortcut: string): string {
  return shortcut.replace("Mod", navigator.platform.toLocaleLowerCase().includes("mac") ? "⌘" : "Ctrl");
}
