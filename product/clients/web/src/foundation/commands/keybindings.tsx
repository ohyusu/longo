import { useEffect } from "react";
import { modalCommandSurfaceOpen } from "./command-surface";
import { type CommandId, CommandRegistry } from "./command-registry";

const KEYBINDINGS: ReadonlyArray<{
  readonly id: CommandId;
  readonly key: string;
  readonly code?: string;
  readonly mod?: boolean;
  readonly shift?: boolean;
}> = [
  { id: "app.commandPalette", key: "k", mod: true },
  { id: "composer.focus", key: "l", mod: true },
  { id: "session.new", key: "n", mod: true },
  { id: "session.next", key: "]", mod: true },
  { id: "session.previous", key: "[", mod: true },
  { id: "run.cancel", key: "Escape" },
  { id: "review.open", key: "r", mod: true, shift: true },
  { id: "terminal.toggle", key: "`", code: "Backquote", mod: true },
  { id: "review.previousFile", key: "[", code: "BracketLeft", mod: true, shift: true },
  { id: "review.nextFile", key: "]", code: "BracketRight", mod: true, shift: true },
];

export function useCommandKeybindings(registry: CommandRegistry): void {
  useEffect(() => {
    const listener = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.isComposing || event.keyCode === 229 || event.altKey) return;
      const target = event.target;
      const editing = target instanceof HTMLElement
        && (target.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/u.test(target.tagName));
      const modal = modalCommandSurfaceOpen();
      for (const binding of KEYBINDINGS) {
        const keyMatches = binding.code === undefined
          ? event.key.toLocaleLowerCase("en-US") === binding.key.toLocaleLowerCase("en-US")
          : event.code === binding.code;
        if (!keyMatches) continue;
        if ((binding.mod ?? false) !== (event.metaKey || event.ctrlKey)) continue;
        if ((binding.shift ?? false) !== event.shiftKey) continue;
        // A modal owns its keyboard surface. Let Base UI close or operate it;
        // never switch the hidden task or cancel a Java Run underneath.
        if (modal) continue;
        // Explicit desktop chords must keep working while Composer owns focus;
        // that is the normal state of an Agent workbench. Only unmodified
        // global keys yield to text editing. Otherwise task navigation appears
        // registered but is unavailable exactly when users need it most.
        if (editing && !(binding.mod ?? false) && binding.id !== "run.cancel") continue;
        if (!registry.isEnabled(binding.id)) return;
        event.preventDefault();
        void registry.execute(binding.id);
        return;
      }
    };
    window.addEventListener("keydown", listener);
    return () => window.removeEventListener("keydown", listener);
  }, [registry]);
}
