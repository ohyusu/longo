import { join } from "node:path";

export interface PackagedLayout {
  readonly resourcesRoot: string;
  readonly electronExecutable: string;
  readonly javaExecutable: string;
  readonly runtimeLibraries: string;
}

export function packagedLayout(
  desktopRoot: string,
  platform: NodeJS.Platform = process.platform,
  arch: string = process.arch,
): PackagedLayout {
  if (arch !== "x64" && arch !== "arm64") {
    throw new Error(`Unsupported Desktop package architecture: ${arch}`);
  }
  if (platform === "darwin") {
    const app = join(
      desktopRoot,
      "release",
      arch === "x64" ? "mac" : `mac-${arch}`,
      "Longo Code.app",
    );
    const resourcesRoot = join(app, "Contents/Resources");
    return Object.freeze({
      resourcesRoot,
      electronExecutable: join(app, "Contents/MacOS/Longo Code"),
      javaExecutable: join(resourcesRoot, "product/runtime/jre/bin/java"),
      runtimeLibraries: join(resourcesRoot, "product/runtime/lib/*"),
    });
  }
  if (platform === "win32") {
    const root = join(desktopRoot, "release", arch === "x64" ? "win-unpacked" : `win-${arch}-unpacked`);
    const resourcesRoot = join(root, "resources");
    return Object.freeze({
      resourcesRoot,
      electronExecutable: join(root, "Longo Code.exe"),
      javaExecutable: join(resourcesRoot, "product/runtime/jre/bin/java.exe"),
      runtimeLibraries: join(resourcesRoot, "product/runtime/lib/*"),
    });
  }
  if (platform === "linux") {
    const root = join(desktopRoot, "release", arch === "x64" ? "linux-unpacked" : `linux-${arch}-unpacked`);
    const resourcesRoot = join(root, "resources");
    return Object.freeze({
      resourcesRoot,
      electronExecutable: join(root, "longo-code"),
      javaExecutable: join(resourcesRoot, "product/runtime/jre/bin/java"),
      runtimeLibraries: join(resourcesRoot, "product/runtime/lib/*"),
    });
  }
  throw new Error(`Unsupported Desktop package platform: ${platform}`);
}
