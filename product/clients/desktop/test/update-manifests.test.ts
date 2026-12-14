import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { verifyUpdateManifests } from "../scripts/verify-update-manifests.js";

test("binds updater version, paths, sizes and both hashes to the installers", async () => {
  const dir = await mkdtemp(join(tmpdir(), "longo-updates-"));
  try {
    const sha512 = createHash("sha512").update("installer").digest("base64");
    for (const [name, path] of [["latest-mac.yml", "app.zip"], ["latest.yml", "app.exe"],
      ["latest-linux.yml", "app.AppImage"]] as const) {
      await writeFile(join(dir, path), "installer");
      await writeFile(join(dir, name), JSON.stringify({ version: "1.0", path, sha512,
        files: [{ url: path, size: 9, sha512 }] }));
    }
    await verifyUpdateManifests(dir, "1.0");
    await assert.rejects(verifyUpdateManifests(dir, "1.1"));
    await writeFile(join(dir, "app.zip"), "otherdata");
    await assert.rejects(verifyUpdateManifests(dir, "1.0"), /SHA-512/u);
    await writeFile(join(dir, "app.zip"), "other");
    await assert.rejects(verifyUpdateManifests(dir, "1.0"), /size/u);
    await rm(join(dir, "app.zip"));
    await assert.rejects(verifyUpdateManifests(dir, "1.0"));
    await mkdir(join(dir, "app.zip"));
    await assert.rejects(verifyUpdateManifests(dir, "1.0"));
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test("hashes every byte of installers spanning several bounded reads", async () => {
  const dir = await mkdtemp(join(tmpdir(), "longo-updates-"));
  try {
    const content = Buffer.alloc(131_073, 0x61);
    content[content.length - 1] = 0x62;
    const sha512 = createHash("sha512").update(content).digest("base64");
    for (const [name, path] of [["latest-mac.yml", "app.zip"], ["latest.yml", "app.exe"],
      ["latest-linux.yml", "app.AppImage"]] as const) {
      await writeFile(join(dir, path), content);
      await writeFile(join(dir, name), JSON.stringify({ version: "1.0", path, sha512,
        files: [{ url: path, size: content.length, sha512 }] }));
    }
    await verifyUpdateManifests(dir, "1.0");
    content[content.length - 1] = 0x63;
    await writeFile(join(dir, "app.zip"), content);
    await assert.rejects(verifyUpdateManifests(dir, "1.0"), /SHA-512/u);
  } finally { await rm(dir, { recursive: true, force: true }); }
});
