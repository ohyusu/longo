import { readFile, readdir, realpath } from "node:fs/promises";
import { join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const desktopRoot = fileURLToPath(new URL("../", import.meta.url));
const nodeModules = join(desktopRoot, "node_modules");
const violations: string[] = [];
const visited = new Set<string>();
const manifest = JSON.parse(await readFile(join(desktopRoot, "package.json"), "utf8")) as PackageManifest;

for (const dependency of Object.keys(manifest.dependencies ?? {})) {
  await inspectPackage(dependency, nodeModules);
}

if (violations.length > 0) {
  console.error("Native Node addons are prohibited in the Longo Electron shell:");
  for (const violation of violations.sort()) console.error(`- ${violation}`);
  console.error("Move the capability into the Java Product Host or document and test its separate runtime boundary.");
  process.exit(1);
}

interface PackageManifest {
  readonly dependencies?: Readonly<Record<string, string>>;
  readonly optionalDependencies?: Readonly<Record<string, string>>;
}

async function inspectPackage(packageName: string, parentModules: string): Promise<void> {
  const packageRoot = await realpath(join(parentModules, packageName));
  if (visited.has(packageRoot)) return;
  visited.add(packageRoot);
  await inspectFiles(packageRoot);

  const dependencyManifest = JSON.parse(
    await readFile(join(packageRoot, "package.json"), "utf8"),
  ) as PackageManifest;
  const dependencies = {
    ...dependencyManifest.dependencies,
    ...dependencyManifest.optionalDependencies,
  };
  for (const dependency of Object.keys(dependencies)) {
    const nestedModules = join(packageRoot, "node_modules");
    try {
      await inspectPackage(dependency, nestedModules);
    } catch {
      await inspectPackage(dependency, nodeModules);
    }
  }
}

async function inspectFiles(directory: string): Promise<void> {
  let entries;
  try {
    entries = await readdir(directory, { withFileTypes: true });
  } catch {
    return;
  }
  for (const entry of entries) {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) {
      if (entry.name !== "node_modules") await inspectFiles(path);
    } else if (entry.isFile() && entry.name.endsWith(".node")) {
      violations.push(relative(desktopRoot, path));
    }
  }
}
