import { expect, test } from "bun:test";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { assertCredentialAbsent } from "../scripts/smoke-credential-scan.js";

test("checks large smoke files and credentials split across read buffers", async () => {
  const root = await mkdtemp(join(tmpdir(), "longo-smoke-state-"));
  try {
    const marker = "synthetic-smoke-marker";
    const bytes = Buffer.alloc(2 * 1024 * 1024);
    const file = join(root, "large.log");
    await writeFile(file, bytes);
    await assertCredentialAbsent(root, marker, ["first", "second"]);
    await expect(assertCredentialAbsent(root, marker, ["first", marker])).rejects.toThrow("process output");
    bytes.write(marker, 17 * 65536 - 4);
    await writeFile(file, bytes);
    await expect(assertCredentialAbsent(root, marker, [])).rejects.toThrow("product state");
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});
