import { CommandRegistry } from "@/foundation/commands/command-registry";
import { useCommandKeybindings } from "@/foundation/commands/keybindings";
import { fireEvent, render } from "@testing-library/react";
import { describe, expect, test, vi } from "vitest";

function KeyboardHarness({ registry }: { readonly registry: CommandRegistry }) {
  useCommandKeybindings(registry);
  return <textarea aria-label="Composer" />;
}

describe("global command keybindings", () => {
  test.each([
    { owner: "a handled control", init: {}, handled: true },
    { owner: "IME composition", init: { isComposing: true }, handled: false },
    { owner: "legacy IME composition", init: { keyCode: 229 }, handled: false },
    { owner: "an Alt chord", init: { altKey: true }, handled: false },
  ])("leaves Escape owned by $owner without cancelling active work", ({ init, handled }) => {
    const registry = new CommandRegistry();
    const cancel = vi.fn();
    registry.register({ id: "run.cancel", label: "Cancel", enabled: () => true, execute: cancel });
    const { getByLabelText } = render(<KeyboardHarness registry={registry} />);
    const composer = getByLabelText("Composer");
    const event = new KeyboardEvent("keydown", {
      key: "Escape", bubbles: true, cancelable: true, ...init,
    });
    if (handled) event.preventDefault();
    fireEvent(composer, event);
    expect(cancel).not.toHaveBeenCalled();

    fireEvent.keyDown(composer, { key: "Escape" });
    expect(cancel).toHaveBeenCalledTimes(1);
  });

  test("moves between review files with the explicit modified chords even while Composer owns focus", () => {
    const registry = new CommandRegistry();
    const previous = vi.fn();
    const next = vi.fn();
    registry.register({
      id: "review.previousFile",
      label: "Previous review file",
      enabled: () => true,
      execute: previous,
    });
    registry.register({
      id: "review.nextFile",
      label: "Next review file",
      enabled: () => true,
      execute: next,
    });
    render(<KeyboardHarness registry={registry} />);
    const composer = document.querySelector("textarea");
    if (composer === null) throw new Error("Composer missing");

    composer.focus();
    fireEvent.keyDown(composer, {
      key: "}", code: "BracketRight", metaKey: true, shiftKey: true,
    });
    fireEvent.keyDown(composer, {
      key: "{", code: "BracketLeft", ctrlKey: true, shiftKey: true,
    });

    expect(next).toHaveBeenCalledTimes(1);
    expect(previous).toHaveBeenCalledTimes(1);
  });
});
