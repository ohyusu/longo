import { INITIAL_ARTIFACT_DECODE_STATE, type ProjectedArtifactPage } from "@ohyusu/longo-app-client/artifact-viewer";
import type { ArtifactRef } from "@ohyusu/longo-app-client/projection";
import { useArtifactNavigation, type ArtifactPageReader } from "@/product/review/use-artifact-navigation";
import { act, renderHook } from "@testing-library/react";
import { expect, test, vi } from "vitest";

const artifact: ArtifactRef = { uri: "artifact://log", label: "Output", mediaType: "text/plain", bytes: 400 };
function projected(offset: number): ProjectedArtifactPage {
  return { page: { content: `page ${offset / 10}`, fetchedOffset: offset, fetchedEndOffset: offset + 10,
    displayStartOffset: offset, displayEndOffset: offset + 10, pendingUtf8Bytes: 0, format: "UTF8",
    endOfArtifact: offset === 390 }, state: INITIAL_ARTIFACT_DECODE_STATE };
}
function reader() { return vi.fn<ArtifactPageReader>(async (_artifact, offset) => projected(offset)); }

test("evicted pages reload by byte position, with no growing cursor index or reset to zero", async () => {
  const read = reader();
  const { result } = renderHook(() => useArtifactNavigation("task-a", read));
  await act(async () => result.current.open(artifact));
  for (let index = 1; index < 40; index++) {
    await act(async () => result.current.move(1));
    expect(result.current.viewer!.cache.size).toBeLessThanOrEqual(16);
  }
  expect(result.current.viewer!.endOfArtifact).toBe(true);
  expect(result.current.viewer!.pageCount).toBe(40);
  await act(async () => result.current.move(1));
  expect(read).toHaveBeenCalledTimes(40);
  for (let index = 38; index >= 0; index--) {
    await act(async () => result.current.move(-1));
    expect(result.current.viewer!.page!.content).toBe(`page ${index}`);
    expect(result.current.viewer!.cache.size).toBe(16);
  }
  expect(read).toHaveBeenCalledTimes(64);
  expect(read.mock.calls[40]).toEqual([artifact, 230, { carry: [], binary: false }, { pageBytes: 10, seek: true }]);
  expect(result.current.viewer!.frontier).toBe(400);
  expect(result.current.viewer!.pageCount).toBe(40);
  await act(async () => result.current.move(1));
  expect(result.current.viewer!.page!.content).toBe("page 1");
  expect(read).toHaveBeenCalledTimes(64);
});

test("failed backward refill keeps the readable page and retries exactly the evicted window", async () => {
  const read = reader();
  const { result } = renderHook(() => useArtifactNavigation("task-a", read));
  await act(async () => result.current.open(artifact));
  for (let index = 1; index < 18; index++) await act(async () => result.current.move(1));
  for (let index = 16; index >= 2; index--) await act(async () => result.current.move(-1));
  read.mockRejectedValueOnce(new Error("offline"));
  await act(async () => result.current.move(-1));
  expect(result.current.viewer!.page!.content).toBe("page 2");
  expect(result.current.viewer!.failedPage).toBe(1);
  expect(result.current.viewer!.failureOrigin).toBe(2);
  await act(async () => result.current.retry());
  expect(result.current.viewer!.page!.content).toBe("page 1");
  expect(result.current.viewer!.error).toBeUndefined();
  expect(read.mock.calls.slice(-2).map((call) => call.slice(1))).toEqual([
    [10, { carry: [], binary: false }, { pageBytes: 10, seek: true }],
    [10, { carry: [], binary: false }, { pageBytes: 10, seek: true }],
  ]);
});

test.each(["close", "task", "artifact"])("late read cannot restore viewer after %s changes", async (change) => {
  let resolve!: (page: ProjectedArtifactPage) => void;
  const read = reader().mockImplementationOnce(() => new Promise((yes) => { resolve = yes; }));
  const { result, rerender } = renderHook((scope) => useArtifactNavigation(scope, read), { initialProps: "task-a" });
  act(() => { void result.current.open(artifact); });
  if (change === "close") act(() => result.current.close());
  else if (change === "task") rerender("task-b");
  else await act(async () => result.current.open({ ...artifact, uri: "artifact://other" }));
  await act(async () => resolve(projected(0)));
  if (change === "artifact") expect(result.current.viewer!.artifact.uri).toBe("artifact://other");
  else expect(result.current.viewer).toBeUndefined();
});

test("empty EOF cannot request another page", async () => {
  const read = reader().mockResolvedValue({ ...projected(0), page: { ...projected(0).page,
    content: "", fetchedEndOffset: 0, displayEndOffset: 0, endOfArtifact: true } });
  const { result } = renderHook(() => useArtifactNavigation("task-a", read));
  await act(async () => result.current.open({ ...artifact, bytes: 0 }));
  await act(async () => result.current.move(1));
  expect(read).toHaveBeenCalledTimes(1);
  expect(result.current.viewer!.cache.size).toBe(1);
});

test("repeated navigation in the same render admits only one cold read", async () => {
  const read = reader();
  const { result } = renderHook(() => useArtifactNavigation("task-a", read));
  await act(async () => result.current.open(artifact));
  let resolve!: (page: ProjectedArtifactPage) => void;
  read.mockImplementationOnce(() => new Promise((yes) => { resolve = yes; }));
  act(() => { void result.current.move(1); void result.current.move(1); });
  expect(read).toHaveBeenCalledTimes(2);
  await act(async () => resolve(projected(10)));
  expect(result.current.viewer!.selectedPage).toBe(1);
});
