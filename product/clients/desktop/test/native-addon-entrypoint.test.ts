import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { copyFile, mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

test("native-addon packaging entrypoint resolves a real directory containing spaces and Unicode", async () => {
  const root = await mkdtemp(join(tmpdir(), "longo 打包 "));
  try {
    await mkdir(join(root, "scripts"));
    const script = join(root, "scripts", "check-no-native-addons.ts");
    await copyFile(new URL("../scripts/check-no-native-addons.ts", import.meta.url), script);
    await writeFile(join(root, "package.json"), JSON.stringify({ dependencies: {} }));
    let child = spawnSync(process.execPath, [script], { encoding: "utf8" });
    assert.equal(child.status, 0, child.stderr);
    await mkdir(join(root, "node_modules", "fixture-addon"), { recursive: true });
    await writeFile(join(root, "package.json"), JSON.stringify({ dependencies: { "fixture-addon": "1" } }));
    await writeFile(join(root, "node_modules", "fixture-addon", "package.json"), "{}");
    await writeFile(join(root, "node_modules", "fixture-addon", "fixture.node"), "fixture");
    child = spawnSync(process.execPath, [script], { encoding: "utf8" });
    assert.equal(child.status, 1);
    assert.match(child.stderr, /fixture\.node/u);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});
