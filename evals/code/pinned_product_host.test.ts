import { afterEach, describe, expect, test } from "bun:test";
import { chmod, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { delimiter, join } from "node:path";
import { createHash } from "node:crypto";
import {
  decodePinnedProductHostManifest,
  readPinnedProductHostManifest,
  pinnedProductHostCommand,
  verifyPinnedProductHostManifest,
} from "./pinned_product_host.js";

const roots: string[] = [];

afterEach(async () => {
  while (roots.length > 0) {
    const root = roots.pop();
    if (root !== undefined) await rm(root, { recursive: true, force: true });
  }
});

describe("pinned Product Host launcher", () => {
  test("verifies every executable and classpath byte before building the Java command", async () => {
    const root = await mkdtemp(join(tmpdir(), "compileflow-pinned-host-"));
    roots.push(root);
    const java = join(root, `java${delimiter}runtime`);
    const first = join(root, "first artifact.jar");
    const second = join(root, "第二.jar");
    await writeFile(java, "java-runtime", "utf8");
    await chmod(java, 0o700);
    await writeFile(first, "first", "utf8");
    await writeFile(second, "second", "utf8");
    const manifest = decodePinnedProductHostManifest(JSON.stringify({
      schemaVersion: 1,
      java: { path: java, sha256: sha256("java-runtime") },
      classpath: [
        { path: first, sha256: sha256("first") },
        { path: second, sha256: sha256("second") },
      ],
      mainClass: "io.github.ohyusu.longo.appserver.LongoAppServerMain",
      runtimeVersion: "openai-compatible-keyed-prefix-v1",
    }));

    const manifestPath = join(root, "manifest.json");
    await writeFile(manifestPath, JSON.stringify(manifest));
    expect(await readPinnedProductHostManifest(manifestPath)).toEqual(manifest);
    await writeFile(manifestPath, Buffer.alloc(1_048_577, 32));
    await expect(readPinnedProductHostManifest(manifestPath)).rejects.toThrow("byte limit");
    await verifyPinnedProductHostManifest(manifest);
    expect(pinnedProductHostCommand(manifest)).toEqual([
      java,
      "-Dlongo.runtime.version=openai-compatible-keyed-prefix-v1",
      "-cp",
      `${first}${delimiter}${second}`,
      "io.github.ohyusu.longo.appserver.LongoAppServerMain",
    ]);
    await writeFile(second, "changed", "utf8");
    await expect(verifyPinnedProductHostManifest(manifest)).rejects.toThrow("digest changed");
  });

  test("rejects classpath interpretation at both decode and direct command entry", () => {
    const root = join(tmpdir(), "compileflow-pinned-host-literal");
    const valid = decodePinnedProductHostManifest(JSON.stringify({
      schemaVersion: 1,
      java: { path: join(root, `java${delimiter}runtime`), sha256: "b".repeat(64) },
      classpath: [{ path: join(root, "literal.jar"), sha256: "a".repeat(64) }],
      mainClass: "io.github.ohyusu.longo.appserver.LongoAppServerMain",
      runtimeVersion: "fixture-v1",
    }));
    for (const path of [join(root, `entry${delimiter}injected.jar`), join(root, "*")]) {
      const invalid = { ...valid, classpath: [{ path, sha256: "a".repeat(64) }] };
      expect(() => decodePinnedProductHostManifest(JSON.stringify(invalid)))
        .toThrow("cannot be represented literally by Java -cp");
      expect(() => pinnedProductHostCommand(invalid))
        .toThrow("cannot be represented literally by Java -cp");
    }
    expect(pinnedProductHostCommand(valid)[0]).toBe(valid.java.path);
    expect(pinnedProductHostCommand(valid)[3]).toBe(valid.classpath[0]!.path);
  });

  test("rejects duplicate or extended manifest state", () => {
    const pinned = { path: "/tmp/a.jar", sha256: "a".repeat(64) };
    expect(() => decodePinnedProductHostManifest(JSON.stringify({
      schemaVersion: 1,
      java: { path: "/tmp/java", sha256: "b".repeat(64) },
      classpath: [pinned, pinned],
      mainClass: "io.github.ohyusu.longo.appserver.LongoAppServerMain",
      runtimeVersion: "fixture-v1",
    }))).toThrow("duplicate paths");
    expect(() => decodePinnedProductHostManifest(JSON.stringify({
      schemaVersion: 1,
      java: { path: "/tmp/java", sha256: "b".repeat(64) },
      classpath: [pinned],
      mainClass: "io.github.ohyusu.longo.appserver.LongoAppServerMain",
      runtimeVersion: "fixture-v1",
      credential: "must-not-be-here",
    }))).toThrow("invalid contract");
  });
});

function sha256(value: string): string {
  return createHash("sha256").update(value, "utf8").digest("hex");
}
