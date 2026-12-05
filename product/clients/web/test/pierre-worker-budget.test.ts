import { describe, expect, it } from "vitest";
import {
  PIERRE_AST_CACHE_ENTRIES,
  PIERRE_DIFF_WORKERS,
  PIERRE_WORKER_PATCH_BYTES,
  PIERRE_WORKER_PATCH_LINES,
  shouldUsePierreWorker,
} from "../src/foundation/diff/pierre-worker-budget";

describe("Pierre worker resource budget", () => {
  it("keeps workers and entry-count LRU caches intentionally bounded", () => {
    expect(PIERRE_DIFF_WORKERS).toBe(2);
    expect(PIERRE_AST_CACHE_ENTRIES).toBe(100);
    expect(PIERRE_AST_CACHE_ENTRIES).toBeLessThanOrEqual(240);
  });

  it("renders focused edits immediately and reserves workers for large patches", () => {
    expect(shouldUsePierreWorker("@@ -1 +1 @@\n-return 1\n+return 2\n")).toBe(false);
    expect(shouldUsePierreWorker("x".repeat(PIERRE_WORKER_PATCH_BYTES))).toBe(true);
    expect(shouldUsePierreWorker(
      Array.from({ length: PIERRE_WORKER_PATCH_LINES }, () => "line").join("\n"),
    )).toBe(true);
  });
});
