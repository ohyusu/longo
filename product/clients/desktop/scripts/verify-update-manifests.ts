// Keep this release-only global local to the script. Desktop tests also
// compile its exported validator under the Node/Electron type environment.
declare const Bun: { readonly YAML: { parse(source: string): unknown } };
import { createHash } from "node:crypto";
import { constants } from "node:fs";
import { lstat, open, readFile, type FileHandle } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

const READ_FLAGS = constants.O_RDONLY | (process.platform === "win32" ? 0
  : (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0));

/** Keep type, identity, size and content checks on the same opened file. */
async function openRegularFile(path: string): Promise<FileHandle> {
  const descriptor = await open(path, READ_FLAGS);
  try {
    const opened = await descriptor.stat({ bigint: true });
    const named = await lstat(path, { bigint: true });
    if (!opened.isFile() || !named.isFile() || opened.ino === 0n
      || opened.dev !== named.dev || opened.ino !== named.ino) {
      throw new Error("Release input must remain a regular file: " + path);
    }
    return descriptor;
  } catch (cause) {
    await descriptor.close();
    throw cause;
  }
}

/** Bind both Electron updater formats to the exact files being published. */
export async function verifyUpdateManifests(root: string, version: string): Promise<void> {
  for (const [name, primary, extensions] of [
    ["latest-mac.yml", ".zip", [".zip", ".dmg"]],
    ["latest.yml", ".exe", [".exe"]],
    ["latest-linux.yml", ".AppImage", [".AppImage", ".deb"]],
  ] as const) {
    const manifest = await openRegularFile(join(root, name));
    let data: unknown;
    try {
      data = Bun.YAML.parse(await manifest.readFile("utf8"));
    } finally {
      await manifest.close();
    }
    if (!record(data) || data.version !== version || !Array.isArray(data.files)
      || typeof data.path !== "string" || !data.path.endsWith(primary)
      || typeof data.sha512 !== "string") throw new Error("Invalid version or format in " + name);
    const assets = new Map<string, string>();
    for (const entry of data.files) {
      if (!record(entry) || typeof entry.url !== "string" || !/^[a-zA-Z0-9][a-zA-Z0-9._+-]*$/u.test(entry.url)
        || !extensions.some((extension) => (entry.url as string).endsWith(extension))
        || assets.has(entry.url)) throw new Error("Invalid installer reference in " + name);
      const installer = await openRegularFile(join(root, entry.url));
      try {
        const info = await installer.stat();
        if (typeof entry.size !== "number" || !Number.isSafeInteger(entry.size)
          || entry.size <= 0 || info.size !== entry.size) throw new Error("Wrong size for " + entry.url);
        const hash = createHash("sha512");
        const buffer = Buffer.alloc(64 * 1_024);
        let observedBytes = 0;
        while (true) {
          const { bytesRead } = await installer.read(buffer, 0, Math.min(buffer.length, entry.size - observedBytes + 1), null);
          if (bytesRead === 0) break;
          observedBytes += bytesRead;
          if (observedBytes > entry.size) throw new Error("Wrong size for " + entry.url);
          hash.update(buffer.subarray(0, bytesRead));
        }
        if (observedBytes !== entry.size) throw new Error("Wrong size for " + entry.url);
        if (hash.digest("base64") !== entry.sha512) throw new Error("Wrong SHA-512 for " + entry.url);
      } finally {
        await installer.close();
      }
      assets.set(entry.url, entry.sha512 as string);
    }
    if (assets.get(data.path) !== data.sha512) throw new Error("Inconsistent legacy manifest in " + name);
  }
}

if (import.meta.main) {
  const manifest = JSON.parse(await readFile(fileURLToPath(new URL("../package.json", import.meta.url)), "utf8"));
  if (!process.argv[2] || !manifest.version) throw new Error("Expected the Desktop release directory and version");
  await verifyUpdateManifests(process.argv[2], manifest.version);
}
