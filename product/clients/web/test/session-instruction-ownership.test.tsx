import { act, fireEvent, render, screen } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import type { OriginalSessionCommand, SessionCommandResult } from "@ohyusu/longo-app-client/client";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { admission, intentStorage, sessionAuthority, sessionClient } from "./runtime-fixtures/session-authority";

const task = { scope: "first-scope", sessionId: "shared" };

async function workbench(offer = vi.fn(async (original: OriginalSessionCommand) => admission(original))) {
  const { client } = sessionClient({ offer });
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  await store.select(task);
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} /></ProductI18nProvider>);
  const input = screen.getByRole("textbox", { name: "Next instruction" }) as HTMLTextAreaElement;
  const submit = screen.getByRole("button", { name: "Submit instruction" }) as HTMLButtonElement;
  return { store, input, submit, offer, edit: (value: string) => fireEvent.change(input, { target: { value } }) };
}

test("switching tasks scopes a draft to its original session, even with identical local session IDs", async () => {
  const f = await workbench();
  f.edit("first task only");
  const other = { scope: "second-scope", sessionId: task.sessionId };
  await act(() => f.store.select(other));
  expect(f.input.value).toBe("");
  expect(f.submit.disabled).toBe(true);
  f.edit("second task only");
  await act(async () => { fireEvent.click(f.submit); });
  expect(f.offer).toHaveBeenCalledTimes(1);
  expect(f.offer.mock.calls[0]?.[0]).toMatchObject({ method: "session/submit", params: {
    ...other, request: { input: { content: [{ type: "text", text: "second task only" }] } },
  } });
  expect(f.input.value).toBe("");
  await act(() => f.store.select(task));
  expect(f.input.value).toBe("first task only");
});

test("lost submission acknowledgement preserves the draft until an explicit retry accepts its original command", async () => {
  const offer = vi.fn(async (original: OriginalSessionCommand) => admission(original))
    .mockRejectedValueOnce(new Error("connection lost"));
  const f = await workbench(offer);
  f.edit("check the retained original");
  await act(async () => { fireEvent.click(f.submit); });
  expect(f.store.getSnapshot().commands[0]?.accepted).toBeUndefined();
  expect(f.input.value).toBe("check the retained original");
  const original = f.store.getSnapshot().commands[0]!.original;
  await act(() => f.store.retry(original));
  expect(offer).toHaveBeenLastCalledWith(original, true);
  expect(f.store.getSnapshot().commands[0]?.accepted?.disposition).toBe("ACCEPTED");
  expect(f.input.value).toBe("");
});

test("a late receipt leaves a newer edit intact even when it has returned to the same text", async () => {
  let resolve!: (result: SessionCommandResult) => void;
  const pending = new Promise<SessionCommandResult>(ok => { resolve = ok; });
  const offer = vi.fn(async (_original: OriginalSessionCommand) => pending);
  const f = await workbench(offer);
  f.edit("repeat deliberately");
  await act(async () => { fireEvent.click(f.submit); });
  const original = offer.mock.calls[0]![0];
  f.edit("intervening edit"); f.edit("repeat deliberately");
  await act(async () => { resolve(admission(original)); });
  expect(f.store.getSnapshot().commands[0]?.accepted?.disposition).toBe("ACCEPTED");
  expect(f.input.value).toBe("repeat deliberately");
});
