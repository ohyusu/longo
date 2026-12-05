import { startTerminalSessionRefresh } from "@/app/bootstrap/terminal-session-refresh";
import { describe, expect, test, vi } from "vitest";

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((next) => {
    resolve = next;
  });
  return { promise, resolve };
}

describe("refreshTerminalSession", () => {
  test("starts both reads together and applies the aggregate without waiting for catalogs", async () => {
    const catalog = deferred<void>();
    const session = deferred<{ readonly id: string }>();
    const order: string[] = [];
    const applyOpened = vi.fn((opened: { readonly id: string }) => {
      order.push(`apply:${opened.id}`);
    });

    const refreshing = startTerminalSessionRefresh({
      refreshCatalogs: () => {
        order.push("catalog:start");
        return catalog.promise;
      },
      openSession: () => {
        order.push("session:start");
        return session.promise;
      },
      applyOpened,
    });

    expect(order).toEqual(["catalog:start", "session:start"]);
    session.resolve({ id: "task" });
    await refreshing.session;
    expect(order).toEqual(["catalog:start", "session:start", "apply:task"]);
    expect(applyOpened).toHaveBeenCalledOnce();
    catalog.resolve();
    await refreshing.catalogs;
  });

  test("refreshes catalogs without opening an unselected Session", async () => {
    const refreshCatalogs = vi.fn(async () => undefined);
    const applyOpened = vi.fn();

    const refreshing = startTerminalSessionRefresh({ refreshCatalogs, applyOpened });
    await refreshing.catalogs;

    expect(refreshCatalogs).toHaveBeenCalledOnce();
    expect(refreshing.session).toBeUndefined();
    expect(applyOpened).not.toHaveBeenCalled();
  });
});
