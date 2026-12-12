import { spawn } from "node:child_process";
import { mkdir, rm } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const desktopRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const projectRoot = resolve(desktopRoot, "../../..");
const sdkRoot = join(projectRoot, "product/clients/typescript");
const productRoot = join(desktopRoot, "packaging/staging/product");
const localDirectory = process.argv.slice(2).includes("--local-directory");
if (process.argv.slice(2).some((argument) => argument !== "--local-directory")) {
  throw new Error("prepare-packaging accepts only --local-directory");
}

await rm(join(desktopRoot, "packaging/staging"), {
  recursive: true,
  force: true,
});
await mkdir(dirname(productRoot), { recursive: true });

await run("bun", ["run", "build"], join(projectRoot, "product/clients/web"));
await run(process.execPath, ["install", "--frozen-lockfile", "--ignore-scripts", "--registry=https://registry.npmjs.org"], sdkRoot);
await run(process.execPath, ["run", "check"], sdkRoot);
await run(process.execPath, [
  join(projectRoot, "scripts/build-terminal-product-distribution.ts"), productRoot, "--host-only",
]);
await run("bun", ["run", localDirectory ? "build:local-directory" : "build"], desktopRoot);
// Frozen installs disable lifecycle scripts. Install the locked Electron distribution
// explicitly before copying its platform-specific Chromium license into the package.
await run("node", [join(desktopRoot, "node_modules/electron/install.js")], desktopRoot);
await run(process.execPath, [join(desktopRoot, "scripts/generate-desktop-supply-chain.ts")], desktopRoot);
await run("bun", ["run", "check:native-addons"], desktopRoot);

async function run(
  executable: string,
  args: readonly string[],
  cwd = projectRoot,
): Promise<void> {
  await new Promise<void>((resolvePromise, reject) => {
    const child = spawn(executable, args, {
      cwd,
      env: process.env,
      shell: false,
      stdio: "inherit",
    });
    child.once("error", reject);
    child.once("exit", (code, signal) => {
      if (code === 0 && signal === null) resolvePromise();
      else reject(new Error(
        `${executable} failed during Desktop packaging (code=${String(code)}, signal=${String(signal)})`,
      ));
    });
  });
}
