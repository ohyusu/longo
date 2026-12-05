import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { afterEach, expect, test, vi } from "vitest";
import { ActionMenu } from "@/foundation/ui/action-menu";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { productMessagesZh } from "@/product/i18n/product-messages-zh";
import { createDeferredActionMenu } from "@/product/loading/deferred-action-menu";
import { createDeferredDialog } from "@/product/loading/deferred-dialog";
import { SessionDeleteDialog } from "@/product/session/session-delete-dialog";
import { SessionRenameDialog } from "@/product/session/session-rename-dialog";

afterEach(() => cleanup());

// Module loading is controlled; the menu and dialog bodies below are the real components.
test("a failed row menu retries with current task props and selects no option while loading", async () => {
  const pending = deferred<typeof ActionMenu>();
  const load = vi.fn(async () => ActionMenu)
    .mockRejectedValueOnce(new Error("Menu chunk unavailable")).mockReturnValueOnce(pending.promise);
  const DeferredMenu = createDeferredActionMenu(load);
  const selected = vi.fn();
  const deleted = vi.fn();
  const surface = (task: string) => <ProductI18nProvider locale="zh-CN">
    <DeferredMenu label="Actions" ariaLabel={`Actions for ${task}`} options={[
      { id: "rename", label: `Rename ${task}`, onSelect: () => selected(task) },
      { id: "delete", label: `Delete ${task}`, onSelect: () => deleted(task) },
    ]} />
  </ProductI18nProvider>;
  const view = render(surface("A"));
  await screen.findByRole("button", { name: "重新加载：Actions for A" });
  view.rerender(surface("B"));
  expect(load).toHaveBeenCalledOnce();
  await userEvent.click(screen.getByRole("button", { name: "重新加载：Actions for B" }));
  await waitFor(() => expect(load).toHaveBeenCalledTimes(2));
  view.rerender(surface("C"));
  expect(selected).not.toHaveBeenCalled();
  expect(deleted).not.toHaveBeenCalled();
  await act(async () => pending.resolve(ActionMenu));
  const trigger = screen.getByRole("button", { name: "Actions for C" });
  expect(screen.queryByRole("menu")).toBeNull();
  expect(selected).not.toHaveBeenCalled();
  await userEvent.click(trigger);
  await userEvent.click(await screen.findByRole("menuitem", { name: "Rename C" }));
  expect(selected).toHaveBeenCalledOnce();
  expect(selected).toHaveBeenCalledWith("C");
  expect(deleted).not.toHaveBeenCalled();
});

