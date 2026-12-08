import { lstat, readdir, realpath, stat } from "node:fs/promises";
import { join } from "node:path";
import { readBuildFile } from "../../scripts/read-build-file.js";

/**
 * Verify the whole installed runtime and declaration graph, not merely its exports.
 * Bun may install local packages as regular files or links into the exact local
 * snapshot. Neither links to another snapshot nor stale shared chunks are valid.
 */
export async function verifyInstalledAppClient(consumer: string, packageName: string): Promise<void> {
  const owner = await realpath(consumer);
  const expected = join(owner, ".app-client");
  if (await realpath(expected) !== expected || !(await lstat(expected)).isDirectory()) {
    throw new Error("App Client snapshot must be a consumer-owned directory");
  }
  const installed = join(owner, "node_modules", packageName);
  const installedRoot = await realpath(installed);
  if (installedRoot !== installed && installedRoot !== expected) {
    throw new Error("Installed App Client resolves outside its consumer snapshot");
  }

  async function verify(relative: string): Promise<void> {
    const source = join(expected, relative);
    const target = join(installedRoot, relative);
    const canonical = await realpath(target);
    if (canonical !== source && canonical !== target) {
      throw new Error("Installed App Client path escapes its snapshot: " + relative);
    }
    const expectedInfo = await lstat(source);
    const actualInfo = await stat(canonical);
    if (expectedInfo.isDirectory() && actualInfo.isDirectory()) {
      const names = (await readdir(source)).sort();
      const actual = (await readdir(canonical)).sort();
      if (names.length !== actual.length || names.some((name, index) => name !== actual[index])) {
        throw new Error("Installed App Client directory differs from snapshot: " + relative);
      }
      for (const name of names) await verify(join(relative, name));
    } else if (expectedInfo.isFile() && actualInfo.isFile()) {
      if (!(await readBuildFile(source)).equals(await readBuildFile(canonical))) {
        throw new Error("Installed App Client file differs from snapshot: " + relative);
      }
    } else {
      throw new Error("Installed App Client file type differs from snapshot: " + relative);
    }
    if (await realpath(target) !== canonical) throw new Error("Installed App Client path changed: " + relative);
  }

  await verify("package.json");
  await verify("README.md");
  await verify("README.zh.md");
  await verify("dist");
}
