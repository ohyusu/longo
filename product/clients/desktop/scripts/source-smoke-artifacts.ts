import { spawnSync } from "node:child_process";

/**
 * Rebuilds the two TypeScript artifacts consumed by source Desktop smokes.
 * Java assembly happens inside each scenario, but it would otherwise package
 * whichever Renderer and Electron main happened to be left in dist/.
 */
export function buildSourceDesktopArtifacts(packageDirectory: string): void {
  for (const script of ["build:renderer", "build:local-directory"]) {
    const result = spawnSync(process.execPath, ["run", script], {
      cwd: packageDirectory,
      env: process.env,
      encoding: "utf8",
      maxBuffer: 32 * 1024 * 1024,
      windowsHide: true,
    });
    if (result.status !== 0 || result.signal !== null) {
      throw new Error(`Source Desktop ${script} failed\n${result.stdout}${result.stderr}`);
    }
  }
}
