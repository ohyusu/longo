import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { useState } from "react";
import { afterEach, expect, test, vi } from "vitest";
import { Dialog } from "@/foundation/ui/dialog";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { NotificationCenterGate } from "@/product/notifications/notification-center-gate";
import { ProductNoticeStore } from "@/product/notifications/product-notice-store";
import { createDeferredDialog } from "@/product/loading/deferred-dialog";

afterEach(() => cleanup());

interface BusinessProps {
  readonly onOpenChange: (open: boolean) => void;
  readonly onMutation: () => void;
}
function BusinessDialog({ onOpenChange, onMutation }: BusinessProps) {
  return <Dialog open onOpenChange={onOpenChange} title="Business dialog"
    description="Loaded business controls" closeLabel="Close business">
    <button type="button" onClick={onMutation}>Apply business action</button>
  </Dialog>;
}

test("closing a failed feature leaves the formal notification and task owner available", async () => {
  const load = vi.fn(async (): Promise<typeof BusinessDialog> => { throw new Error("Chunk unavailable"); });
  const Deferred = createDeferredDialog<BusinessProps>(load);
  const mutation = vi.fn();
  const notices = new ProductNoticeStore();
  notices.push({ title: "Existing business notice", detail: "Existing evidence", tone: "warning" });
  function Host() {
    const [open, setOpen] = useState(true);
    return <ProductI18nProvider locale="zh-CN">
      <p>Current task</p>
      <NotificationCenterGate store={notices} />
      {open && <Deferred onOpenChange={setOpen} onMutation={mutation} />}
    </ProductI18nProvider>;
  }
  render(<Host />);
  // The formal notice is present in the first render, without another async feature load.
  const notice = screen.getByText("Existing business notice");
  const task = screen.getByText("Current task");
  const failure = await screen.findByRole("dialog", { name: "暂时无法打开此窗口" });
  fireEvent.click(within(failure).getByRole("button", { name: "关闭" }));
  await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
  expect(screen.getByText("Existing business notice")).toBe(notice);
  expect(screen.getByText("Current task")).toBe(task);
  expect(notices.getSnapshot()).toHaveLength(1);
  expect(load).toHaveBeenCalledOnce();
  expect(mutation).not.toHaveBeenCalled();
});

test("the formal retry reloads only the module before exposing business actions", async () => {
  let resolve!: (value: typeof BusinessDialog) => void;
  const pending = new Promise<typeof BusinessDialog>((accept) => { resolve = accept; });
  const load = vi.fn(async () => BusinessDialog)
    .mockRejectedValueOnce(new Error("Chunk unavailable")).mockReturnValueOnce(pending);
  const Deferred = createDeferredDialog<BusinessProps>(load);
  const mutation = vi.fn();
  const onOpenChange = vi.fn();
  render(<ProductI18nProvider locale="zh-CN">
    <Deferred onOpenChange={onOpenChange} onMutation={mutation} />
  </ProductI18nProvider>);
  const failure = await screen.findByRole("dialog", { name: "暂时无法打开此窗口" });
  fireEvent.click(within(failure).getByRole("button", { name: "重新加载" }));
  await waitFor(() => expect(load).toHaveBeenCalledTimes(2));
  expect(mutation).not.toHaveBeenCalled();
  expect(screen.queryByRole("button", { name: "Apply business action" })).toBeNull();
  await act(async () => resolve(BusinessDialog));
  const business = await screen.findByRole("dialog", { name: "Business dialog" });
  expect(onOpenChange).not.toHaveBeenCalled();
  expect(mutation).not.toHaveBeenCalled();
  fireEvent.click(within(business).getByRole("button", { name: "Apply business action" }));
  expect(mutation).toHaveBeenCalledOnce();
});
