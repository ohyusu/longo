import { randomUUID } from "node:crypto";
import { copyFile, cp, mkdtemp, readFile, rename, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const temporary = await mkdtemp(join(tmpdir(), "longo-desktop-lock-"));
const replacement = join(root, ".bun.lock-" + randomUUID());
const registry = "https://registry.npmjs.org";
try {
  const manifest = join(root, "package.json");
  const original = await readFile(manifest);
  await copyFile(manifest, join(temporary, "package.json"));
  await cp(join(root, ".app-client"), join(temporary, ".app-client"), { recursive: true });
  await run(["npm", "install", "--package-lock-only", "--ignore-scripts", "--include=dev",
    "--include=optional", "--legacy-peer-deps", "--no-audit", "--no-fund", "--registry", registry]);
  await run([process.execPath, "install", "--lockfile-only", "--registry", registry]);
  await rm(join(temporary, "package-lock.json"));
  await run([process.execPath, "install", "--frozen-lockfile", "--ignore-scripts", "--registry", registry]);
  await copyFile(join(temporary, "bun.lock"), replacement);
  if (!(await readFile(manifest)).equals(original)) throw new Error("Desktop dependencies changed during resolution");
  await rename(replacement, join(root, "bun.lock"));
} finally {
  await Promise.all([rm(temporary, { recursive: true, force: true }), rm(replacement, { force: true })]);
}

async function run(command: string[]): Promise<void> {
  const child = Bun.spawn(command, { cwd: temporary, stdin: "ignore", stdout: "inherit", stderr: "inherit" });
  if (await child.exited !== 0) throw new Error("Dependency resolution failed: " + command[0]);
}
