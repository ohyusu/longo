/** Trusted process/build selection. This module must never enter the Renderer. */
export type ProductExecutionMode = "local" | "managed";

export function productExecutionMode(value: string | undefined): ProductExecutionMode {
  if (value === undefined || value === "local") return "local";
  if (value === "managed") return value;
  throw new Error("LONGO_EXECUTION_MODE must be local or managed");
}

export function productHostClass(mode: ProductExecutionMode): string {
  if (mode === "managed") return "io.github.ohyusu.longo.producthost.session.ManagedSessionProductHost";
  return "io.github.ohyusu.longo.producthost.LongoCodeProductHost";
}

export const PRODUCT_STATUS_HOST_CLASS = "io.github.ohyusu.longo.producthost.LongoCodeProductHost";

export function productRuntimeCdsDirectory(platform: string): string {
  return platform === "win32" ? "bin/server" : "lib/server";
}

export function productRuntimeModules(mode: ProductExecutionMode): string {
  const common = "java.base,java.logging,java.management,java.naming,java.net.http,java.sql,java.xml,jdk.crypto.ec,jdk.unsupported,jdk.zipfs";
  return mode === "local" ? common : `${common},jdk.compiler`;
}

export function productBuildProfile(_mode: ProductExecutionMode): string {
  return "-Pmanaged-product,desktop-product-providers";
}

export function productExecutionManifest(mode: ProductExecutionMode): string {
  if (mode === "managed") return "local\nmanaged\n";
  return "local\n";
}

export function requirePackagedExecutionMode(mode: ProductExecutionMode, manifest: string): void {
  if (!["local", "managed"].some(value => manifest === productExecutionManifest(value as ProductExecutionMode))) {
    throw new Error("Packaged Product Host execution capability manifest is invalid");
  }
  if (!manifest.split("\n").includes(mode)) {
    throw new Error(`This product bundle does not include the ${mode} Product Host`);
  }
}

export const MANAGED_RUNTIME_CLASSES = Object.freeze([
  "io/github/ohyusu/longo/producthost/session/ManagedSessionProductHost.class",
  "io/github/ohyusu/longo/producthost/session/RegisteredManagedWorkspaceHost.class",
  "io/github/ohyusu/longo/durable/postgres/PostgresManagedWorkspaceRuntime.class",
  "io/github/ohyusu/longo/service/ManagedAgentService.class",
  "io/github/ohyusu/longo/client/AgentClient.class",
  "org/postgresql/Driver.class",
]);

export const MANAGED_SBOM_COMPONENTS = Object.freeze([
  "longo-durable",
  "longo-service",
  "longo-client",
  "postgresql",
]);

export function productRuntimeClasses(mode: ProductExecutionMode): readonly string[] {
  return mode === "managed" ? MANAGED_RUNTIME_CLASSES : [];
}

export function productSbomComponents(mode: ProductExecutionMode): readonly string[] {
  return mode === "managed" ? MANAGED_SBOM_COMPONENTS : [];
}

/** Checks the actual selected JDK output before producing a package capability declaration. */
export function requireProductJavaVersion(mode: ProductExecutionMode, versionOutput: string): void {
  const match = /\bversion "([0-9]+)(?:[.\s+"-])/u.exec(versionOutput);
  const major = match === null ? Number.NaN : Number(match[1]);
  if (mode === "managed" ? !Number.isSafeInteger(major) || major < 21 : major !== 17) {
    throw new Error(mode === "managed"
      ? "The managed product distribution requires JDK 21 or later"
      : "The local product distribution gate requires JDK 17");
  }
}
