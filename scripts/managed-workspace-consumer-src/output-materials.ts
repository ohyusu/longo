import { readFile } from "node:fs/promises";
import { join } from "node:path";

/** Read evidence from the loopback service and credential created by prepare.py for this run. */
export async function readOutputMaterials(
  root: string, configurationFile: string, scope: string, contentRefs: readonly string[],
): Promise<unknown[]> {
  const preparation = JSON.parse(await readFile(join(root, "preparation-input.json"), "utf8"));
  const product = JSON.parse(await readFile(configurationFile, "utf8"));
  const service = new URL(preparation.serviceEndpoint);
  const port = Number(service.port);
  const origin = `http://127.0.0.1:${port}`;
  const credentialFile = join(root, "private", "business-token");
  if (port < 1024 || preparation.serviceEndpoint !== origin || product.endpoint !== origin
      || product.credentialFile !== credentialFile) {
    throw new Error("Material reads require this run's prepared service and business credential");
  }

  const token = (await readFile(credentialFile, "utf8")).trim();
  const materials: unknown[] = [];
  for (const contentRef of contentRefs) {
    const response = await fetch(`${origin}/v1/materials/${encodeURIComponent(contentRef)}`, {
      headers: { Authorization: "Bearer " + token, "CFA-Command-Scope": scope, Accept: "application/json" },
      redirect: "error",
    });
    if (response.status !== 200) throw new Error(`Material read returned HTTP ${response.status}`);
    materials.push(await response.json());
  }
  return materials;
}
