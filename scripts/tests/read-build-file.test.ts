import { expect, test } from "bun:test";
import { copyFile, mkdir, mkdtemp, open, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { readBuildFile, withBuildFile } from "../read-build-file.js";

const DEFAULT_BUFFER_LIMIT = 16 * 1024 * 1024;

test("buffered build reads have a default ceiling and exact explicit limits", async () => {
  const root = await realpath(await mkdtemp(join(tmpdir(), "longo-build-input-")));
  try {
    const file = join(root, "source");
    await writeFile(file, "exact");
    expect((await readBuildFile(file, 5)).toString()).toBe("exact");
    await expect(readBuildFile(file, 4)).rejects.toThrow("byte limit");
    const sparse = await open(file, "w");
    try { await sparse.truncate(DEFAULT_BUFFER_LIMIT + 1); } finally { await sparse.close(); }
    await expect(readBuildFile(file)).rejects.toThrow("byte limit");
    // Larger verified inputs have a separate, descriptor-owned streaming path.
    expect(await withBuildFile(file, async (_handle, facts) => facts.size))
      .toBe(BigInt(DEFAULT_BUFFER_LIMIT + 1));
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

test("invalid buffered limits fail before accessing any file", async () => {
  for (const limit of [-1, 1.5, NaN, Infinity, DEFAULT_BUFFER_LIMIT + 1]) {
    await expect(readBuildFile("missing-fixture", limit)).rejects.toThrow("Invalid buffered build byte limit");
  }
});

test("App Client rejects an over-budget aggregate source snapshot before installing anything", async () => {
  const root = await realpath(await mkdtemp(join(tmpdir(), "longo-sdk-budget-")));
  const repo = fileURLToPath(new URL("../../", import.meta.url));
  try {
    for (const name of ["scripts/read-build-file.ts", "product/clients/prepare-app-client.ts", "product/clients/app-client-package.ts"]) {
      const output = join(root, name);
      await mkdir(dirname(output), { recursive: true });
      await copyFile(join(repo, name), output);
    }
    const clients = join(root, "product/clients");
    const sdk = join(clients, "typescript");
    const web = join(clients, "web");
    await mkdir(join(sdk, "src"), { recursive: true });
    await mkdir(join(clients, "protocol/generated"), { recursive: true });
    await mkdir(web);
    await writeFile(join(web, "package.json"), JSON.stringify({ dependencies: { "@ohyusu/longo-app-client": "file:./.app-client" } }));
    await writeFile(join(sdk, "package.json"), JSON.stringify({ name: "@ohyusu/longo-app-client", packageManager: "bun@" + Bun.version }));
    for (const name of ["bun.lock", "tsconfig.json", "tsconfig.build.json", "README.md", "README.zh.md"]) {
      await writeFile(join(sdk, name), "{}");
    }
    // Every source is individually legal; their total is not.
    for (let i = 0; i < 5; i++) {
      const sparse = await open(join(sdk, "src", "input" + i + ".ts"), "w");
      try { await sparse.truncate(DEFAULT_BUFFER_LIMIT); } finally { await sparse.close(); }
    }
    const result = Bun.spawnSync([process.execPath, join(clients, "prepare-app-client.ts")], {
      cwd: web, stdout: "pipe", stderr: "pipe",
    });
    expect(result.exitCode).not.toBe(0);
    expect(result.stderr.toString()).toContain("byte limit");
    expect(await Bun.file(join(web, ".app-client/.snapshot.json")).exists()).toBe(false);
    expect(await Bun.file(join(clients, ".app-client-cache/.snapshot.json")).exists()).toBe(false);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});
