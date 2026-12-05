const path = require("node:path");

/** @type {import('electron-builder').Configuration} */
module.exports = {
  appId: "io.github.ohyusu.longo.code",
  productName: "Longo Code",
  artifactName: "Longo-Code-${version}-${os}-${arch}.${ext}",
  asar: true,
  npmRebuild: false,
  afterPack: path.join(__dirname, "scripts/harden-electron-fuses.cjs"),
  directories: {
    output: "release",
  },
  files: [
    "dist/main.js",
    "dist/preload.cjs",
    "dist/onboarding-preload.cjs",
    "onboarding/index.html",
    "onboarding/index.css",
    "onboarding/index.js",
    "onboarding/i18n.js",
    "package.json",
  ],
  extraResources: [
    { from: path.join(__dirname, "packaging/staging/product"), to: "product" },
    { from: path.join(__dirname, "packaging/staging/desktop-supply-chain"), to: "desktop-supply-chain" },
  ],
  mac: {
    icon: "build/icon.icns",
    category: "public.app-category.developer-tools",
    hardenedRuntime: true,
    gatekeeperAssess: false,
    notarize: true,
    extendInfo: {
      NSLocalNetworkUsageDescription:
        "Longo Code connects only to the local Java agent running on this Mac.",
    },
    target: ["dmg", "zip"],
  },
  dmg: {
    sign: false,
  },
  win: {
    icon: "build/icon.ico",
    target: ["nsis"],
  },
  linux: {
    icon: "build/icon.png",
    category: "Development",
    executableName: "longo-code",
    syncDesktopName: true,
    desktop: {
      entry: {
        StartupWMClass: "io.github.ohyusu.longo.code",
      },
    },
    target: ["AppImage", "deb"],
  },
  publish: {
    provider: "github",
    owner: "ohyusu",
    repo: "longo",
    releaseType: "release",
  },
};
