import { act, fireEvent, render, screen } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import type { OriginalSessionCommand, SessionCommandResult } from "@ohyusu/longo-app-client/client";
import type { PlatformBridge, PlatformMenuCommand, WorkspaceTransitionEvent } from "@ohyusu/longo-app-client/platform";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { SessionControlStore } from "@/product/session/session-control-store";
import { SessionWorkbench } from "@/product/session/session-workbench";
import { admission, intentStorage, sessionAuthority, sessionClient, turnTarget } from "./runtime-fixtures/session-authority";

async function fixture(overrides: Record<string, unknown> = {}) {
  let menu!: (command: PlatformMenuCommand) => void;
  let transition!: (event: WorkspaceTransitionEvent) => void;
  const selectWorkspace = vi.fn(async () => ({ supported: true, value: null }));
  const restartToUpdate = vi.fn(async () => ({ supported: false, reason: "desktop.updateInstallFailed" }));
  const platform = {
    host: "desktop", selectWorkspace, restartToUpdate,
    checkUpdate: async () => ({ supported: true, value: { available: true, version: "2" } }),
    onMenuCommand(handler: typeof menu) { menu = handler; return () => {}; },
    onWorkspaceTransition(handler: typeof transition) { transition = handler; return () => {}; },
  } as unknown as PlatformBridge;
  const { client } = sessionClient(overrides);
  const store = new SessionControlStore(client, sessionAuthority, "parent", intentStorage(), () => {});
  vi.spyOn(store, "observe").mockReturnValue(() => {});
  await store.select(turnTarget);
  render(<ProductI18nProvider locale="en-US"><SessionWorkbench store={store} platform={platform} /></ProductI18nProvider>);
  await act(async () => menu("open-updates"));
  const install = screen.getByRole("button", { name: "Download and restart" }) as HTMLButtonElement;
  const input = screen.getByLabelText("Next instruction") as HTMLTextAreaElement;
  return {
    store, selectWorkspace, restartToUpdate, install, input,
    choose: () => act(async () => menu("select-project")),
    transition: (event: WorkspaceTransitionEvent) => act(() => transition(event)),
    edit: (value: string) => fireEvent.change(input, { target: { value } }),
  };
}

test("Desktop project changes and updates protect the draft in another scope until explicitly cleared", async () => {
  const f = await fixture();
  f.edit("keep this draft");
  await act(() => f.store.select({ ...turnTarget, scope: "other" }));
  expect(f.input.value).toBe("");
  await f.choose();
  expect(f.selectWorkspace).not.toHaveBeenCalled();
  expect(f.install.disabled).toBe(true);
  expect(f.restartToUpdate).not.toHaveBeenCalled();
  await act(async () => { fireEvent.click(screen.getByRole("button", { name: "Open instruction draft" })); });
  expect(f.input.value).toBe("keep this draft");
  f.edit("");
  expect(f.install.disabled).toBe(false);
  await f.choose();
  expect(f.selectWorkspace).toHaveBeenCalledOnce();
  await act(async () => { fireEvent.click(f.install); });
  expect(f.restartToUpdate).toHaveBeenCalledOnce();
  expect(f.input.disabled).toBe(false);
});

test("a failed offer keeps the draft and the retained command until explicit action", async () => {
  const offer = vi.fn(async (original: OriginalSessionCommand) => admission(original))
    .mockRejectedValueOnce(new Error("connection lost"));
  const f = await fixture({ offer });
  f.edit("await confirmation");
  await act(() => f.store.submit(f.input.value));
  expect(f.input.value).toBe("await confirmation");
  expect(f.install.disabled).toBe(true);
  await f.choose();
  expect(f.selectWorkspace).not.toHaveBeenCalled();
  const original = f.store.getSnapshot().commands[0]!.original;
  await act(() => f.store.retry(original));
  expect(offer).toHaveBeenLastCalledWith(original, true);
  expect(f.input.value).toBe("");
  expect(f.install.disabled).toBe(false);
  expect(f.selectWorkspace).not.toHaveBeenCalled();
});

test("a pending control gates both Desktop transitions and a failed project switch restores editing", async () => {
  let settle!: (result: SessionCommandResult) => void;
  const offer = vi.fn((_original: OriginalSessionCommand) => new Promise<SessionCommandResult>(resolve => { settle = resolve; }));
  const f = await fixture({ offer });
  await act(async () => { void f.store.cancel(); });
  expect(f.install.disabled).toBe(true);
  await f.choose();
  expect(f.selectWorkspace).not.toHaveBeenCalled();
  await act(async () => { settle(admission(offer.mock.calls[0]![0])); });
  expect(f.install.disabled).toBe(false);
  f.transition({ status: "started" });
  expect(f.input.disabled).toBe(true);
  f.transition({ status: "failed" });
  expect(f.input.disabled).toBe(false);
  expect(f.selectWorkspace).not.toHaveBeenCalled();
});

test("an unoffered commit draft blocks switching even after its preview closes and remains editable", async () => {
  const review = { ...turnTarget, reviewRef: "sha256:" + "d".repeat(64), baseCommit: "a".repeat(40),
    files: [], verification: { status: "VERIFIED", kind: "TEST", turnId: "turn" } };
  const deliveryCommit = vi.fn(async () => { throw new Error("no response"); });
  const f = await fixture({ workspaceReview: async () => review, deliveryPreview: async () => ({
    ...review, outcome: "READY", headOid: review.baseCommit, treeOid: "b".repeat(40),
    previewDigest: "c".repeat(64), suggestedMessage: "Default message", branch: "review", receipt: [],
  }), deliveryCommit });
  const preview = async () => {
    await act(() => f.store.reviewWorkspace());
    await act(() => f.store.previewDelivery());
    return screen.getByLabelText("Commit message") as HTMLInputElement;
  };
  fireEvent.change(await preview(), { target: { value: "not submitted" } });
  await act(() => f.store.select({ ...turnTarget, scope: "other" }));
  await f.choose();
  expect(f.selectWorkspace).not.toHaveBeenCalled();
  expect(f.install.disabled).toBe(true);
  const hidden = screen.getByLabelText("Unsent commit message") as HTMLInputElement;
  expect(hidden.value).toBe("not submitted");
  fireEvent.change(hidden, { target: { value: "" } });
  expect(f.install.disabled).toBe(false);
  expect(deliveryCommit).not.toHaveBeenCalled();

  await act(() => f.store.select(turnTarget));
  const field = await preview();
  fireEvent.change(field, { target: { value: "offered once" } });
  await act(() => f.store.commitDelivery(field.value));
  expect(deliveryCommit).toHaveBeenCalledOnce();
  expect(f.store.getSnapshot().deliveryIntents[0]?.message).toBe("offered once");
  expect(f.store.getSnapshot().diagnostic).toContain("no response");
  expect(f.install.disabled).toBe(false);
});

test("explicitly clearing an unconfirmed instruction keeps the retained original available for recovery", async () => {
  const offer = vi.fn(async () => { throw new Error("no response"); });
  const f = await fixture({ offer });
  f.edit("original");
  await act(() => f.store.submit(f.input.value));
  expect(f.install.disabled).toBe(true);
  const original = f.store.getSnapshot().commands[0]!.original;
  f.edit("");
  expect(f.install.disabled).toBe(false);
  expect(f.store.getSnapshot().commands[0]!.original).toBe(original);
  expect(f.store.getSnapshot().commands[0]!.accepted).toBeUndefined();
  expect(offer).toHaveBeenCalledOnce();
});
