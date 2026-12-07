import { createHash } from "node:crypto";
import { lstat, mkdir, realpath, writeFile } from "node:fs/promises";
import { dirname, isAbsolute, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";
import { readBuildFile } from "./read-build-file.js";

const projectRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const sourceManifest = join(projectRoot, "packaging/licenses/bun-1.3.14/sources.json");

interface RuntimeFile {
  path: string;
  name: string;
  origin: string;
  source: string;
  sha256: string;
  notice?: string;
  component?: string;
}

function safeRelative(path: string): boolean {
  return typeof path === "string" && /^[a-zA-Z0-9][a-zA-Z0-9._/+-]*$/u.test(path)
    && !path.split("/").some(part => part === "" || part === "." || part === "..");
}

/** Retain the exact compiler runtime's upstream notices and source identity. */
export async function retainBunRuntimeNotices(outputDirectory: string) {
  const sourceBytes = await readBuildFile(sourceManifest);
  const manifest = JSON.parse(sourceBytes.toString("utf8"));
  if (manifest.schema !== "longo.bun-runtime-notices/1"
      || manifest.runtime?.version !== Bun.version || manifest.runtime?.revision !== Bun.revision
      || !Array.isArray(manifest.files) || manifest.files.length === 0) {
    throw new Error("Bun runtime identity does not match the pinned license materials");
  }
  const names = new Set<string>();
  const inputs: { file: RuntimeFile; bytes: Buffer }[] = [];
  for (const file of manifest.files as RuntimeFile[]) {
    if (!safeRelative(file.path) || !file.path.startsWith("packaging/licenses/")
        || !safeRelative(file.name) || names.has(file.name)
        || !/^https:\/\//u.test(file.source) || !file.origin) {
      throw new Error("Unsafe Bun runtime licensing input");
    }
    names.add(file.name);
    const path = join(projectRoot, file.path);
    const canonical = await realpath(path);
    const contained = relative(projectRoot, canonical);
    if (!(await lstat(path)).isFile() || isAbsolute(contained) || contained === ".." || contained.startsWith(".." + sep)) {
      throw new Error("Bun runtime license must be a contained regular file");
    }
    const bytes = await readBuildFile(canonical);
    if (!bytes.length || createHash("sha256").update(bytes).digest("hex") !== file.sha256) {
      throw new Error("Pinned Bun runtime licensing bytes changed: " + file.name);
    }
    inputs.push({ file, bytes });
  }
  if (!Array.isArray(manifest.nativeComponents) || manifest.nativeComponents.length === 0) {
    throw new Error("Pinned native component inventory is missing");
  }
  const componentIds = new Set<string>();
  for (const component of manifest.nativeComponents) {
    if (typeof component.id !== "string" || componentIds.has(component.id)
        || !/^[0-9a-f]{40}$/u.test(component.sourceRevision)
        || !Array.isArray(component.materials) || component.materials.length === 0) {
      throw new Error("Pinned native component provenance is incomplete");
    }
    componentIds.add(component.id);
    const declared = inputs.filter(input => input.file.component === component.id).map(input => input.file.name).sort();
    if (JSON.stringify(declared) !== JSON.stringify([...component.materials].sort())) {
      throw new Error("Native component licensing inventory differs: " + component.id);
    }
  }
  if (inputs.some(input => input.file.component !== undefined && !componentIds.has(input.file.component))) {
    throw new Error("Licensing material refers to an undeclared native component");
  }
  const output = resolve(outputDirectory);
  await mkdir(output);
  for (const input of inputs) {
    const destination = join(output, input.file.name);
    await mkdir(dirname(destination), { recursive: true });
    await writeFile(destination, input.bytes, { flag: "wx" });
  }
  await writeFile(join(output, "sources.json"), sourceBytes, { flag: "wx" });
  return manifest;
}

if (import.meta.main) {
  const output = process.argv[2];
  if (output === undefined || process.argv.length !== 3) {
    throw new Error("Usage: bun scripts/bun-runtime-notices.ts <new-output-directory>");
  }
  await retainBunRuntimeNotices(output);
  process.stdout.write("Retained pinned Bun runtime notices and source identity.\n");
}
