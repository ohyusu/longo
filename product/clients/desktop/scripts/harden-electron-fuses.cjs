const path = require("node:path");

/**
 * electron-builder 26 only exposes the first eight V1 fuses. Electron 43 has
 * nine, so use the current official fuse writer and require every binary fuse
 * to be named explicitly. This hook runs after app.asar is assembled and
 * immediately before electron-builder's signing phase.
 */
module.exports = async function hardenElectronFuses(context) {
  const {
    flipFuses,
    FuseVersion,
    FuseV1Options,
  } = await import("@electron/fuses");
  const target = electronTarget(context);
  await flipFuses(target, {
    version: FuseVersion.V1,
    strictlyRequireAllFuses: true,
    resetAdHocDarwinSignature:
      context.electronPlatformName === "darwin" && process.arch === "arm64",
    [FuseV1Options.RunAsNode]: false,
    [FuseV1Options.EnableCookieEncryption]: true,
    [FuseV1Options.EnableNodeOptionsEnvironmentVariable]: false,
    [FuseV1Options.EnableNodeCliInspectArguments]: false,
    [FuseV1Options.EnableEmbeddedAsarIntegrityValidation]: true,
    [FuseV1Options.OnlyLoadAppFromAsar]: true,
    [FuseV1Options.LoadBrowserProcessSpecificV8Snapshot]: false,
    [FuseV1Options.GrantFileProtocolExtraPrivileges]: false,
    [FuseV1Options.WasmTrapHandlers]: true,
  });
};

function electronTarget(context) {
  const platform = context.electronPlatformName;
  const product = context.packager.appInfo.productFilename;
  if (platform === "darwin") {
    return path.join(context.appOutDir, `${product}.app`);
  }
  if (platform === "win32") {
    return path.join(context.appOutDir, `${product}.exe`);
  }
  return path.join(context.appOutDir, context.packager.executableName);
}
