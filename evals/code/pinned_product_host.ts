import { createHash } from "node:crypto";
import { realpath } from "node:fs/promises";
import { basename, delimiter, dirname, isAbsolute, join } from "node:path";
import { readBuildFile, withBuildFile } from "../../scripts/read-build-file.js";

const MAX_MANIFEST_BYTES = 1_048_576;
const SHA_256 = /^[a-f0-9]{64}$/u;

export interface PinnedFile {
  readonly path: string;
  readonly sha256: string;
}

export interface PinnedProductHostManifest {
  readonly schemaVersion: 1;
  readonly java: PinnedFile;
  readonly classpath: readonly PinnedFile[];
  readonly mainClass: "io.github.ohyusu.longo.appserver.LongoAppServerMain";
  readonly runtimeVersion: string;
}

async function canonicalLeaf(path: string): Promise<string> {
  return join(await realpath(dirname(path)), basename(path));
}

export async function readPinnedProductHostManifest(file: string): Promise<PinnedProductHostManifest> {
  const bytes = await readBuildFile(await canonicalLeaf(file), MAX_MANIFEST_BYTES);
  return decodePinnedProductHostManifest(bytes.toString("utf8"));
}

export function decodePinnedProductHostManifest(text: string): PinnedProductHostManifest {
  let decoded: unknown;
  try {
    decoded = JSON.parse(text);
  } catch {
    throw new Error("Pinned Product Host manifest is not valid JSON");
  }
  if (!isRecord(decoded)
    || Object.keys(decoded).sort().join(",") !== "classpath,java,mainClass,runtimeVersion,schemaVersion"
    || decoded.schemaVersion !== 1
    || decoded.mainClass !== "io.github.ohyusu.longo.appserver.LongoAppServerMain"
    || typeof decoded.runtimeVersion !== "string"
    || !/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/u.test(decoded.runtimeVersion)
    || !isPinnedFile(decoded.java)
    || !Array.isArray(decoded.classpath)
    || decoded.classpath.length === 0
    || decoded.classpath.length > 512
    || !decoded.classpath.every(isPinnedFile)) {
    throw new Error("Pinned Product Host manifest has an invalid contract");
  }
  const paths = decoded.classpath.map((entry) => entry.path);
  for (const path of paths) requireLiteralClasspathPath(path);
  if (new Set(paths).size !== paths.length || paths.includes(decoded.java.path)) {
    throw new Error("Pinned Product Host manifest contains duplicate paths");
  }
  return Object.freeze({
    schemaVersion: 1,
    java: freezePinnedFile(decoded.java),
    classpath: Object.freeze(decoded.classpath.map(freezePinnedFile)),
    mainClass: decoded.mainClass,
    runtimeVersion: decoded.runtimeVersion,
  });
}

export async function verifyPinnedProductHostManifest(
  manifest: PinnedProductHostManifest,
): Promise<void> {
  await verifyPinnedFile(manifest.java, true);
  for (const entry of manifest.classpath) await verifyPinnedFile(entry, false);
}

export function pinnedProductHostCommand(manifest: PinnedProductHostManifest): readonly string[] {
  const classpath = manifest.classpath.map((entry) => entry.path);
  for (const path of classpath) requireLiteralClasspathPath(path);
  return Object.freeze([
    manifest.java.path,
    `-Dlongo.runtime.version=${manifest.runtimeVersion}`,
    "-cp",
    classpath.join(delimiter),
    manifest.mainClass,
  ]);
}

function requireLiteralClasspathPath(path: string): void {
  if (path.includes(delimiter) || basename(path) === "*") {
    throw new Error("Pinned Product Host classpath path cannot be represented literally by Java -cp");
  }
}

async function verifyPinnedFile(file: PinnedFile, executable: boolean): Promise<void> {
  await withBuildFile(await canonicalLeaf(file.path), async (handle, metadata) => {
    if (metadata.size === 0n) throw new Error("Pinned Product Host input is empty");
    if (executable && (metadata.mode & 0o111n) === 0n) throw new Error("Pinned Java runtime is not executable");
    const digest = createHash("sha256");
    for await (const chunk of handle.createReadStream({ autoClose: false })) digest.update(chunk);
    if (digest.digest("hex") !== file.sha256) throw new Error("Pinned Product Host input digest changed");
  });
}

function isPinnedFile(value: unknown): value is PinnedFile {
  return isRecord(value)
    && Object.keys(value).sort().join(",") === "path,sha256"
    && typeof value.path === "string"
    && isAbsolute(value.path)
    && value.path.length <= 4_096
    && !/[\r\n\0]/u.test(value.path)
    && typeof value.sha256 === "string"
    && SHA_256.test(value.sha256);
}

function freezePinnedFile(file: PinnedFile): PinnedFile {
  return Object.freeze({ path: file.path, sha256: file.sha256 });
}

function isRecord(value: unknown): value is Readonly<Record<string, unknown>> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
