import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { describe, test } from "node:test";
import { productRuntimeCdsDirectory } from "../../../../scripts/product-execution-mode.js";

describe("Desktop distribution footprint", () => {
  test("uses the CDS directory of each platform's linked JVM", () => {
    assert.equal(productRuntimeCdsDirectory("win32"), "bin/server");
    assert.equal(productRuntimeCdsDirectory("darwin"), "lib/server");
    assert.equal(productRuntimeCdsDirectory("linux"), "lib/server");
  });

  test("ships only the CDS archive reachable by every bounded product launcher", () => {
    const build = source("../../../../scripts/build-terminal-product-distribution.ts");
    const terminal = source("../../terminal/src/args.ts");
    const appServer = source("../../../../packaging/runtime/bin/longo-app-server");
    const web = source("../../../../packaging/runtime/bin/longo-web");

    assert.match(build, /await access\(join\(cdsRoot, "classes\.jsa"\)\)/u);
    assert.match(build, /await rm\(join\(cdsRoot, "classes_nocoops\.jsa"\), \{ force: true \}\)/u);
    for (const launcher of [terminal, appServer, web]) {
      assert.match(launcher, /-Xmx4g/u);
      assert.match(launcher, /-Xshare:on/u);
    }
  });

  test("does not package the standalone terminal as a second Desktop runtime", () => {
    const preparation = source("../scripts/prepare-packaging.ts");
    const distribution = source("../../../../scripts/build-terminal-product-distribution.ts");
    const main = source("../main/index.ts");
    const verification = source("../scripts/verify-packaged-layout.ts");
    assert.match(preparation, /productRoot, "--host-only"/u);
    assert.match(distribution, /if \(!hostOnly\)/u);
    const packagedOverrideGuard = main.indexOf("if (app.isPackaged) return undefined;");
    const productOverride = main.indexOf("process.env.LONGO_PRODUCT_LAUNCHER");
    assert.ok(packagedOverrideGuard >= 0 && productOverride > packagedOverrideGuard
      && productOverride - packagedOverrideGuard < 256);
    assert.ok(main.includes("Packaged Longo Code is missing its bundled Java Product Host"));
    assert.match(verification, /Packaged Desktop contains a standalone Java-authority bypass/u);
  });

  test("stamps the exact bundled Provider manifest into both trusted Java launchers", () => {
    const distribution = source("../../../../scripts/build-terminal-product-distribution.ts");
    const appServer = source("../../../../packaging/runtime/bin/longo-app-server");
    const web = source("../../../../packaging/runtime/bin/longo-web");

    for (const launcher of [appServer, web]) {
      assert.match(launcher, /^LONGO_AVAILABLE_PROVIDERS=deepseek,openai,openai-compatible,zhipu$/mu);
      assert.doesNotMatch(launcher, /^LONGO_AVAILABLE_PROVIDERS=.*anthropic/mu);
    }
    assert.match(distribution, /does not declare the exact bundled Provider manifest/u);
  });

  test("ships independently verified Java and Desktop supply-chain evidence", () => {
    const preparation = source("../scripts/prepare-packaging.ts");
    const distribution = source("../../../../scripts/build-terminal-product-distribution.ts");
    const verification = source("../scripts/verify-packaged-layout.ts");
    assert.match(distribution, /JAVA-SBOM\.cdx\.json/u);
    assert.match(preparation, /generate-desktop-supply-chain\.ts/u);
    assert.match(verification, /DESKTOP-SBOM\.cdx\.json/u);
    assert.match(verification, /Packaged Desktop SBOM does not match app\.asar/u);
    assert.match(verification, /CHROMIUM-THIRD-PARTY-LICENSES\.html/u);
  });
});

function source(relativePath: string): string {
  return readFileSync(new URL(relativePath, import.meta.url), "utf8");
}
