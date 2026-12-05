import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { useState } from "react";
import { afterEach, expect, test, vi } from "vitest";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { Sheet } from "@/foundation/ui/sheet";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { productMessagesZh } from "@/product/i18n/product-messages-zh";
import {
  DeferredDockFailure,
  ReviewPanelFallback,
  SessionRailModuleFallback,
  TerminalPanelFallback,
} from "@/product/shell/workbench-fallbacks";
import type { TerminalPanelActions } from "@/product/terminal/terminal-panel";

afterEach(() => cleanup());

// Controlled module loads exercise the real loading helper and product fallbacks.
// Browser chunk fetching and the Workbench business implementations are separate checks.
test.each(["pending", "failed"] as const)(
  "the compact task sheet remains closable while its rail is %s",
  async (state) => {
    const select = vi.fn();
    const mounted = vi.fn();
    function Rail({ onSelect }: { readonly onSelect: () => void }) {
      mounted();
      return <button type="button" onClick={onSelect}>Select task</button>;
    }
    const pending = deferred<typeof Rail>();
    const load = vi.fn(() => state === "failed"
      ? Promise.reject(new Error("Rail chunk unavailable")) : pending.promise);
    const DeferredRail = createDeferredComponent(load, {
      pending: () => <SessionRailModuleFallback presentation="sheet" />,
      failed: (_props, onRetry) => <SessionRailModuleFallback presentation="sheet" onRetry={onRetry} />,
    });
    function Host() {
      const [open, setOpen] = useState(true);
      return <ProductI18nProvider locale="zh-CN">
        <input aria-label="Current draft" defaultValue="Keep this draft" />
        {open && <Sheet open onOpenChange={setOpen} side="left"
          title="Tasks" description="Task navigation" closeLabel="Close tasks">
          <DeferredRail onSelect={select} />
        </Sheet>}
      </ProductI18nProvider>;
    }
    render(<Host />);
    const draft = screen.getByDisplayValue("Keep this draft");
    await waitFor(() => expect(load).toHaveBeenCalledOnce());
    if (state === "failed") await screen.findByRole("button", { name: /^重新加载：/ });
    const sheet = screen.getByRole("dialog", { name: "Tasks" });
    const rail = within(sheet).getByRole("complementary");
    expect(rail.className).toContain("w-full");
    expect(rail.className).not.toContain("max-[960px]:hidden");
    fireEvent.click(within(sheet).getByRole("button", { name: "Close tasks" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    await act(async () => pending.resolve(Rail));
    expect(screen.getByRole("textbox", { name: "Current draft" })).toBe(draft);
    expect((draft as HTMLInputElement).value).toBe("Keep this draft");
    expect(mounted).not.toHaveBeenCalled();
    expect(select).not.toHaveBeenCalled();
  },
);

test("terminal loading retry and hiding do not open or close a terminal session", async () => {
  const actions = {
    listTerminals: vi.fn<TerminalPanelActions["listTerminals"]>(),
    openTerminal: vi.fn<TerminalPanelActions["openTerminal"]>(),
    readTerminal: vi.fn<TerminalPanelActions["readTerminal"]>(),
    writeTerminal: vi.fn<TerminalPanelActions["writeTerminal"]>(),
    resizeTerminal: vi.fn<TerminalPanelActions["resizeTerminal"]>(),
    closeTerminal: vi.fn<TerminalPanelActions["closeTerminal"]>(),
  };
  interface TerminalProps {
    readonly sessionId: string;
    readonly actions: TerminalPanelActions;
    readonly onClose: () => void;
  }
  function Terminal({ sessionId, actions: currentActions }: TerminalProps) {
    return <button type="button" onClick={() => void currentActions.openTerminal(sessionId, 80, 24)}>
      Open terminal for {sessionId}
    </button>;
  }
  const pending = deferred<typeof Terminal>();
  const load = vi.fn(async () => Terminal)
    .mockRejectedValueOnce(new Error("Terminal chunk unavailable")).mockReturnValueOnce(pending.promise);
  const DeferredTerminal = createDeferredComponent<TerminalProps>(load, {
    pending: (props) => <TerminalPanelFallback onClose={props.onClose} />,
    failed: (props, onRetry) => <TerminalPanelFallback onClose={props.onClose} onRetry={onRetry} />,
  });
  function Host({ sessionId }: { readonly sessionId: string }) {
    const [open, setOpen] = useState(true);
    return <ProductI18nProvider locale="zh-CN">
      <p>Current task {sessionId}</p>
      {open && <DeferredTerminal key={sessionId} sessionId={sessionId}
        actions={actions} onClose={() => setOpen(false)} />}
    </ProductI18nProvider>;
  }
  const view = render(<Host sessionId="A" />);
  const task = screen.getByText("Current task A");
  fireEvent.click(await screen.findByRole("button", { name: /^重新加载：/ }));
  await waitFor(() => expect(load).toHaveBeenCalledTimes(2));
  fireEvent.click(screen.getByRole("button", { name: productMessagesZh["terminal.hide"] }));
  await act(async () => pending.resolve(Terminal));
  expect(screen.queryByText("Open terminal for A")).toBeNull();
  expect(screen.getByText("Current task A")).toBe(task);
  for (const action of Object.values(actions)) expect(action).not.toHaveBeenCalled();
  view.rerender(<Host key="B" sessionId="B" />);
  expect(load).toHaveBeenCalledTimes(2);
  for (const action of Object.values(actions)) expect(action).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole("button", { name: "Open terminal for B" }));
  expect(actions.openTerminal).toHaveBeenCalledOnce();
  expect(actions.openTerminal).toHaveBeenCalledWith("B", 80, 24);
  expect(actions.closeTerminal).not.toHaveBeenCalled();
});

test.each([
  { feature: "question.dock.title", action: "Answer question" },
  { feature: "inputDock.label", action: "Submit input" },
] as const)("retrying $feature does not replay its business action", async ({ feature, action }) => {
  const mutate = vi.fn();
  interface DockProps {
    readonly owner: string;
    readonly onAction: (owner: string) => void;
  }
  function Dock({ owner, onAction }: DockProps) {
    return <button type="button" onClick={() => onAction(owner)}>{action}</button>;
  }
  const pending = deferred<typeof Dock>();
  const load = vi.fn(async () => Dock)
    .mockRejectedValueOnce(new Error("Dock chunk unavailable")).mockReturnValueOnce(pending.promise);
  const DeferredDock = createDeferredComponent<DockProps>(load, {
    pending: () => null,
    failed: (_props, onRetry) => <DeferredDockFailure feature={feature} onRetry={onRetry} />,
  });
  const surface = (owner: string) => <ProductI18nProvider locale="zh-CN">
    <DeferredDock owner={owner} onAction={mutate} />
  </ProductI18nProvider>;
  const view = render(surface("A"));
  fireEvent.click(await screen.findByRole("button", { name: /^重新加载：/ }));
  await waitFor(() => expect(load).toHaveBeenCalledTimes(2));
  view.rerender(surface("B"));
  await act(async () => pending.resolve(Dock));
  expect(mutate).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole("button", { name: action }));
  expect(mutate).toHaveBeenCalledOnce();
  expect(mutate).toHaveBeenCalledWith("B");
});

test.each(["panel", "sheet", "workspace"] as const)(
  "%s review recovery preserves the loaded editor and the independent close control",
  async (presentation) => {
    const mutate = vi.fn();
    interface ReviewProps {
      readonly label: string;
      readonly onAction: () => void;
    }
    function Review({ label, onAction }: ReviewProps) {
      const [draft, setDraft] = useState("");
      return <section>
        <input aria-label={label} value={draft} onChange={(event) => setDraft(event.target.value)} />
        <button type="button" onClick={onAction}>Apply review</button>
      </section>;
    }
    const load = vi.fn(async () => Review).mockRejectedValueOnce(new Error("Review chunk unavailable"));
    const DeferredReview = createDeferredComponent<ReviewProps>(load, {
      pending: () => <ReviewPanelFallback presentation={presentation} />,
      failed: (_props, onRetry) => <ReviewPanelFallback presentation={presentation} onRetry={onRetry} />,
    });
    function Host({ label }: { readonly label: string }) {
      const [open, setOpen] = useState(true);
      return <ProductI18nProvider locale="zh-CN">
        <p>Current task</p>
        {open && <section>
          <button type="button" onClick={() => setOpen(false)}>Close review</button>
          <DeferredReview label={label} onAction={mutate} />
        </section>}
      </ProductI18nProvider>;
    }
    const view = render(<Host label="Before" />);
    const task = screen.getByText("Current task");
    fireEvent.click(await screen.findByRole("button", { name: /^重新加载：/ }));
    const editor = await screen.findByRole("textbox", { name: "Before" });
    fireEvent.change(editor, { target: { value: "Unsaved review" } });
    view.rerender(<Host label="After" />);
    expect(screen.getByRole("textbox", { name: "After" })).toBe(editor);
    expect((editor as HTMLInputElement).value).toBe("Unsaved review");
    expect(load).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole("button", { name: "Close review" }));
    expect(screen.queryByRole("textbox")).toBeNull();
    expect(screen.getByText("Current task")).toBe(task);
    expect(mutate).not.toHaveBeenCalled();
  },
);

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((accept) => { resolve = accept; });
  return { promise, resolve };
}
