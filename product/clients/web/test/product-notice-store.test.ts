import { describe, expect, test, vi } from "vitest";
import { ProductNoticeStore } from "@/product/notifications/product-notice-store";

describe("ProductNoticeStore", () => {
  test("deduplicates repeated diagnostics and keeps a bounded newest-first surface", () => {
    vi.stubGlobal("crypto", { randomUUID: vi.fn(() => `notice-${Math.random()}`) });
    const store = new ProductNoticeStore();
    store.push({ title: "A", detail: "same", tone: "warning" });
    const firstId = store.getSnapshot()[0]?.id;
    store.push({ title: "A", detail: "same", tone: "warning" });
    expect(store.getSnapshot()).toHaveLength(1);
    expect(store.getSnapshot()[0]?.id).toBe(firstId);
    store.push({ title: "B", detail: "b", tone: "neutral" });
    store.push({ title: "C", detail: "c", tone: "warning" });
    store.push({ title: "D", detail: "d", tone: "danger" });

    expect(store.getSnapshot()).toHaveLength(3);
    expect(store.getSnapshot().map((notice) => notice.title)).toEqual(["D", "C", "B"]);
    expect(store.getSnapshot().some((notice) => notice.id === firstId)).toBe(false);
    vi.unstubAllGlobals();
  });

  test("dismisses a visible notice", () => {
    const store = new ProductNoticeStore();
    store.push({ title: "A", detail: "a", tone: "warning" });
    const id = store.getSnapshot()[0]!.id;
    store.dismiss(id);
    expect(store.getSnapshot()).toEqual([]);
  });
});
