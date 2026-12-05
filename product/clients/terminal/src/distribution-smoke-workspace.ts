import { readFile, readdir, stat } from "node:fs/promises";
import { createHash } from "node:crypto";
import { join } from "node:path";

/** Filesystem setup and exact retained-package evidence for distribution smoke. */
export function initializeGitWorkspace(directory: string): void {
  for (const args of [
    ["init", "-q"],
    ["config", "user.name", "Longo Distribution Gate"],
    ["config", "user.email", "distribution-gate@invalid.example"],
    [
      "add",
      "README.md",
      "AGENTS.md",
      "src/Calculator.java",
      "test/CalculatorTest.java",
    ],
    ["commit", "-q", "-m", "baseline"],
  ]) {
    const result = Bun.spawnSync(["/usr/bin/git", ...args], {
      cwd: directory,
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
      env: { PATH: "/usr/bin:/bin" },
    });
    if (result.exitCode !== 0) {
      throw new Error(
        `Could not create distribution smoke Git workspace: ${result.stderr.toString()}`,
      );
    }
  }
}

export async function readFilesRecursively(directory: string): Promise<string[]> {
  const contents: string[] = [];
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) {
      contents.push(...await readFilesRecursively(path));
    } else if (entry.isFile()) {
      contents.push(await readFile(path, "utf8"));
    }
  }
  return contents;
}

export async function directoryDigest(directory: string): Promise<string> {
  const digest = createHash("sha256");
  await updateDirectoryDigest(digest, directory, "");
  return digest.digest("hex");
}

export async function currentSessionPackageDirectory(
  root: string,
  sessionId: string,
): Promise<string> {
  const catalog = await currentCatalogDirectory(root);
  const path = join(catalog, "sessions", sha256(sessionId));
  if (!(await stat(path)).isDirectory()) {
    throw new Error(`Packaged Session directory was not a directory: ${path}`);
  }
  return path;
}

export async function currentCatalogDirectory(root: string): Promise<string> {
  const catalogs = (await readdir(root, { withFileTypes: true }))
    .filter((entry) => entry.isDirectory() && /^catalog-v\d+$/u.test(entry.name))
    .map((entry) => entry.name);
  if (catalogs.length !== 1) {
    throw new Error(
      `Fresh packaged Session state exposed ${catalogs.length} catalog roots: ${JSON.stringify(catalogs)}`,
    );
  }
  return join(root, catalogs[0]!);
}

export async function updateDirectoryDigest(
  digest: ReturnType<typeof createHash>,
  directory: string,
  relativeDirectory: string,
): Promise<void> {
  const entries = await readdir(directory, { withFileTypes: true });
  entries.sort((left, right) => left.name.localeCompare(right.name));
  for (const entry of entries) {
    const relative = relativeDirectory.length === 0
      ? entry.name
      : `${relativeDirectory}/${entry.name}`;
    const path = join(directory, entry.name);
    if (entry.isDirectory()) {
      digest.update(`D\0${relative}\0`);
      await updateDirectoryDigest(digest, path, relative);
    } else if (entry.isFile()) {
      digest.update(`F\0${relative}\0`);
      digest.update(await readFile(path));
    } else {
      throw new Error(`Session package contains an unexpected entry: ${relative}`);
    }
  }
}

export function sha256(value: string): string {
  return createHash("sha256").update(value, "utf8").digest("hex");
}
