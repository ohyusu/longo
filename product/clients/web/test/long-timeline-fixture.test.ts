import { describe, expect, test } from "vitest";
import { createLongTimelineFixture } from "@/projection/fixtures/workbench-fixture";

describe("long Timeline performance fixture", () => {
  test("keeps one thousand stable row identities without changing Domain shape", () => {
    const fixture = createLongTimelineFixture(1_000);
    expect(fixture.committedRows).toHaveLength(1_000);
    expect(new Set(fixture.committedRows.map((row) => row.id)).size).toBe(1_000);
    expect(fixture.committedRows.some((row) => row.kind === "work-group")).toBe(true);
    expect(fixture.committedRows.some((row) => row.kind === "approval")).toBe(true);
  });
});
