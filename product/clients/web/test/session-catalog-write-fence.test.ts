import { describe, expect, it } from "vitest";
import { SessionCatalogWriteFence } from "@/app/bootstrap/session-catalog-write-fence";

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((settle) => {
    resolve = settle;
  });
  return { promise, resolve };
}

describe("SessionCatalogWriteFence", () => {
  it("allows only the latest replacement read to publish", () => {
    const fence = new SessionCatalogWriteFence();
    const older = fence.begin("active");
    const newer = fence.begin("active");

    expect(fence.permits(older)).toBe(false);
    expect(fence.permits(newer)).toBe(true);
  });

  it("does not let a slower old response replace a newer painted catalog", async () => {
    const fence = new SessionCatalogWriteFence();
    const oldResponse = deferred<string>();
    const newResponse = deferred<string>();
    const painted: string[] = [];
    const read = async (response: Promise<string>) => {
      const write = fence.begin("active");
      const value = await response;
      if (fence.permits(write)) painted.push(value);
    };

    const oldRead = read(oldResponse.promise);
    const newRead = read(newResponse.promise);
    newResponse.resolve("new");
    await newRead;
    oldResponse.resolve("old");
    await oldRead;

    expect(painted).toEqual(["new"]);
  });

  it("keeps active, archived, and project catalogs independently owned", () => {
    const fence = new SessionCatalogWriteFence();
    const archived = fence.begin("archived");
    const projects = fence.begin("projects");

    fence.begin("active");

    expect(fence.permits(archived)).toBe(true);
    expect(fence.permits(projects)).toBe(true);
  });

  it("rejects a page after its base catalog was replaced", () => {
    const fence = new SessionCatalogWriteFence();
    fence.begin("active");
    const page = fence.capture("active");

    fence.begin("active");

    expect(fence.permitsAppend(page, "cursor-2", "cursor-2")).toBe(false);
  });

  it("rejects duplicate page settlement after the visible cursor advances", () => {
    const fence = new SessionCatalogWriteFence();
    fence.begin("archived");
    const page = fence.capture("archived");

    expect(fence.permitsAppend(page, "cursor-2", "cursor-3")).toBe(false);
    expect(fence.permitsAppend(page, "cursor-2", "cursor-2")).toBe(true);
  });
});
