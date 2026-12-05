import { existsSync } from "node:fs";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { dirname, join, relative } from "node:path";
import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  assertOutsideSourceRepository,
  createIsolatedTestWorkspace,
  sourceRepository,
} from "../scripts/isolated-test-workspace.js";

describe("isolated product test workspace", () => {
  test("copies a standalone coding project outside the source repository", async () => {
    const isolated = await createIsolatedTestWorkspace("unit");
    try {
      assert.equal(relative(sourceRepository, isolated.workspace).startsWith(".."), true);
      assert.match(await readFile(`${isolated.workspace}/pom.xml`, "utf8"), /coding-agent-sandbox/u);
    } finally {
      await isolated.dispose();
    }
    assert.equal(existsSync(isolated.root), false);
  });

  test("rejects the Longo source repository", async () => {
    await assert.rejects(
      assertOutsideSourceRepository(sourceRepository),
      /must never use the Longo source repository/u,
    );
  });

  test("rejects a repository child whose name starts with two dots", async (t) => {
    const roots: string[] = [];
    t.after(async () => {
      const results = await Promise.allSettled(roots.map((root) => rm(root, { recursive: true, force: true })));
      const failures = results.flatMap((result) => result.status === "rejected" ? [result.reason] : []);
      if (failures.length > 0) throw new AggregateError(failures, "Temporary directory cleanup failed");
    });
    const inside = await mkdtemp(join(sourceRepository, "..cache-"));
    roots.push(inside);
    const outside = await mkdtemp(join(dirname(sourceRepository), "outside-"));
    roots.push(outside);
    await assertOutsideSourceRepository(outside);
    await assert.rejects(
      assertOutsideSourceRepository(inside),
      /must never use the Longo source repository/u,
    );
  });

  test("keeps the packaged dogfood profile separate from the daily app", async () => {
    const launcher = await readFile(
      new URL("../scripts/start-isolated-packaged.ts", import.meta.url),
      "utf8",
    );
    assert.match(launcher, /Longo Code Dogfood/u);
    assert.match(launcher, /--user-data-dir=/u);
    assert.match(launcher, /LONGO_SESSION_DIRECTORY: join\(productState, "sessions"\)/u);
    assert.match(launcher, /LONGO_PRODUCT_STATE_FILE: join\(productState, "ui\.json"\)/u);
  });
});
