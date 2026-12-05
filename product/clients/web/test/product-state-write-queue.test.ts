import { describe, expect, test } from "vitest";
import { createProductStateWriteQueue } from "@/app/bootstrap/product-state-write-queue";

describe("Product State write queue", () => {
  test("keeps debounced, submit-boundary, and clear writes in invocation order", async () => {
    const releases: Array<() => void> = [];
    const started: string[] = [];
    const completed: string[] = [];
    const write = createProductStateWriteQueue(async (value: string) => {
      started.push(value);
      await new Promise<void>((resolve) => releases.push(resolve));
      completed.push(value);
      return value;
    });

    const debounced = write("typing");
    const submit = write("submitted");
    const clear = write("cleared");
    await Promise.resolve();
    expect(started).toEqual(["typing"]);

    releases.shift()?.();
    await debounced;
    await Promise.resolve();
    expect(started).toEqual(["typing", "submitted"]);

    releases.shift()?.();
    await submit;
    await Promise.resolve();
    expect(started).toEqual(["typing", "submitted", "cleared"]);

    releases.shift()?.();
    await clear;
    expect(completed).toEqual(["typing", "submitted", "cleared"]);
  });

  test("continues after a failed write", async () => {
    const write = createProductStateWriteQueue(async (value: string) => {
      if (value === "failed") throw new Error("offline");
      return value;
    });

    await expect(write("failed")).rejects.toThrow("offline");
    await expect(write("recovered")).resolves.toBe("recovered");
  });
});
