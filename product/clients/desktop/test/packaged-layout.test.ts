import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { join } from "node:path";
import { packagedLayout } from "../scripts/packaged-layout.js";

describe("packaged Desktop layout", () => {
  const cases: readonly (readonly [NodeJS.Platform, "x64" | "arm64", string])[] = [
    ["darwin", "x64", "mac/Longo Code.app/Contents/Resources"],
    ["darwin", "arm64", "mac-arm64/Longo Code.app/Contents/Resources"],
    ["win32", "x64", "win-unpacked/resources"],
    ["win32", "arm64", "win-arm64-unpacked/resources"],
    ["linux", "x64", "linux-unpacked/resources"],
    ["linux", "arm64", "linux-arm64-unpacked/resources"],
  ];
  for (const [platform, arch, suffix] of cases) {
    test(`resolves ${platform} ${arch} without assuming x64`, () => {
      assert.equal(packagedLayout("/desktop", platform, arch).resourcesRoot,
        join("/desktop/release", suffix));
    });
  }

  test("rejects an unreviewed package architecture", () => {
    assert.throws(() => packagedLayout("/desktop", "linux", "riscv64"),
      /Unsupported Desktop package architecture/u);
  });
});
