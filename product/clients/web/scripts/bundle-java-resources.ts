import { access, cp, mkdir, rm } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { collectNodeLicenseNotices } from "../../../../scripts/node-license-notices.js";

const scriptDirectory = dirname(fileURLToPath(import.meta.url));
const rendererDist = resolve(scriptDirectory, "../dist");
const javaModule = resolve(
  scriptDirectory,
  "../../../longo-web",
);
const javaResources = resolve(javaModule, "src/main/resources/web");

// The browser client and Electron load the same Java-hosted Vite artifact.
// This copy is packaging, never a second UI build.
// Refuse to create a plausible-looking ghost directory when repository
// topology changes: the target must remain the Maven module served in runtime.
await access(resolve(javaModule, "pom.xml"));
await access(resolve(rendererDist, "index.html"));
const licenseDirectory = resolve(rendererDist, "node-licenses");
await rm(licenseDirectory, { recursive: true, force: true });
await collectNodeLicenseNotices({
  packageRoot: resolve(scriptDirectory, ".."),
  outputDirectory: licenseDirectory,
  label: "Longo Web Renderer third-party licenses",
});
await rm(javaResources, { recursive: true, force: true });
await mkdir(javaResources, { recursive: true });
await cp(rendererDist, javaResources, { recursive: true });
