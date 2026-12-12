import { createHash } from "node:crypto";
import { cp, lstat, mkdir, mkdtemp, readdir, rename, rm, writeFile } from "node:fs/promises";
import { basename, dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { MAX_BUFFERED_BUILD_FILE_BYTES, readBuildFile } from "../../scripts/read-build-file.js";
import { verifyInstalledAppClient } from "./app-client-package.js";

const clients = dirname(fileURLToPath(import.meta.url));
const consumer = resolve(process.cwd());
const packageName = "@ohyusu/longo-app-client";
const sdk = join(clients, "typescript");
const cacheRoot = join(clients, ".app-client-cache");
const output = join(consumer, ".app-client");

if (dirname(consumer) !== clients || !["terminal", "web", "desktop"].includes(basename(consumer))) {
  throw new Error("Run prepare:client from a Longo product client");
}
const consumerManifest = JSON.parse((await readBuildFile(join(consumer, "package.json"))).toString("utf8"));
if (consumerManifest.dependencies?.[packageName] !== "file:./.app-client") {
  throw new Error("The product client must consume its own App Client package snapshot");
}

type Input = { readonly path: string; readonly bytes: Buffer };
// Bound the entire in-memory snapshot as well as each individual file. The SDK
// is a small source/declaration package, never a container for runtime binaries.
const MAX_SNAPSHOT_ENTRIES = 2048;
const MAX_SNAPSHOT_BYTES = 64 * 1024 * 1024;
const hash = (bytes: Uint8Array | string): string => createHash("sha256").update(bytes).digest("hex");
async function regularFiles(directory: string): Promise<string[]> {
  const files: string[] = [];
  let visited = 0;
  async function walk(path: string): Promise<void> {
    if (++visited > MAX_SNAPSHOT_ENTRIES) throw new Error("App Client snapshot exceeds its entry budget");
    const info = await lstat(path);
    if (info.isSymbolicLink()) throw new Error("Unexpected symlink in App Client inputs: " + path);
    if (info.isDirectory()) {
      for (const name of (await readdir(path)).sort()) await walk(join(path, name));
    } else if (info.isFile()) files.push(path);
    else throw new Error("Unexpected nonregular App Client input: " + path);
  }
  await walk(directory);
  return files;
}
async function readSnapshotInputs(root: string, files: readonly string[]): Promise<Input[]> {
  if (files.length > MAX_SNAPSHOT_ENTRIES) throw new Error("App Client snapshot exceeds its entry budget");
  const entries: Input[] = [];
  let remaining = MAX_SNAPSHOT_BYTES;
  // Each read is admitted against the remaining aggregate budget before allocation.
  // Concurrent reads against a shared remaining counter would over-admit.
  for (const file of files) {
    const bytes = await readBuildFile(file, Math.min(MAX_BUFFERED_BUILD_FILE_BYTES, remaining));
    remaining -= bytes.length;
    entries.push({ path: relative(root, file), bytes });
  }
  return entries;
}

async function inputs(): Promise<Input[]> {
  const files = [
    ...["package.json", "bun.lock", "tsconfig.json", "tsconfig.build.json", "README.md", "README.zh.md"].map(name => join(sdk, name)),
    ...await regularFiles(join(sdk, "src")),
    ...await regularFiles(join(clients, "protocol/generated")),
  ].sort();
  return readSnapshotInputs(clients, files);
}
const inputKey = (entries: readonly Input[]): string => hash(JSON.stringify(entries.map(entry =>
  [entry.path.replaceAll("\\", "/"), entry.bytes.length, hash(entry.bytes)])));
async function artifactKey(directory: string): Promise<string> {
  const files = await regularFiles(directory);
  return inputKey(await readSnapshotInputs(directory, files.filter(p => p !== join(directory, ".snapshot.json"))));
}
async function validSnapshot(directory: string, key: string): Promise<boolean> {
  try {
    const info = await lstat(directory);
    if (!info.isDirectory() || info.isSymbolicLink()) return false;
    const stamp = JSON.parse((await readBuildFile(join(directory, ".snapshot.json"))).toString("utf8"));
    return stamp?.source === key && stamp.artifact === await artifactKey(directory);
  } catch (error) {
    if (error instanceof SyntaxError || (error as NodeJS.ErrnoException).code === "ENOENT") return false;
    throw error;
  }
}
async function acquireLock(lock: string): Promise<void> {
  const deadline = Date.now() + 120_000;
  while (true) {
    try { await mkdir(lock); break; }
    catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "EEXIST" || Date.now() >= deadline) {
        throw new Error("App Client preparation lock is busy; check that no preparation is running: " + lock, { cause: error });
      }
      await Bun.sleep(100);
    }
  }
}
async function run(args: string[], cwd: string): Promise<void> {
  const child = Bun.spawn([process.execPath, ...args], { cwd, stdin: "ignore", stdout: "inherit", stderr: "inherit" });
  const code = await child.exited;
  if (code !== 0) throw new Error("App Client preparation command failed (" + code + "): " + args.join(" "));
}
const install = ["install", "--frozen-lockfile", "--ignore-scripts", "--registry=https://registry.npmjs.org"];
const captured = await inputs();
const sdkManifest = captured.find(entry => entry.path === join("typescript", "package.json"))!;
const manifest = JSON.parse(sdkManifest.bytes.toString("utf8"));
if (manifest.name !== packageName || manifest.packageManager !== "bun@" + Bun.version) {
  throw new Error("Use the pinned App Client package and Bun version: " + manifest.packageManager);
}
const capturedKey = inputKey(captured);
const preparationSources = [fileURLToPath(import.meta.url), join(clients, "app-client-package.ts"),
  resolve(clients, "../../scripts/read-build-file.ts")];
