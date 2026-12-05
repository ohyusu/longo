import type { TerminalArtifactPageView } from "@ohyusu/longo-app-client/artifact-viewer";
import { ArtifactPageCache, ARTIFACT_CACHE_MAX_TEXT_BYTES } from "@/product/review/artifact-page-cache";
import { expect, test } from "vitest";

function page(content: string): TerminalArtifactPageView {
  return { content, fetchedOffset: 0, fetchedEndOffset: 1, displayStartOffset: 0,
    displayEndOffset: 1, pendingUtf8Bytes: 0, format: "UTF8", endOfArtifact: false };
}

test("1000 pages retain only the 16 most recently used entries", () => {
  const cache = new ArtifactPageCache();
  for (let index = 0; index < 1000; index++) {
    cache.set(index, page("a".repeat(64 * 1024)));
    expect(cache.size).toBeLessThanOrEqual(16);
    expect(cache.retainedTextBytes).toBeLessThanOrEqual(ARTIFACT_CACHE_MAX_TEXT_BYTES);
  }
  expect(cache.size).toBe(16);
  expect(cache.get(0)).toBeUndefined();
  expect(cache.get(984)).toBeDefined();
  cache.set(1000, page("new"));
  expect(cache.get(984)).toBeDefined();
  expect(cache.get(985)).toBeUndefined();
});

test("expanded escaped/hex content is bounded by bytes independently of page count", () => {
  const cache = new ArtifactPageCache();
  const large = page("x".repeat(400_000));
  cache.set(0, large);
  cache.set(1, large);
  cache.set(2, large);
  expect(cache.size).toBe(2);
  expect(cache.retainedTextBytes).toBe(1_600_000);
  expect(cache.get(0)).toBeUndefined();
  cache.set(2, page("ok"));
  expect(cache.retainedTextBytes).toBe(800_004);
  expect(() => cache.set(3, page("x".repeat(ARTIFACT_CACHE_MAX_TEXT_BYTES)))).toThrow();
  expect(cache.retainedTextBytes).toBe(800_004);
});
