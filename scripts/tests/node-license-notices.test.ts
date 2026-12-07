import { afterEach, describe, expect, test } from "bun:test";
import { mkdtemp, mkdir, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { collectNodeLicenseNotices } from "../node-license-notices.ts";

const roots: string[] = [];
afterEach(async () => {
  for (const root of roots.splice(0)) await rm(root, { recursive: true, force: true });
});
async function fixture() {
  const root = await mkdtemp(join(tmpdir(), "longo-license-contract-"));
  roots.push(root);
  const app = join(root, "app");
  await mkdir(join(app, "node_modules"), { recursive: true });
  return { root, app, output: join(root, "notices") };
}
async function metadata(path: string, value: object) {
  await mkdir(path, { recursive: true });
  await writeFile(join(path, "package.json"), JSON.stringify(value));
}

describe("actual dependency license retention", () => {
  test("keeps every native notice and private paths out of the public inventory", async () => {
    const { root, app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    const dep = join(app, "node_modules/a");
    await metadata(dep, { name: "a", version: "1.0.0", license: "MIT",
      optionalDependencies: { "not-installed-on-this-platform": "1" } });
    const license = "SYNTHETIC license bytes\n";
    const notice = "SYNTHETIC native component notice\n";
    await writeFile(join(dep, "LICENSE"), license);
    await writeFile(join(dep, "LICENSE-NATIVE"), notice);
    const result = await collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" });
    expect(result.components).toHaveLength(1);
    expect(result.components[0]!.files).toHaveLength(2);
    expect(result.optionalNotInstalled).toEqual([{ package: "not-installed-on-this-platform", parent: "a@1.0.0" }]);
    for (const file of result.components[0]!.files) {
      expect(await readFile(join(output, file.path), "utf8")).toBe(file.path.endsWith("LICENSE-NATIVE") ? notice : license);
    }
    expect(await readFile(join(output, "inventory.json"), "utf8")).not.toContain(root);
  });

  test("retains real TypeScript and tslib notice names without matching ordinary source", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    const dep = join(app, "node_modules/a");
    await metadata(dep, { name: "a", version: "1.0.0", license: "MIT" });
    const expected = ["LICENSE", "ThirdPartyNoticeText.txt", "CopyrightNotice.txt", "ThirdPartyNotices.txt",
      "THIRD-PARTY-NOTICES.md", "THIRD_PARTY_NOTICES", "licenses/BSD-3-Clause.txt", "licenses/nested/component.txt"];
    for (const name of expected) {
      await mkdir(join(dep, name, ".."), { recursive: true });
      await writeFile(join(dep, name), "SYNTHETIC notice " + name);
    }
    await writeFile(join(dep, "docNoticeRole.js"), "SYNTHETIC ordinary source");
    const result = await collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" });
    const paths = result.components[0]!.files.map((file) => file.path.split("/").slice(2).join("/"));
    expect(paths.sort()).toEqual(expected.sort());
    expect(paths).not.toContain("docNoticeRole.js");
  });

  test("accepts a license at its byte limit and rejects an oversized input before publication", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    const dep = join(app, "node_modules/a");
    await metadata(dep, { name: "a", version: "1.0.0", license: "MIT" });
    const limit = 2 * 1024 * 1024;
    await writeFile(join(dep, "LICENSE"), Buffer.alloc(limit + 1, 65));
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" }))
      .rejects.toThrow("byte limit");
    expect(await Bun.file(join(output, "inventory.json")).exists()).toBe(false);
    const admitted = Buffer.alloc(limit, 66);
    await writeFile(join(dep, "LICENSE"), admitted);
    const result = await collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" });
    expect((await readFile(join(output, result.components[0]!.files[0]!.path))).equals(admitted)).toBe(true);
  });

  test("SPDX metadata alone never passes missing actual license text", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    await metadata(join(app, "node_modules/a"), { name: "a", version: "1.0.0", license: "MIT" });
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" }))
      .rejects.toThrow("No actual license text");
    expect(await Bun.file(join(output, "inventory.json")).exists()).toBe(false);
  });

  test("a missing required dependency fails before creating an output", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" }))
      .rejects.toThrow("Required dependency is not installed");
    expect(await Bun.file(join(output, "inventory.json")).exists()).toBe(false);
  });

  test("package license links cannot copy arbitrary host files", async () => {
    const { root, app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    const dep = join(app, "node_modules/a");
    await metadata(dep, { name: "a", version: "1.0.0", license: "MIT" });
    await writeFile(join(root, "private.txt"), "SYNTHETIC private bytes");
    await symlink(join(root, "private.txt"), join(dep, "LICENSE"));
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" }))
      .rejects.toThrow("contained regular file");
    expect(await Bun.file(join(output, "inventory.json")).exists()).toBe(false);
  });

  test("linked package metadata uses its contained canonical dependency directory", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    const installed = join(app, "node_modules/.store/a");
    await metadata(installed, { name: "a", version: "1.0.0", license: "MIT", dependencies: { b: "1" } });
    await writeFile(join(installed, "LICENSE"), "SYNTHETIC A license");
    await mkdir(join(app, "node_modules/a"));
    await symlink(join(installed, "package.json"), join(app, "node_modules/a/package.json"));
    const child = join(installed, "node_modules/b");
    await metadata(child, { name: "b", version: "1.0.0", license: "MIT" });
    await writeFile(join(child, "LICENSE"), "SYNTHETIC B license");
    const result = await collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" });
    expect(result.components.map((value) => value.name)).toEqual(["a", "b"]);
  });

  test("linked metadata cannot lead the license collector outside the dependency tree", async () => {
    const { root, app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { a: "1" } });
    const outside = join(root, "private/node_modules/a");
    await metadata(outside, { name: "a", version: "1.0.0", license: "MIT" });
    await writeFile(join(outside, "LICENSE"), "SYNTHETIC private bytes");
    await mkdir(join(app, "node_modules/a"));
    await symlink(join(outside, "package.json"), join(app, "node_modules/a/package.json"));
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" }))
      .rejects.toThrow("uncontained dependency metadata");
    expect(await Bun.file(join(output, "inventory.json")).exists()).toBe(false);
  });

  test("an existing output is not overwritten", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: {} });
    await mkdir(output);
    await writeFile(join(output, "owner.txt"), "original");
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" })).rejects.toThrow();
    expect(await readFile(join(output, "owner.txt"), "utf8")).toBe("original");
  });

  test("explicit MIT supplements retain provenance without inventing an upstream license", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { "lazy-val": "1.0.5" } });
    await metadata(join(app, "node_modules/lazy-val"), { name: "lazy-val", version: "1.0.5", license: "MIT" });
    const result = await collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" });
    const files = result.components[0]!.files;
    expect(files.map((file) => file.origin)).toEqual(["upstream-license-declaration", "declared-license-supplement"]);
    const declaration = JSON.parse(await readFile(join(output, files[0]!.path), "utf8"));
    expect(declaration.name).toBe("lazy-val");
    expect(declaration.version).toBe("1.0.5");
    expect(declaration.license).toBe("MIT");
    expect(await readFile(join(output, files[1]!.path), "utf8")).toContain("<copyright holders>");
    expect(files[1]!.notice).toContain("not an upstream lazy-val LICENSE file");
    expect(await readFile(join(output, "NOTICE.txt"), "utf8")).toContain("no copyright holder is inferred");
  });

  test("a changed declaration cannot reuse a pinned missing-license override", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { "lazy-val": "1.0.5" } });
    await metadata(join(app, "node_modules/lazy-val"), { name: "lazy-val", version: "1.0.5", license: "UNKNOWN" });
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" }))
      .rejects.toThrow("Pinned license declaration differs");
    expect(await Bun.file(join(output, "inventory.json")).exists()).toBe(false);
  });

  test("a different version cannot reuse a pinned missing-license override", async () => {
    const { app, output } = await fixture();
    await metadata(app, { name: "fixture", version: "1", dependencies: { "react-devtools-core": "999" } });
    await metadata(join(app, "node_modules/react-devtools-core"), { name: "react-devtools-core", version: "999.0.0", license: "MIT" });
    await expect(collectNodeLicenseNotices({ packageRoot: app, outputDirectory: output, label: "Fixture" }))
      .rejects.toThrow("No actual license text");
  });
});
