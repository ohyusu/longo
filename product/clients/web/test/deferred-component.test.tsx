import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { StrictMode, useState } from "react";
import { afterEach, expect, test, vi } from "vitest";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";

afterEach(() => cleanup());

interface PanelProps {
  readonly label: string;
  readonly onAction: () => void;
}

function Panel({ label, onAction }: PanelProps) {
  const [draft, setDraft] = useState("original draft");
  return <section>
    <input aria-label={label} value={draft} onChange={(event) => setDraft(event.target.value)} />
    <button type="button" onClick={onAction}>Act</button>
  </section>;
}

const fallback = {
  pending: ({ label }: PanelProps) => <p>Loading {label}</p>,
  failed: ({ label }: PanelProps, retry: () => void) =>
    <button type="button" onClick={retry}>Retry {label}</button>,
};

test.each(["synchronous throw", "rejection"] as const)(
  "%s stays local and retries only on explicit activation with current props",
  async (failure) => {
    const retry = deferred<typeof Panel>();
    const load = vi.fn(() => Promise.resolve(Panel))
      .mockImplementationOnce(() => {
        if (failure === "synchronous throw") throw new Error("Unavailable");
        return Promise.reject(new Error("Unavailable"));
      }).mockReturnValueOnce(retry.promise);
    const Deferred = createDeferredComponent<PanelProps>(load, fallback);
    const onAction = vi.fn();
    const view = render(<Deferred label="original" onAction={onAction} />);
    expect(await screen.findByRole("button", { name: "Retry original" })).toBeTruthy();
    view.rerender(<Deferred label="current" onAction={onAction} />);
    expect(load).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole("button", { name: "Retry current" }));
    await waitFor(() => expect(load).toHaveBeenCalledTimes(2));
    view.rerender(<Deferred label="latest" onAction={onAction} />);
    await act(async () => retry.resolve(Panel));
    expect(await screen.findByRole("textbox", { name: "latest" })).toBeTruthy();
    expect(onAction).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "Act" }));
    expect(onAction).toHaveBeenCalledOnce();
  },
);

test("a loaded business component keeps its local draft through prop updates", async () => {
  const load = vi.fn(async () => Panel);
  const Deferred = createDeferredComponent<PanelProps>(load, fallback);
  const onAction = vi.fn();
  const view = render(<Deferred label="before" onAction={onAction} />);
  const editor = await screen.findByRole("textbox", { name: "before" });
  fireEvent.change(editor, { target: { value: "unsaved edit" } });
  view.rerender(<Deferred label="after" onAction={onAction} />);
  expect(screen.getByRole("textbox", { name: "after" })).toBe(editor);
  expect((editor as HTMLInputElement).value).toBe("unsaved edit");
  expect(load).toHaveBeenCalledOnce();
  expect(onAction).not.toHaveBeenCalled();
});

test("mounted owners share one in-flight load and later owners reuse the successful module", async () => {
  const pending = deferred<typeof Panel>();
  const load = vi.fn(() => pending.promise);
  const Deferred = createDeferredComponent<PanelProps>(load, fallback);
  const onAction = vi.fn();
  const view = render(<StrictMode>
    <Deferred label="first" onAction={onAction} />
    <Deferred label="second" onAction={onAction} />
  </StrictMode>);
  await waitFor(() => expect(load).toHaveBeenCalledOnce());
  await act(async () => pending.resolve(Panel));
  expect(await screen.findByRole("textbox", { name: "first" })).toBeTruthy();
  expect(screen.getByRole("textbox", { name: "second" })).toBeTruthy();
  view.unmount();
  render(<Deferred label="reopened" onAction={onAction} />);
  expect(screen.getByRole("textbox", { name: "reopened" })).toBeTruthy();
  expect(load).toHaveBeenCalledOnce();
  expect(onAction).not.toHaveBeenCalled();
});

test.each(["success", "failure"] as const)(
  "a late %s cannot render the retired owner",
  async (outcome) => {
    const pending = deferred<typeof Panel>();
    const load = vi.fn(async () => Panel).mockReturnValueOnce(pending.promise);
    const failed = vi.fn(fallback.failed);
    const Deferred = createDeferredComponent<PanelProps>(load, { ...fallback, failed });
    const onAction = vi.fn();
    const view = render(<Deferred label="retired" onAction={onAction} />);
    await waitFor(() => expect(load).toHaveBeenCalledOnce());
    view.unmount();
    await act(async () => {
      if (outcome === "success") pending.resolve(Panel);
      else pending.reject(new Error("Retired load"));
    });
    expect(screen.queryByRole("textbox")).toBeNull();
    expect(failed).not.toHaveBeenCalled();
    render(<Deferred label="new owner" onAction={onAction} />);
    expect(await screen.findByRole("textbox", { name: "new owner" })).toBeTruthy();
    expect(load).toHaveBeenCalledTimes(outcome === "success" ? 1 : 2);
    expect(onAction).not.toHaveBeenCalled();
  },
);

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (cause: unknown) => void;
  const promise = new Promise<T>((accept, fail) => { resolve = accept; reject = fail; });
  return { promise, resolve, reject };
}
