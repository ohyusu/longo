import { copyFile, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { collectNodeLicenseNotices } from "../../../../scripts/node-license-notices.js";

type PackageDocument = {
  name?: unknown;
  version?: unknown;
  license?: unknown;
  dependencies?: Record<string, string>;
};

type Component = {
  type: "library";
  "bom-ref": string;
  name: string;
  version: string;
  licenses: Array<{ license: { id: string } }>;
  purl: string;
};

const desktopRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const outputRoot = join(desktopRoot, "packaging/staging/desktop-supply-chain");
const root = await packageDocument(join(desktopRoot, "package.json"));
const dependencyNames = Object.keys(root.dependencies ?? {}).sort();
const components = new Map<string, Component>();
const edges = new Map<string, Set<string>>();
const pending = [...dependencyNames];

while (pending.length > 0) {
  const requested = pending.shift()!;
  const document = await packageDocument(join(desktopRoot, "node_modules", requested, "package.json"));
  const component = componentFor(document);
  if (components.has(component["bom-ref"])) continue;
  components.set(component["bom-ref"], component);
  const children = Object.keys(document.dependencies ?? {}).sort();
  edges.set(component["bom-ref"], new Set());
  for (const child of children) {
    const childDocument = await packageDocument(join(desktopRoot, "node_modules", child, "package.json"));
    const childComponent = componentFor(childDocument);
    edges.get(component["bom-ref"])!.add(childComponent["bom-ref"]);
    pending.push(child);
  }
}

const electron = componentFor(await packageDocument(join(desktopRoot, "node_modules/electron/package.json")));
components.set(electron["bom-ref"], electron);
edges.set(electron["bom-ref"], new Set());
const rootRef = `pkg:npm/${purlName(String(root.name))}@${String(root.version)}`;
const directRefs = dependencyNames.map((name) => {
  const document = componentsArray().find((component) => component.name === name);
  if (document === undefined) throw new Error(`Desktop SBOM lost direct dependency ${name}`);
  return document["bom-ref"];
});
directRefs.push(electron["bom-ref"]);

const policy = JSON.parse(await readFile(resolve(desktopRoot, "../../../scripts/sbom-license-policy.json"), "utf8")) as {
  allowed?: unknown;
};
if (!Array.isArray(policy.allowed)) throw new Error("Desktop SBOM license policy is invalid");
const allowed = new Set(policy.allowed);
for (const component of components.values()) {
  const license = component.licenses[0]?.license.id;
  if (!allowed.has(license)) throw new Error(`Desktop SBOM contains unreviewed license: ${component.name}=${license}`);
}

const bom = {
  bomFormat: "CycloneDX",
  specVersion: "1.6",
  version: 1,
  metadata: {
    component: {
      type: "application",
      "bom-ref": rootRef,
      name: root.name,
      version: root.version,
      licenses: [{ license: { id: root.license } }],
      purl: rootRef,
    },
  },
  components: componentsArray(),
  dependencies: [
    { ref: rootRef, dependsOn: directRefs.sort() },
    ...componentsArray().map((component) => ({
      ref: component["bom-ref"],
      dependsOn: [...(edges.get(component["bom-ref"]) ?? [])].sort(),
    })),
  ],
};

await rm(outputRoot, { recursive: true, force: true });
await mkdir(outputRoot, { recursive: true });
await collectNodeLicenseNotices({
  packageRoot: desktopRoot,
  outputDirectory: join(outputRoot, "node-licenses"),
  label: "Longo Code Desktop third-party licenses",
});
await writeFile(join(outputRoot, "DESKTOP-SBOM.cdx.json"), `${JSON.stringify(bom, null, 2)}\n`, "utf8");
await copyFile(join(desktopRoot, "node_modules/electron/LICENSE"), join(outputRoot, "ELECTRON-LICENSE"));
await copyFile(join(desktopRoot, "node_modules/electron/dist/LICENSES.chromium.html"),
  join(outputRoot, "CHROMIUM-THIRD-PARTY-LICENSES.html"));

function componentsArray(): Component[] {
  return [...components.values()].sort((left, right) => left["bom-ref"].localeCompare(right["bom-ref"], "en"));
}

async function packageDocument(path: string): Promise<PackageDocument> {
  const document = JSON.parse(await readFile(path, "utf8")) as PackageDocument;
  if (typeof document.name !== "string" || typeof document.version !== "string"
    || typeof document.license !== "string") {
    throw new Error(`Desktop dependency has incomplete package identity or license: ${path}`);
  }
  return document;
}

function componentFor(document: PackageDocument): Component {
  const name = String(document.name);
  const version = String(document.version);
  const purl = `pkg:npm/${purlName(name)}@${version}`;
  return { type: "library", "bom-ref": purl, name, version,
    licenses: [{ license: { id: String(document.license) } }], purl };
}

function purlName(name: string): string {
  if (!name.startsWith("@")) return encodeURIComponent(name);
  const separator = name.indexOf("/");
  if (separator < 2 || separator === name.length - 1) throw new Error(`Invalid scoped npm package name: ${name}`);
  return `${encodeURIComponent(name.slice(0, separator))}/${encodeURIComponent(name.slice(separator + 1))}`;
}
