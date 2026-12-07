import { expect, test } from "bun:test";
import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { readOutputMaterials } from "../managed-workspace-consumer-src/output-materials.ts";

test("reads materials only from the prepared workspace service with its fixture credential", async () => {
  const root = await mkdtemp(join(tmpdir(), "longo-material-consumer-"));
  const config = join(root, "product.json");
  const credentialFile = join(root, "private", "business-token");
  const paths: string[] = [];
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch(request) {
      const path = new URL(request.url).pathname;
      paths.push(path);
      if (path.endsWith("/moved")) return Response.redirect(new URL("/other", request.url));
      return Response.json({
        authorized: request.headers.get("Authorization") === "Bearer fixture",
        scope: request.headers.get("CFA-Command-Scope"),
      });
    },
  });
  try {
    const endpoint = server.url.origin;
    await writeFile(join(root, "preparation-input.json"), JSON.stringify({ serviceEndpoint: endpoint }));
    await mkdir(join(root, "private"));
    await writeFile(credentialFile, "fixture\n");
    await writeFile(config, JSON.stringify({ endpoint, credentialFile }));
    expect(await readOutputMaterials(root, config, "demo", ["a/b"])).toEqual([{ authorized: true, scope: "demo" }]);
    await expect(readOutputMaterials(root, config, "demo", ["moved"])).rejects.toThrow();
    for (const changed of [{ endpoint: endpoint + "/other", credentialFile }, { endpoint, credentialFile: config }]) {
      await writeFile(config, JSON.stringify(changed));
      await expect(readOutputMaterials(root, config, "demo", ["a"])).rejects.toThrow("prepared service");
    }
    expect(paths).toEqual(["/v1/materials/a%2Fb", "/v1/materials/moved"]);
  } finally {
    server.stop(true);
    await rm(root, { recursive: true, force: true });
  }
});
