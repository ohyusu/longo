import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { StrictMode, useRef, useState } from "react";
import { afterEach, expect, test, vi } from "vitest";
import { Dialog } from "@/foundation/ui/dialog";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { productMessagesZh } from "@/product/i18n/product-messages-zh";
import { createDeferredDialog } from "@/product/loading/deferred-dialog";
import { SettingsDialogFallback } from "@/product/shell/workbench-fallbacks";

afterEach(cleanup);

// The actual deferred-dialog owner and loading surface stay real. Only the
// module promise and loaded business body are controlled; no browser chunk
// fetching, Settings business mutation, or provider is exercised here.
function fixture() {
  const mounted = vi.fn();
  const saved = vi.fn();
  interface Props { readonly open: boolean; readonly onOpenChange: (open: boolean) => void }
  function LoadedSettings({ open, onOpenChange }: Props) {
    mounted();
    const initialFocus = useRef<HTMLInputElement>(null);
    return <Dialog open={open} onOpenChange={onOpenChange} title="Loaded settings"
      description="Ready settings" closeLabel={productMessagesZh["common.close"]} initialFocus={initialFocus}>
      <input ref={initialFocus} aria-label="Loaded setting" defaultValue="Ready value" />
      <button type="button" onClick={saved}>Apply setting</button>
    </Dialog>;
  }
  let complete!: (component: typeof LoadedSettings) => void;
  const promise = new Promise<typeof LoadedSettings>((resolve) => { complete = resolve; });
  const load = vi.fn(() => promise);
  const DeferredSettings = createDeferredDialog(load, (props) => (
    <SettingsDialogFallback onClose={() => props.onOpenChange(false)} />
  ));
  function Host() {
    const [open, setOpen] = useState(false);
    return <ProductI18nProvider locale="zh-CN">
      <input aria-label="Current task draft" defaultValue="Keep this draft" />
      <button type="button" onClick={() => setOpen(true)}>Open settings</button>
      {open && <DeferredSettings open onOpenChange={setOpen} />}
    </ProductI18nProvider>;
  }
  return { Host, load, mounted, saved, complete: () => complete(LoadedSettings) };
}

test("a pointer user can dismiss pending Settings without mounting a late module or losing the task draft", async () => {
  const current = fixture();
  const user = userEvent.setup();
  render(<current.Host />);
  const draft = screen.getByRole("textbox", { name: "Current task draft" });
  await user.click(screen.getByRole("button", { name: "Open settings" }));
  const loading = await screen.findByRole("dialog", { name: productMessagesZh["settings.title"] });
  await waitFor(() => expect(current.load).toHaveBeenCalledOnce());
  await user.click(within(loading).getByRole("button", { name: productMessagesZh["common.close"] }));
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  await act(async () => current.complete());
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(current.mounted).not.toHaveBeenCalled();
  expect(current.saved).not.toHaveBeenCalled();
  expect(screen.getByRole("textbox", { name: "Current task draft" })).toBe(draft);
  expect((draft as HTMLInputElement).value).toBe("Keep this draft");
});

test("pending Settings keeps Tab and Shift+Tab on a keyboard-operable close control", async () => {
  const current = fixture();
  const user = userEvent.setup();
  render(<current.Host />);
  const trigger = screen.getByRole("button", { name: "Open settings" });
  await user.click(trigger);
  const loading = await screen.findByRole("dialog", { name: productMessagesZh["settings.title"] });
  const close = within(loading).getByRole("button", { name: productMessagesZh["common.close"] });
  await user.tab();
  await waitFor(() => expect(document.activeElement).toBe(close));
  await user.tab({ shift: true });
  await waitFor(() => expect(document.activeElement).toBe(close));
  // user-event 14.6.4 assigns pointerType="undefined" to its Enter click.
  // Dispatch the keyboard click explicitly here; the real Enter default action
  // and focus return are covered by the independent Chromium loading test.
  fireEvent.keyDown(close, { key: "Enter", code: "Enter" });
  fireEvent.click(close, { detail: 0 });
  fireEvent.keyUp(close, { key: "Enter", code: "Enter" });
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  await waitFor(() => expect(document.activeElement).toBe(trigger));
  expect(current.saved).not.toHaveBeenCalled();
});

test("Escape restores the invoking control after the Strict Mode setup-cleanup-setup cycle", async () => {
  const current = fixture();
  const user = userEvent.setup();
  render(<StrictMode><current.Host /></StrictMode>);
  const trigger = screen.getByRole("button", { name: "Open settings" });
  await user.click(trigger);
  await screen.findByRole("dialog", { name: productMessagesZh["settings.title"] });
  await user.keyboard("{Escape}");
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  await waitFor(() => expect(document.activeElement).toBe(trigger));
  expect(current.mounted).not.toHaveBeenCalled();
  expect(current.saved).not.toHaveBeenCalled();
});

test("resolving the module hands focus to the loaded dialog without restoring the trigger or replaying an action", async () => {
  const current = fixture();
  const user = userEvent.setup();
  render(<StrictMode><current.Host /></StrictMode>);
  const trigger = screen.getByRole("button", { name: "Open settings" });
  await user.click(trigger);
  await screen.findByRole("dialog", { name: productMessagesZh["settings.title"] });
  await act(async () => current.complete());
  const loaded = await screen.findByRole("textbox", { name: "Loaded setting" });
  await waitFor(() => expect(document.activeElement).toBe(loaded));
  expect(screen.getAllByRole("dialog")).toHaveLength(1);
  expect(document.activeElement).not.toBe(trigger);
  expect(current.load).toHaveBeenCalledOnce();
  expect(current.saved).not.toHaveBeenCalled();
  await user.click(screen.getByRole("button", { name: "Apply setting" }));
  expect(current.saved).toHaveBeenCalledOnce();
});
