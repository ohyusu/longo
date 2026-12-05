import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useMemo, useState } from "react";
import { describe, expect, test, vi } from "vitest";
import { CommandPalette } from "@/foundation/commands/command-palette";
import { CommandRegistry } from "@/foundation/commands/command-registry";

const copy = {
  title: "Command palette",
  description: "Search current actions.",
  close: "Close",
  search: "Search actions",
  empty: "No matching commands",
  unavailable: "Unavailable now",
  escape: "Esc",
} as const;

describe("CommandPalette", () => {
  test.each([{ isComposing: true }, { keyCode: 229 }])("keeps composition keys out of the command registry (%j)", async (composition) => {
    const executeReview = vi.fn();
    render(<Harness executeReview={executeReview} />);
    const input = screen.getByRole("combobox", { name: "Search actions" });
    fireEvent.change(input, { target: { value: "review" } });
    fireEvent.keyDown(input, { key: "Enter", ...composition });
    await Promise.resolve();
    expect(executeReview).not.toHaveBeenCalled();
    expect(screen.getByRole("dialog", { name: "Command palette" })).toBeTruthy();
    fireEvent.keyDown(input, { key: "Enter" });
    await waitFor(() => expect(executeReview).toHaveBeenCalledOnce());
  });

  test("discovers current commands, filters them, and executes through the registry", async () => {
    const executeReview = vi.fn();
    render(<Harness executeReview={executeReview} />);

    await userEvent.type(screen.getByRole("combobox", { name: "Search actions" }), "review");
    expect(screen.getByRole("option", { name: "Open review" })).toBeTruthy();
    expect(screen.queryByRole("option", { name: /New task/u })).toBeNull();
    await userEvent.keyboard("{Enter}");
    await waitFor(() => expect(executeReview).toHaveBeenCalledTimes(1));
    expect(screen.queryByRole("dialog", { name: "Command palette" })).toBeNull();
  });

  test("shows unavailable commands without allowing them to execute", async () => {
    const executeReview = vi.fn();
    render(<Harness executeReview={executeReview} />);

    await userEvent.type(screen.getByRole("combobox", { name: "Search actions" }), "send");
    const send = screen.getByRole("option", { name: /Send task/u });
    expect(send.getAttribute("aria-disabled")).toBe("true");
    expect(screen.getByText("Unavailable now")).toBeTruthy();
    await userEvent.click(send);
    expect(executeReview).not.toHaveBeenCalled();
  });
});

function Harness({ executeReview }: { readonly executeReview: () => void }) {
  const [open, setOpen] = useState(true);
  const registry = useMemo(() => {
    const value = new CommandRegistry();
    value.register({
      id: "session.new",
      label: "New task",
      enabled: () => true,
      execute: () => {},
    });
    value.register({
      id: "review.open",
      label: "Open review",
      shortcut: "Mod+Shift+R",
      enabled: () => true,
      execute: executeReview,
    });
    value.register({
      id: "composer.send",
      label: "Send task",
      enabled: () => false,
      execute: () => {
        throw new Error("disabled command executed");
      },
    });
    return value;
  }, [executeReview]);
  return (
    <CommandPalette
      registry={registry}
      open={open}
      onOpenChange={setOpen}
      copy={copy}
    />
  );
}
