import { afterEach, describe, expect, test } from "bun:test";
import { cp, mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { verifyInstalledAppClient } from "../../app-client-package.js";

const packageName = "@ohyusu/longo-app-client";
const temporary: string[] = [];

async function fixture() {
  const consumer = await mkdtemp(join(tmpdir(), "longo-app-client-package-"));
  temporary.push(consumer);
  const snapshot = join(consumer, ".app-client");
  const installed = join(consumer, "node_modules", packageName);
  await mkdir(join(snapshot, "dist/types"), { recursive: true });
  await mkdir(join(consumer, "node_modules/@ohyusu"), { recursive: true });
  await writeFile(join(snapshot, "package.json"), '{"exports":{".":"./dist/index.js"}}');
  await writeFile(join(snapshot, "README.md"), "# English\n");
  await writeFile(join(snapshot, "README.zh.md"), "# 中文\n");
  await writeFile(join(snapshot, "dist/index.js"), 'export * from "./chunk.js";');
  await writeFile(join(snapshot, "dist/chunk.js"), "export const value = 1;");
  await writeFile(join(snapshot, "dist/types/index.d.ts"), "export declare const value: number;");
  await cp(snapshot, installed, { recursive: true });
  return { consumer, snapshot, installed };
}

afterEach(async () => {
  for (const directory of temporary.splice(0)) await rm(directory, { recursive: true, force: true });
});

describe("installed App Client snapshot", () => {
  test("accepts the complete regular-file copy", async () => {
    const { consumer } = await fixture();
    await verifyInstalledAppClient(consumer, packageName);
  });

  test("rejects a missing or stale localized README", async () => {
    const { consumer, installed } = await fixture();
    const translated = join(installed, "README.zh.md");
    await writeFile(translated, "# Stale\n");
    await expect(verifyInstalledAppClient(consumer, packageName)).rejects.toThrow("file differs from snapshot");
    await rm(translated);
    await expect(verifyInstalledAppClient(consumer, packageName)).rejects.toThrow();
  });

  test("rejects a stale shared chunk with unchanged entrypoint", async () => {
    const { consumer, installed } = await fixture();
    await writeFile(join(installed, "dist/chunk.js"), "export const value = 0;");
    await expect(verifyInstalledAppClient(consumer, packageName)).rejects.toThrow("file differs from snapshot");
  });

  test("rejects stale declaration and extra output membership", async () => {
    const { consumer, installed } = await fixture();
    const declaration = join(installed, "dist/types/index.d.ts");
    await rm(declaration);
    await expect(verifyInstalledAppClient(consumer, packageName)).rejects.toThrow("directory differs from snapshot");
    await writeFile(declaration, "export declare const value: number;");
    await writeFile(join(installed, "dist/old.js"), "");
    await expect(verifyInstalledAppClient(consumer, packageName)).rejects.toThrow("directory differs from snapshot");
  });

  test("accepts exact snapshot links but rejects another snapshot with identical bytes", async () => {
    // Symlink creation requires additional privileges on some Windows hosts.
    if (process.platform === "win32") return;
    const { consumer, installed, snapshot } = await fixture();
    const chunk = join(installed, "dist/chunk.js");
    await rm(chunk);
    await symlink(join(snapshot, "dist/chunk.js"), chunk);
    await verifyInstalledAppClient(consumer, packageName);
    await rm(chunk);
    const foreign = join(consumer, "foreign.js");
    await writeFile(foreign, "export const value = 1;");
    await symlink(foreign, chunk);
    await expect(verifyInstalledAppClient(consumer, packageName)).rejects.toThrow("path escapes its snapshot");
  });
});
