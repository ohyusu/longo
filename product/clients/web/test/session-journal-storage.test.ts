import { expect, test, vi } from "vitest";
import { SessionControlStore } from "@/product/session/session-control-store";
import { browserSessionIntentStorage, desktopSessionStorage } from "@/product/session/session-journal-storage";
import { admission, sessionAuthority, sessionClient, submitOriginal } from "./runtime-fixtures/session-authority";

test("a browser without Web Locks can reopen original receipts but cannot dispatch new work", async () => {
  const scope = "legacy-browser";
  const key = `compileflow.original-session-intents.v1.${scope}`;
  const original = submitOriginal();
  const accepted = admission(original);
  const journal = JSON.stringify([{ original, accepted }]);
  localStorage.setItem(key, journal);
  try {
    const offer = vi.fn();
    const store = new SessionControlStore(sessionClient({ offer }).client, sessionAuthority, scope,
      browserSessionIntentStorage(localStorage, undefined), () => {});
    expect(store.getSnapshot().commands[0]?.accepted).toEqual(accepted);
    await store.create();
    expect(offer).not.toHaveBeenCalled();
    expect(store.getSnapshot().diagnostic).toContain("Web Locks");
    expect(localStorage.getItem(key)).toBe(journal);
  } finally {
    localStorage.removeItem(key);
  }
});

test("delivery observers follow writes and clears for the original storage area until detached", () => {
  const changed = vi.fn();
  const key = "delivery-watcher";
  const storage = browserSessionIntentStorage(localStorage, undefined);
  const stop = storage.watch!(key, changed);
  const publish = (storageArea: Storage, eventKey: string | null) =>
    window.dispatchEvent(new StorageEvent("storage", { storageArea, key: eventKey }));
  try {
    publish(localStorage, "another-key");
    publish(sessionStorage, key);
    expect(changed).not.toHaveBeenCalled();
    publish(localStorage, key);
    publish(localStorage, null);
    expect(changed).toHaveBeenCalledTimes(2);
  } finally {
    stop();
  }
  publish(localStorage, key);
  expect(changed).toHaveBeenCalledTimes(2);
});

test("a replacement Desktop renderer restores exact selection and looks up an unanswered command without resending", async () => {
  const disk = new Map<string, string>();
  const exchange = (key: string, value?: string) => {
    if (value !== undefined) disk.set(key, value);
    return disk.get(key) ?? null;
  };
  const first = desktopSessionStorage("owner", exchange);
  const target = { scope: "scope", sessionId: "session", turnId: "turn" };
  const before = sessionClient({ offer: vi.fn().mockRejectedValue(new Error("reply lost")) });
  const original = new SessionControlStore(before.client, sessionAuthority, "owner", first, first.remember);
  await original.select(target);
  await original.cancel();
  const resumed = desktopSessionStorage("owner", exchange);
  expect(resumed.selection()).toEqual(target);
  expect(desktopSessionStorage("other", exchange).selection()).toBeUndefined();
  const replacement = sessionClient({ command: vi.fn().mockRejectedValue(new Error("not yet visible")) });
  const next = new SessionControlStore(replacement.client, sessionAuthority, "owner", resumed, resumed.remember);
  await next.select(resumed.selection()!);
  await next.recoverCommands();
  expect(replacement.methods.offer).not.toHaveBeenCalled();
  expect(replacement.methods.command).toHaveBeenCalledWith({ scope: target.scope, sessionId: target.sessionId,
    commandKey: original.getSnapshot().commands[0]!.original.params.commandKey });
});
