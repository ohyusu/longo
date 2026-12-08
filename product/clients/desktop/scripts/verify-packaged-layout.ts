import { createHash } from "node:crypto";
import {
  MANAGED_SBOM_COMPONENTS,
  productRuntimeCdsDirectory,
  requirePackagedExecutionMode,
} from "../../../../scripts/product-execution-mode.js";
import { constants } from "node:fs";
import { access, readFile, readdir } from "node:fs/promises";
import { join, normalize, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";
import { extractFile, listPackage } from "@electron/asar";
import {
  FuseV1Options,
  FuseVersion,
  getCurrentFuseWire,
} from "@electron/fuses";
import { packagedLayout } from "./packaged-layout.js";
import { compiledCredentialMode } from "./packaged-credential-mode.js";

const desktopRoot = resolve(fileURLToPath(new URL("../", import.meta.url)));
const arguments_ = process.argv.slice(2);
const localDirectory = arguments_.includes("--local-directory");
if (arguments_.some((argument) => argument !== "--local-directory")) {
  throw new Error("verify-packaged-layout accepts only --local-directory");
}
const layout = packagedLayout(desktopRoot);
const resourcesRoot = layout.resourcesRoot;
const productRoot = join(resourcesRoot, "product");
const cdsRoot = join(productRoot, "runtime/jre", productRuntimeCdsDirectory(process.platform));
const appArchive = join(resourcesRoot, "app.asar");
const desktopSupplyChainRoot = join(resourcesRoot, "desktop-supply-chain");
const electronExecutable = layout.electronExecutable;
const java = process.platform === "win32" ? "java.exe" : "java";
const productVersion = (
  await readFile(join(productRoot, "VERSION"), "utf8")
).trim();
if (!/^[A-Za-z0-9][A-Za-z0-9._+-]*$/u.test(productVersion)) {
  throw new Error(
    `Packaged product contains an invalid VERSION: ${productVersion}`,
  );
}
const required = [
  join(productRoot, "runtime/jre/bin", java),
  join(cdsRoot, "classes.jsa"),
  join(productRoot, `runtime/lib/longo-web-${productVersion}.jar`),
  join(productRoot, "runtime/bin/longo-web"),
  join(productRoot, "SHA256SUMS"),
  join(productRoot, "JAVA-SBOM.cdx.json"),
  join(productRoot, "VERSION"),
  join(productRoot, "EXECUTION_MODES"),
  join(productRoot, "runtime/bin/longo-host-mode"),
  appArchive,
  join(desktopSupplyChainRoot, "DESKTOP-SBOM.cdx.json"),
  join(desktopSupplyChainRoot, "node-licenses", "NOTICE.txt"),
  join(desktopSupplyChainRoot, "node-licenses", "inventory.json"),
  join(desktopSupplyChainRoot, "ELECTRON-LICENSE"),
  join(desktopSupplyChainRoot, "CHROMIUM-THIRD-PARTY-LICENSES.html"),
];

for (const path of required) await access(path, constants.R_OK);
for (const path of [
  join(
    productRoot,
    process.platform === "win32" ? "longo.exe" : "longo",
  ),
  join(productRoot, "bun"),
  join(productRoot, "bun.exe"),
]) {
  await requireAbsent(
    path,
    "Packaged Desktop contains a standalone Java-authority bypass",
  );
}
try {
  await access(
    join(cdsRoot, "classes_nocoops.jsa"),
    constants.F_OK,
  );
  throw new Error(
    "Packaged Java Host contains the unreachable no-oops CDS archive",
  );
} catch (failure) {
  if (!(
    failure instanceof Error &&
    "code" in failure &&
    (failure as NodeJS.ErrnoException).code === "ENOENT"
  ))
    throw failure;
}

async function requireAbsent(path: string, message: string): Promise<void> {
  try {
    await access(path, constants.F_OK);
    throw new Error(`${message}: ${relative(resourcesRoot, path)}`);
  } catch (failure) {
    if (
      failure instanceof Error &&
      "code" in failure &&
      (failure as NodeJS.ErrnoException).code === "ENOENT"
    )
      return;
    throw failure;
  }
}
await access(electronExecutable, constants.X_OK);
if (process.platform === "darwin") {
  const sourceIcon = await readFile(join(desktopRoot, "build/icon.icns"));
  const packagedIcon = await readFile(join(resourcesRoot, "icon.icns"));
  if (!sourceIcon.equals(packagedIcon)) {
    throw new Error(
      "Packaged macOS application does not contain the reviewed Longo icon",
    );
  }
}
if (process.platform !== "win32") {
  await access(join(productRoot, "runtime/jre/bin", java), constants.X_OK);
}
await verifyProductChecksums(productRoot);
await verifyJavaSbom(join(productRoot, "JAVA-SBOM.cdx.json"));

// ASAR lists native paths. Compare portable names and convert back for ASAR reads.
const archiveEntries = new Set(
  listPackage(appArchive, { isPack: false }).map((entry) => entry.split(sep).join("/")),
);
await verifyDesktopSbom(
  join(desktopSupplyChainRoot, "DESKTOP-SBOM.cdx.json"),
  appArchive,
  archiveEntries,
);
for (const entry of [
  "/dist/main.js",
  "/dist/preload.cjs",
  "/dist/onboarding-preload.cjs",
  "/onboarding/index.html",
  "/onboarding/index.css",
  "/onboarding/index.js",
  "/onboarding/i18n.js",
]) {
  if (!archiveEntries.has(entry)) {
    throw new Error(`Packaged Desktop archive is missing ${entry}`);
  }
}
verifyPackagedCredentialMode(appArchive, localDirectory);

const forbiddenTelemetryEntries = [
  "/node_modules/@sentry/",
  "/node_modules/@opentelemetry/",
  "/node_modules/posthog-",
  "/node_modules/@segment/",
  "/node_modules/datadog-",
  "/node_modules/newrelic/",
];
for (const entry of archiveEntries) {
  if (forbiddenTelemetryEntries.some((prefix) => entry.includes(prefix))) {
    throw new Error(
      `Packaged Desktop must not contain a telemetry SDK or exporter: ${entry}`,
    );
  }
}

const runtimeLibraries = await Array.fromAsync(
  new Bun.Glob("*.jar").scan({
    cwd: join(productRoot, "runtime/lib"),
    onlyFiles: true,
  }),
);
for (const library of runtimeLibraries) {
  if (
    /(?:opentelemetry|otel.*exporter|sentry|datadog|newrelic)/iu.test(library)
  ) {
    throw new Error(
      `Packaged Java Host must not contain a telemetry SDK or exporter: ${library}`,
    );
  }
}

const fuses = await getCurrentFuseWire(electronExecutable);
if (fuses.version !== FuseVersion.V1) {
  throw new Error(
    `Packaged Electron uses unsupported fuse wire ${String(fuses.version)}`,
  );
}
const enabled = "1".charCodeAt(0);
const disabled = "0".charCodeAt(0);
const expectedFuses = new Map<FuseV1Options, number>([
  [FuseV1Options.RunAsNode, disabled],
  [FuseV1Options.EnableCookieEncryption, enabled],
  [FuseV1Options.EnableNodeOptionsEnvironmentVariable, disabled],
  [FuseV1Options.EnableNodeCliInspectArguments, disabled],
  [FuseV1Options.EnableEmbeddedAsarIntegrityValidation, enabled],
  [FuseV1Options.OnlyLoadAppFromAsar, enabled],
  [FuseV1Options.LoadBrowserProcessSpecificV8Snapshot, disabled],
  [FuseV1Options.GrantFileProtocolExtraPrivileges, disabled],
  [FuseV1Options.WasmTrapHandlers, enabled],
]);
if (
  Object.keys(fuses).filter((key) => /^\d+$/u.test(key)).length !==
  expectedFuses.size
) {
  throw new Error("Packaged Electron fuse wire contains an unreviewed fuse");
}
for (const [fuse, state] of expectedFuses) {
  if (fuses[fuse] !== state) {
    throw new Error(
      `Packaged Electron fuse ${FuseV1Options[fuse]}=${String(fuses[fuse])}; expected ${String(state)}`,
    );
  }
}

process.stdout.write(
  `Verified Desktop ${localDirectory ? "local-directory" : "release"} resource layout: ${resourcesRoot}\n`,
);

function verifyPackagedCredentialMode(
  archive: string,
  expectedLocalDirectory: boolean,
): void {
  const main = extractFile(archive, join("dist", "main.js")).toString("utf8");
  const actual = compiledCredentialMode(main);
  if (actual !== (expectedLocalDirectory ? "local-directory" : "release")) {
    throw new Error(
      `Packaged Desktop credential mode does not match ${expectedLocalDirectory ? "local-directory" : "release"} packaging`,
    );
  }
}

async function verifyJavaSbom(path: string): Promise<void> {
  const document = JSON.parse(await readFile(path, "utf8")) as {
    bomFormat?: unknown;
    specVersion?: unknown;
    metadata?: { component?: { name?: unknown } };
    components?: Array<{ name?: unknown }>;
  };
  if (
    document.bomFormat !== "CycloneDX" ||
    document.specVersion !== "1.6" ||
    document.metadata?.component?.name !== "longo-web" ||
    !Array.isArray(document.components) ||
    document.components.length === 0
  ) {
    throw new Error(
      "Packaged Java SBOM is not the expected non-empty CycloneDX 1.6 product document",
    );
  }
  const executionManifest = await readFile(join(productRoot, "EXECUTION_MODES"), "utf8");
  requirePackagedExecutionMode("local", executionManifest);
  const components = new Set(document.components.map((component) => component.name));
  if (executionManifest.includes("managed")) {
    for (const name of MANAGED_SBOM_COMPONENTS) {
      if (!components.has(name)) throw new Error(`Packaged Managed Java SBOM is missing ${name}`);
    }
  }
}

async function verifyDesktopSbom(
  path: string,
  archive: string,
  entries: Set<string>,
): Promise<void> {
  const document = JSON.parse(await readFile(path, "utf8")) as {
    bomFormat?: unknown;
    specVersion?: unknown;
    metadata?: { component?: { name?: unknown } };
    components?: Array<{ name?: unknown; version?: unknown }>;
  };
  if (
    document.bomFormat !== "CycloneDX" ||
    document.specVersion !== "1.6" ||
    document.metadata?.component?.name !== "@ohyusu/longo-desktop" ||
    !Array.isArray(document.components)
  ) {
    throw new Error(
      "Packaged Desktop SBOM is not the expected CycloneDX 1.6 product document",
    );
  }
  const declared = new Set(
    document.components.map(
      (component) => `${String(component.name)}@${String(component.version)}`,
    ),
  );
  if (![...declared].some((identity) => identity.startsWith("electron@"))) {
    throw new Error("Packaged Desktop SBOM does not declare Electron");
  }
  const packaged = new Set<string>();
  for (const entry of entries) {
    if (!entry.startsWith("/node_modules/") || !entry.endsWith("/package.json"))
      continue;
    const manifest = JSON.parse(
      extractFile(archive, normalize(entry.slice(1))).toString(),
    ) as { name?: unknown; version?: unknown };
    if (
      typeof manifest.name !== "string" ||
      typeof manifest.version !== "string"
    ) {
      throw new Error(
        `Packaged Desktop dependency has incomplete identity: ${entry}`,
      );
    }
    packaged.add(`${manifest.name}@${manifest.version}`);
  }
  const declaredNode = new Set(
    [...declared].filter((identity) => !identity.startsWith("electron@")),
  );
  const missing = [...packaged].filter(
    (identity) => !declaredNode.has(identity),
  );
  const stale = [...declaredNode].filter((identity) => !packaged.has(identity));
  if (missing.length > 0 || stale.length > 0) {
    throw new Error(
      `Packaged Desktop SBOM does not match app.asar: missing=${missing}; stale=${stale}`,
    );
  }
}

async function verifyProductChecksums(root: string): Promise<void> {
  const manifestPath = join(root, "SHA256SUMS");
  const lines = (await readFile(manifestPath, "utf8"))
    .split(/\r?\n/u)
    .filter(Boolean);
  if (lines.length === 0)
    throw new Error("Packaged product checksum manifest is empty");

  const declared = new Set<string>();
  for (const line of lines) {
    const match = /^([0-9a-f]{64})  \.\/([^\\\r\n]+)$/u.exec(line);
    if (match === null)
      throw new Error(
        `Packaged product contains an invalid checksum entry: ${line}`,
      );
    const expected = match[1]!;
    const portablePath = match[2]!;
    const segments = portablePath.split("/");
    if (
      segments.some(
        (segment) =>
          segment.length === 0 || segment === "." || segment === "..",
      )
    ) {
      throw new Error(
        `Packaged product checksum path is unsafe: ${portablePath}`,
      );
    }
    if (declared.has(portablePath)) {
      throw new Error(
        `Packaged product checksum path is duplicated: ${portablePath}`,
      );
    }
    declared.add(portablePath);
    const body = await readFile(join(root, ...segments));
    const actual = createHash("sha256").update(body).digest("hex");
    if (actual !== expected) {
      throw new Error(`Packaged product checksum mismatch: ${portablePath}`);
    }
  }

  const actualFiles = new Set(
    (await regularFiles(root))
      .map((path) => relative(root, path).split("\\").join("/"))
      .filter((path) => path !== "SHA256SUMS"),
  );
  const missing = [...actualFiles].filter((path) => !declared.has(path));
  const stale = [...declared].filter((path) => !actualFiles.has(path));
  if (missing.length > 0 || stale.length > 0) {
    throw new Error(
      `Packaged product checksum coverage is incomplete: missing=${missing.join(",")}; stale=${stale.join(",")}`,
    );
  }
}

async function regularFiles(root: string): Promise<string[]> {
  const files: string[] = [];
  const pending = [root];
  while (pending.length > 0) {
    const directory = pending.pop()!;
    for (const entry of await readdir(directory, { withFileTypes: true })) {
      const path = join(directory, entry.name);
      if (entry.isDirectory()) pending.push(path);
      else if (entry.isFile()) files.push(path);
    }
  }
  return files;
}
