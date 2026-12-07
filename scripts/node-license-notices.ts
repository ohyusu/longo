import { createHash } from "node:crypto";
import { lstat, mkdir, readdir, realpath, writeFile } from "node:fs/promises";
import { dirname, isAbsolute, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";
import { readBuildFile } from "./read-build-file.js";

const projectRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const MAX_LICENSE_BYTES = 2 * 1024 * 1024;
const OWNED_PACKAGES = new Set(["@ohyusu/longo-app-client"]);
const LICENSE_NAME = /^(?:(?:licen[cs]es?|copying|notices?)(?:[._-].*)?|copyright(?:[-_ ]?notices?)?(?:[._-].*)?|third[-_ ]?party[-_ ]?(?:licen[cs]es?|notices?)(?:[-_ ]?text)?(?:[._-].*)?)$/iu;
const LICENSE_DIRECTORY = /^(?:(?:licen[cs]es?|notices?)|third[-_ ]?party[-_ ]?(?:licen[cs]es?|notices?))$/iu;

interface Package {
  name: string;
  version: string;
  license?: string;
  dependencies?: Record<string, string>;
  optionalDependencies?: Record<string, string>;
  peerDependencies?: Record<string, string>;
  peerDependenciesMeta?: Record<string, { optional?: boolean }>;
}

interface LicenseInput {
  name: string;
  bytes: Buffer;
  source: string;
  origin: string;
  sourceCommit?: string;
  sourceSha256?: string;
  extraction?: string;
  notice?: string;
}

interface OverrideFile {
  path: string;
  name: string;
  source: string;
  sha256: string;
  origin: string;
  sourceCommit?: string;
  sourceSha256?: string;
  extraction?: string;
  notice?: string;
}

interface Override {
  package: string;
  version: string;
  sourceCommit: string;
  declaredLicense: string;
  reason: string;
  files: OverrideFile[];
}

export interface NodeLicenseOptions {
  packageRoot: string;
  outputDirectory: string;
  label: string;
}

const digest = (data: Buffer) => createHash("sha256").update(data).digest("hex");

function within(root: string, path: string): boolean {
  const value = relative(root, path);
  return value === "" || (!isAbsolute(value) && value !== ".." && !value.startsWith(".." + sep));
}

function safeRelative(path: string): void {
  if (!path || isAbsolute(path) || path.includes("\\")
      || /[\u0000-\u001f\u007f]/u.test(path)
      || path.split("/").some((part) => !part || part === "." || part === "..")) {
    throw new Error("Unsafe license path: " + path);
  }
}

function edges(value: Package): { name: string; optional: boolean }[] {
  const result = new Map<string, boolean>();
  for (const name of Object.keys(value.dependencies ?? {})) result.set(name, false);
  for (const name of Object.keys(value.optionalDependencies ?? {})) result.set(name, true);
  for (const name of Object.keys(value.peerDependencies ?? {})) {
    if (!result.has(name)) result.set(name, value.peerDependenciesMeta?.[name]?.optional === true);
  }
  return [...result].sort(([a], [b]) => a.localeCompare(b)).map(([name, optional]) => ({ name, optional }));
}

async function packageAt(start: string, boundary: string, name: string): Promise<{ path: string; bytes: Buffer } | undefined> {
  if (!/^(?:@[a-z0-9_.-]+\/)?[a-z0-9_.-]+$/iu.test(name)) throw new Error("Invalid package name: " + name);
  for (let directory = start; within(boundary, directory); directory = dirname(directory)) {
    const candidate = join(directory, "node_modules", name, "package.json");
    const info = await lstat(candidate).catch((error: NodeJS.ErrnoException) => {
      if (error.code === "ENOENT") return undefined;
      throw error;
    });
    if (info !== undefined) {
      const canonical = await realpath(candidate);
      const ownedWorkspaceLink = info.isSymbolicLink() && OWNED_PACKAGES.has(name)
        && ["terminal", "web", "desktop"].some(client => directory === join(projectRoot, "product/clients", client))
        && canonical === join(directory, ".app-client", "package.json");
      const installedLink = info.isSymbolicLink() && canonical.includes(sep + "node_modules" + sep);
      if (!within(boundary, canonical) || !(info.isFile() || installedLink || ownedWorkspaceLink)) {
        throw new Error("Nonregular or uncontained dependency metadata: " + name);
      }
      const bytes = await readBuildFile(canonical);
      if (ownedWorkspaceLink && !bytes.equals(await readBuildFile(join(projectRoot, "product/clients/typescript/package.json")))) {
        throw new Error("App Client dependency metadata differs from its source");
      }
      if (await realpath(candidate) !== canonical) throw new Error("Dependency metadata changed: " + name);
      return { path: canonical, bytes };
    }
    if (directory === boundary) break;
  }
  return undefined;
}

async function actualLicenseFiles(packageDirectory: string): Promise<LicenseInput[]> {
  const result: LicenseInput[] = [];
  async function collect(directory: string, prefix: string, legalDirectory = false): Promise<void> {
    for (const entry of await readdir(directory, { withFileTypes: true })) {
      const logical = prefix + entry.name;
      if (entry.isDirectory() && (legalDirectory || (prefix === "" && LICENSE_DIRECTORY.test(entry.name)))) {
        await collect(join(directory, entry.name), logical + "/", true);
      } else if (legalDirectory || LICENSE_NAME.test(entry.name)) {
        safeRelative(logical);
        const selected = join(directory, entry.name);
        if (!entry.isFile()) {
          throw new Error("License input is not a contained regular file: " + logical);
        }
        const bytes = await readBuildFile(selected, MAX_LICENSE_BYTES);
        if (!bytes.length) throw new Error("Invalid license size: " + logical);
        result.push({ name: logical, bytes, source: "installed-package", origin: "installed-package-file" });
      }
    }
  }
  await collect(packageDirectory, "");
  return result.sort((a, b) => a.name.localeCompare(b.name));
}

async function supplementalLicenseFiles(value: Package, overrides: Override[]): Promise<LicenseInput[]> {
  if (OWNED_PACKAGES.has(value.name)) {
    return Promise.all(["LICENSE", "NOTICE"].map(async (name) => ({
      name, bytes: await readBuildFile(join(projectRoot, name)), source: "project-root/" + name, origin: "project-license-file",
    })));
  }
  const selected = overrides.find((entry) => entry.package === value.name && entry.version === value.version);
  if (selected === undefined) return [];
  if (selected.declaredLicense !== value.license) throw new Error("Pinned license declaration differs: " + value.name);
  return Promise.all(selected.files.map(async (entry) => {
    safeRelative(entry.path); safeRelative(entry.name);
    const path = join(projectRoot, entry.path);
    const canonical = await realpath(path);
    if (!(await lstat(path)).isFile() || !within(projectRoot, canonical)) {
      throw new Error("Invalid pinned license input: " + entry.path);
    }
    const bytes = await readBuildFile(canonical, MAX_LICENSE_BYTES);
    if (!bytes.length || digest(bytes) !== entry.sha256) {
      throw new Error("Pinned license bytes changed: " + entry.path);
    }
    if (!/^https:\/\//u.test(entry.source)) throw new Error("Pinned license source must be HTTPS");
    const origins = new Set(["upstream-license-file", "upstream-license-section",
      "upstream-license-declaration", "declared-license-supplement"]);
    const sourceCommit = entry.sourceCommit ?? selected.sourceCommit;
    if (!origins.has(entry.origin) || !/^[0-9a-f]{40}$/u.test(sourceCommit)
        || (entry.origin === "declared-license-supplement" && !entry.notice)) {
      throw new Error("Pinned licensing provenance is incomplete: " + entry.path);
    }
    return { name: entry.name, bytes, source: entry.source, origin: entry.origin, sourceCommit,
      ...(entry.sourceSha256 === undefined ? {} : { sourceSha256: entry.sourceSha256 }),
      ...(entry.extraction === undefined ? {} : { extraction: entry.extraction }),
      notice: entry.notice ?? selected.reason };
  }));
}

/** Retains licensing materials for the installed production dependency closure.
 * This conservative graph is not a claim that every package is present in a bundle.
 */
export async function collectNodeLicenseNotices(options: NodeLicenseOptions) {
  const packageRoot = await realpath(resolve(options.packageRoot));
  const output = resolve(options.outputDirectory);
  const resolutionBoundary = within(projectRoot, packageRoot) ? projectRoot : packageRoot;
  const rootBytes = await readBuildFile(join(packageRoot, "package.json"));
  const rootPackage = JSON.parse(rootBytes.toString("utf8")) as Package;
  const overrideDocument = JSON.parse((await readBuildFile(join(projectRoot, "packaging/licenses/node-overrides.json"))).toString("utf8"));
  if (overrideDocument.schema !== "longo.node-license-overrides/1" || !Array.isArray(overrideDocument.overrides)) {
    throw new Error("Invalid pinned license override manifest");
  }
  const overrides = overrideDocument.overrides as Override[];
  const queue = edges(rootPackage).map((edge) => ({ ...edge, directory: packageRoot, parent: rootPackage.name }));
  const visited = new Set<string>();
  const missingOptional: { package: string; parent: string }[] = [];
  const packages: { identity: string; value: Package; metadataSha256: string; files: LicenseInput[] }[] = [];
  while (queue.length > 0) {
    if (visited.size > 2_000) throw new Error("Dependency license graph exceeds its bound");
    const edge = queue.shift()!;
    const metadata = await packageAt(edge.directory, resolutionBoundary, edge.name);
    if (metadata === undefined) {
      if (!edge.optional) throw new Error("Required dependency is not installed: " + edge.name);
      missingOptional.push({ package: edge.name, parent: edge.parent });
      continue;
    }
    if (visited.has(metadata.path)) continue;
    visited.add(metadata.path);
    const bytes = metadata.bytes;
    const value = JSON.parse(bytes.toString("utf8")) as Package;
    if (value.name !== edge.name || !/^[0-9A-Za-z][0-9A-Za-z.+_-]*$/u.test(value.version)) {
      throw new Error("Installed dependency identity differs: " + edge.name);
    }
    const directory = dirname(metadata.path);
    let files = await actualLicenseFiles(directory);
    if (files.length === 0) files = await supplementalLicenseFiles(value, overrides);
    if (files.length === 0) throw new Error("No actual license text for " + value.name + "@" + value.version);
    const identity = value.name + "@" + value.version;
    const previous = packages.find((entry) => entry.identity === identity);
    if (previous !== undefined) {
      const signature = (entries: LicenseInput[]) => JSON.stringify(entries.map((entry) => [entry.name, digest(entry.bytes)]));
      if (signature(previous.files) !== signature(files)) throw new Error("Conflicting license copies for " + identity);
    } else {
      packages.push({ identity, value, metadataSha256: digest(bytes), files });
    }
    for (const child of edges(value)) queue.push({ ...child, directory, parent: identity });
  }
  packages.sort((a, b) => a.identity.localeCompare(b.identity));
  const components = packages.map((entry) => ({
    name: entry.value.name, version: entry.value.version,
    declaredLicense: entry.value.license ?? null, packageJsonSha256: entry.metadataSha256,
    files: entry.files.map((file) => ({
      path: "licenses/" + encodeURIComponent(entry.identity) + "/" + file.name,
      sha256: digest(file.bytes), source: file.source, origin: file.origin,
      sourceCommit: file.sourceCommit, sourceSha256: file.sourceSha256,
      extraction: file.extraction, notice: file.notice,
    })),
  }));
  const inventory = {
    schema: "longo.node-license-notices/1",
    scope: "installed-production-dependency-closure; conservative, not a bundler inclusion proof",
    package: { name: rootPackage.name, version: rootPackage.version, packageJsonSha256: digest(rootBytes) },
    components,
    optionalNotInstalled: missingOptional.sort((a, b) => (a.parent + a.package).localeCompare(b.parent + b.package)),
  };
  // Claim a new directory only after every required package and license has passed.
  await mkdir(output);
  for (let index = 0; index < packages.length; index++) {
    for (let fileIndex = 0; fileIndex < packages[index]!.files.length; fileIndex++) {
      const destination = join(output, components[index]!.files[fileIndex]!.path);
      await mkdir(dirname(destination), { recursive: true });
      await writeFile(destination, packages[index]!.files[fileIndex]!.bytes, { flag: "wx" });
    }
  }
  await writeFile(join(output, "inventory.json"), JSON.stringify(inventory, null, 2) + "\n", { flag: "wx" });
  const lines = [
    options.label, "",
    "Licensing materials for the installed production dependency closure.",
    "Original upstream text and explicit declaration-based supplements are distinguished in inventory.json.",
    "Optional peers may be included conservatively; this inventory is not proof of bundle inclusion.",
    "Native dependency notices supplied in a package are retained alongside its primary license.",
    "The Bun, Electron and Java runtimes require their own upstream license materials.", "",
    ...components.flatMap((component) => [
      component.name + "@" + component.version + " (" + (component.declaredLicense ?? "see actual text") + ")",
      ...component.files.flatMap((file) => [
        "  " + file.path + "  SHA-256 " + file.sha256,
        "    Origin: " + file.origin + "; source: " + file.source,
        ...(file.notice ? ["    " + file.notice] : []),
      ]), "",
    ]),
  ];
  await writeFile(join(output, "NOTICE.txt"), lines.join("\n"), { flag: "wx" });
  return inventory;
}

if (import.meta.main) {
  const [packageRoot, outputDirectory, label = "Third-party dependency notices"] = process.argv.slice(2);
  if (packageRoot === undefined || outputDirectory === undefined || process.argv.length > 5) {
    throw new Error("Usage: bun scripts/node-license-notices.ts <package-root> <new-output-directory> [label]");
  }
  const result = await collectNodeLicenseNotices({ packageRoot, outputDirectory, label });
  process.stdout.write("Retained licensing materials for " + result.components.length + " dependency identities.\n");
}