const preparationHashes = await Promise.all(preparationSources.map(async path => hash(await readBuildFile(path))));
const source = hash(JSON.stringify([capturedKey, ...preparationHashes, Bun.version, process.platform, process.arch]));
await mkdir(cacheRoot, { recursive: true });
const snapshot = join(cacheRoot, source);
if (!await validSnapshot(snapshot, source)) {
  // Build in a private checkout. Other clients may read their existing artifacts
  // throughout this build, including while the SDK's normal build clears dist.
  const staging = await mkdtemp(join(cacheRoot, ".build-"));
  try {
    for (const entry of captured) {
      const path = join(staging, entry.path);
      await mkdir(dirname(path), { recursive: true });
      await writeFile(path, entry.bytes);
    }
    const buildRoot = join(staging, "typescript");
    await run(install, buildRoot);
    await run(["run", "build"], buildRoot);
    if (capturedKey !== inputKey(await inputs())) {
      throw new Error("App Client source changed during preparation; retry with a fixed source");
    }
    const artifact = join(staging, "package");
    await mkdir(artifact);
    await cp(join(buildRoot, "dist"), join(artifact, "dist"), { recursive: true });
    for (const name of ["package.json", "README.md", "README.zh.md"]) await cp(join(buildRoot, name), join(artifact, name));
    const builtManifest = JSON.parse((await readBuildFile(join(artifact, "package.json"))).toString("utf8"));
    for (const conditions of Object.values(builtManifest.exports) as Record<string, string>[]) {
      for (const entry of Object.values(conditions)) {
        if (!entry.startsWith("./dist/") || entry.split("/").includes("..")
            || !(await lstat(join(artifact, entry))).isFile()) {
          throw new Error("Invalid built App Client export: " + entry);
        }
      }
    }
    await writeFile(join(artifact, ".snapshot.json"), JSON.stringify({ source, artifact: await artifactKey(artifact) }) + "\n");
    // Re-check under a per-source publication lock. An invalid non-empty
    // snapshot cannot be replaced by rename alone, and another builder may
    // already have repaired it while this package was being built.
    const publishLock = snapshot + ".publish.lock";
    await acquireLock(publishLock);
    try {
      if (!await validSnapshot(snapshot, source)) {
        if (!await validSnapshot(artifact, source)) throw new Error("Invalid staged App Client snapshot");
        try { await rename(snapshot, join(staging, "damaged")); }
        catch (error) { if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error; }
        await rename(artifact, snapshot);
      }
    } finally {
      await rm(publishLock, { recursive: true, force: true });
    }
    console.log("App Client snapshot ready: " + source);
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
} else {
  console.log("App Client snapshot reused: " + source);
}
if (!await validSnapshot(snapshot, source)) throw new Error("Invalid App Client cache snapshot");
if (capturedKey !== inputKey(await inputs())) throw new Error("App Client source changed before installation");

// Different consumers never share an installed package directory. Serialize
// preparations of the same consumer, and fail rather than steal an active lock.
const lock = join(consumer, ".app-client-prepare.lock");
await acquireLock(lock);
try {
  // A preparation may have waited behind another consumer operation. Do not
  // replace a newer installation with a snapshot of now-obsolete source.
  if (capturedKey !== inputKey(await inputs())) throw new Error("App Client source changed while acquiring preparation lock");
  if (!await validSnapshot(output, source)) {
    const staging = await mkdtemp(join(consumer, ".app-client-stage-"));
    const next = join(staging, "package");
    const previous = join(staging, "previous");
    let movedPrevious = false;
    let preserveStaging = false;
    try {
      await cp(snapshot, next, { recursive: true });
      if (!await validSnapshot(next, source)) throw new Error("App Client copy is incomplete");
      try { await rename(output, previous); movedPrevious = true; }
      catch (error) { if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error; }
      try { await rename(next, output); }
      catch (error) {
        if (movedPrevious) {
          try { await rename(previous, output); }
          catch (rollback) {
            preserveStaging = true;
            throw new AggregateError([error, rollback], "App Client installation rollback failed; preserved at " + previous);
          }
        }
        throw error;
      }
    } finally {
      if (!preserveStaging) await rm(staging, { recursive: true, force: true });
    }
  }
  await run(install, consumer);
  await verifyInstalledAppClient(consumer, packageName);
  if (capturedKey !== inputKey(await inputs())) throw new Error("App Client source changed during installation");
} finally {
  await rm(lock, { recursive: true, force: true });
}
