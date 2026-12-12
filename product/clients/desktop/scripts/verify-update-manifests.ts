// Keep this release-only global local to the script. Desktop tests also
// compile its exported validator under the Node/Electron type environment.
declare const Bun: { readonly YAML: { parse(source: string): unknown } };
import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { lstat, readFile } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

/** Bind both Electron updater formats to the exact files being published. */
export async function verifyUpdateManifests(root: string, version: string): Promise<void> {
  for (const [name, primary, extensions] of [
    ["latest-mac.yml", ".zip", [".zip", ".dmg"]],
    ["latest.yml", ".exe", [".exe"]],
    ["latest-linux.yml", ".AppImage", [".AppImage", ".deb"]],
  ] as const) {
    const manifest = join(root, name);
    if (!(await lstat(manifest)).isFile()) throw new Error("Missing manifest " + name);
    const data: unknown = Bun.YAML.parse(await readFile(manifest, "utf8"));
    if (!record(data) || data.version !== version || !Array.isArray(data.files)
      || typeof data.path !== "string" || !data.path.endsWith(primary)
      || typeof data.sha512 !== "string") throw new Error("Invalid version or format in " + name);
    const assets = new Map<string, string>();
    for (const entry of data.files) {
      if (!record(entry) || typeof entry.url !== "string" || !/^[a-zA-Z0-9][a-zA-Z0-9._+-]*$/u.test(entry.url)
        || !extensions.some((extension) => (entry.url as string).endsWith(extension))
        || assets.has(entry.url)) throw new Error("Invalid installer reference in " + name);
      const path = join(root, entry.url);
      const info = await lstat(path);
      if (!info.isFile() || info.size === 0 || info.size !== entry.size) throw new Error("Wrong size for " + entry.url);
      const hash = createHash("sha512");
      for await (const chunk of createReadStream(path)) hash.update(chunk);
      if (hash.digest("base64") !== entry.sha512) throw new Error("Wrong SHA-512 for " + entry.url);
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