test("failed row menus preserve busy and empty-option gates without automatic retry", async () => {
  const load = vi.fn(async () => ActionMenu).mockRejectedValueOnce(new Error("Unavailable"));
  const DeferredMenu = createDeferredActionMenu(load);
  const selected = vi.fn();
  const surface = (disabled: boolean, empty = false) => <ProductI18nProvider locale="zh-CN">
    <DeferredMenu label="Actions" ariaLabel="Task actions" disabled={disabled}
      options={empty ? [] : [{ id: "rename", label: "Rename", onSelect: selected }]} />
  </ProductI18nProvider>;
  const view = render(surface(true));
  const retry = await screen.findByRole("button", { name: "重新加载：Task actions" });
  expect((retry as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(retry);
  expect(load).toHaveBeenCalledOnce();
  view.rerender(surface(false, true));
  expect(screen.queryByRole("button")).toBeNull();
  view.rerender(surface(false));
  expect(load).toHaveBeenCalledOnce();
  await userEvent.click(screen.getByRole("button", { name: "重新加载：Task actions" }));
  await screen.findByRole("button", { name: "Task actions" });
  expect(load).toHaveBeenCalledTimes(2);
  expect(selected).not.toHaveBeenCalled();
});

test("a retired row's late module load cannot reopen its menu or select its options", async () => {
  const pending = deferred<typeof ActionMenu>();
  const load = vi.fn(() => pending.promise);
  const DeferredMenu = createDeferredActionMenu(load);
  const selected = vi.fn();
  const surface = (task: string) => <ProductI18nProvider locale="zh-CN">
    <DeferredMenu label="Actions" ariaLabel={`Actions for ${task}`}
      options={[{ id: "rename", label: `Rename ${task}`, onSelect: () => selected(task) }]} />
  </ProductI18nProvider>;
  const old = render(surface("A"));
  await waitFor(() => expect(load).toHaveBeenCalledOnce());
  old.unmount();
  render(surface("B"));
  await act(async () => pending.resolve(ActionMenu));
  expect(screen.queryByRole("button", { name: "Actions for A" })).toBeNull();
  expect(screen.getByRole("button", { name: "Actions for B" })).toBeTruthy();
  expect(screen.queryByRole("menu")).toBeNull();
  expect(load).toHaveBeenCalledOnce();
  expect(selected).not.toHaveBeenCalled();
});

test("rename reload exposes the real dialog without submitting and retains its busy close gate", async () => {
  const pending = deferred<typeof SessionRenameDialog>();
  const mutation = deferred<boolean>();
  const load = vi.fn(async () => SessionRenameDialog)
    .mockRejectedValueOnce(new Error("Rename chunk unavailable")).mockReturnValueOnce(pending.promise);
  const DeferredRename = createDeferredDialog(load);
  const rename = vi.fn(() => mutation.promise);
  function Host() {
    const [open, setOpen] = useState(true);
    return <ProductI18nProvider locale="zh-CN">
      {open && <DeferredRename open title="Task A" onOpenChange={setOpen} onRename={rename} />}
    </ProductI18nProvider>;
  }
  render(<Host />);
  await userEvent.click(await screen.findByRole("button", { name: "重新加载" }));
  await waitFor(() => expect(load).toHaveBeenCalledTimes(2));
  expect(rename).not.toHaveBeenCalled();
  await act(async () => pending.resolve(SessionRenameDialog));
  const input = await screen.findByRole("textbox", { name: productMessagesZh["session.rename.label"] });
  expect((input as HTMLInputElement).value).toBe("Task A");
  expect(rename).not.toHaveBeenCalled();
  fireEvent.change(input, { target: { value: "Renamed A" } });
  fireEvent.click(screen.getByRole("button", { name: productMessagesZh["session.rename.save"] }));
  expect(rename).toHaveBeenCalledOnce();
  expect(rename).toHaveBeenCalledWith("Renamed A");
  fireEvent.click(screen.getByRole("button", { name: productMessagesZh["common.close"] }));
  expect(screen.getByRole("dialog", { name: productMessagesZh["session.rename.title"] })).toBeTruthy();
  await act(async () => mutation.resolve(true));
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  expect(load).toHaveBeenCalledTimes(2);
});

test("delete reload exposes the real confirmation without deleting and retains its busy close gate", async () => {
  const pending = deferred<typeof SessionDeleteDialog>();
  const mutation = deferred<boolean>();
  const load = vi.fn(async () => SessionDeleteDialog)
    .mockRejectedValueOnce(new Error("Delete chunk unavailable")).mockReturnValueOnce(pending.promise);
  const DeferredDelete = createDeferredDialog(load);
  const remove = vi.fn(() => mutation.promise);
  function Host() {
    const [open, setOpen] = useState(true);
    return <ProductI18nProvider locale="zh-CN">
      {open && <DeferredDelete sessionId="A" title="Task A" removesWorktree={false}
        onOpenChange={setOpen} onDelete={remove} />}
    </ProductI18nProvider>;
  }
  render(<Host />);
  await userEvent.click(await screen.findByRole("button", { name: "重新加载" }));
  await waitFor(() => expect(load).toHaveBeenCalledTimes(2));
  expect(remove).not.toHaveBeenCalled();
  await act(async () => pending.resolve(SessionDeleteDialog));
  await screen.findByRole("dialog", { name: /Task A/ });
  expect(remove).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole("button", { name: productMessagesZh["session.delete.confirm"] }));
  expect(remove).toHaveBeenCalledOnce();
  expect(remove).toHaveBeenCalledWith("A");
  fireEvent.click(screen.getByRole("button", { name: productMessagesZh["common.close"] }));
  expect(screen.getByRole("dialog", { name: /Task A/ })).toBeTruthy();
  await act(async () => mutation.resolve(true));
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  expect(load).toHaveBeenCalledTimes(2);
});

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((accept) => { resolve = accept; });
  return { promise, resolve };
}
