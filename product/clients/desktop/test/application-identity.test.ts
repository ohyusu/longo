import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { describe, test } from "node:test";
import {
  configureDesktopApplicationIdentity,
  desktopApplicationName,
  desktopApplicationId,
} from "../main/application-identity.js";

describe("Desktop application identity", () => {
  test("uses the product identity in packages and an isolated internal source identity", () => {
    assert.equal(desktopApplicationName(true), "Longo Code");
    assert.equal(desktopApplicationName(false), "Longo Code Dev");
  });

  test("applies the resolved identity exactly once through the Product-owned boundary", () => {
    const names: string[] = [];
    assert.equal(configureDesktopApplicationIdentity({
      isPackaged: false,
      setName: (name) => names.push(name),
      setDesktopName: () => undefined,
      setAppUserModelId: () => undefined,
    }), "Longo Code Dev");
    assert.deepEqual(names, ["Longo Code Dev"]);

    const mainSource = readFileSync(new URL("../main/index.ts", import.meta.url), "utf8");
    assert.equal(mainSource.match(/configureDesktopApplicationIdentity\(app\)/gu)?.length, 1);
    assert.equal(mainSource.includes("app.setName("), false);
  });

  test("uses matching Linux and Windows identities while isolating development", () => {
    const ids: string[] = [];
    const desktopNames: string[] = [];
    const application = {
      isPackaged: true,
      setName: () => undefined,
      setDesktopName: (name: string) => desktopNames.push(name),
      setAppUserModelId: (id: string) => ids.push(id),
    };
    configureDesktopApplicationIdentity(application, "linux");
    assert.deepEqual(desktopNames, ["io.github.ohyusu.longo.code.desktop"]);
    assert.deepEqual(ids, []);
    configureDesktopApplicationIdentity(application, "win32");
    assert.deepEqual(ids, ["io.github.ohyusu.longo.code"]);
    assert.equal(desktopApplicationId(false), "io.github.ohyusu.longo.code.dev");

    const metadata = JSON.parse(readFileSync(new URL("../package.json", import.meta.url), "utf8"));
    assert.equal(metadata.desktopName, desktopNames[0]);
    assert.equal(metadata.build.appId, ids[0]);
    const builder = createRequire(import.meta.url)("../electron-builder.config.cjs");
    assert.equal(builder.appId, ids[0]);
    assert.equal(builder.linux.syncDesktopName, true);
    assert.equal(builder.linux.desktop.entry.StartupWMClass, metadata.desktopName.replace(/\.desktop$/u, ""));
    assert.equal(builder.linux.executableName, "longo-code");
  });

  test("ships an explicit product icon on every supported desktop platform", () => {
    const build = new URL("../build/", import.meta.url);
    for (const asset of ["icon.svg", "icon.png", "icon.icns", "icon.ico"]) {
      assert.equal(existsSync(new URL(asset, build)), true, `missing Desktop identity asset: ${asset}`);
    }

    const builderConfig = readFileSync(
      new URL("../electron-builder.config.cjs", import.meta.url),
      "utf8",
    );
    assert.match(builderConfig, /mac:\s*\{[\s\S]*?icon:\s*["']build\/icon\.icns["']/u);
    assert.match(builderConfig, /win:\s*\{[\s\S]*?icon:\s*["']build\/icon\.ico["']/u);
    assert.match(builderConfig, /linux:\s*\{[\s\S]*?icon:\s*["']build\/icon\.png["']/u);
  });

  test("keeps the installable target matrix and artifact identity explicit", () => {
    const builderConfig = readFileSync(
      new URL("../electron-builder.config.cjs", import.meta.url),
      "utf8",
    );
    assert.match(builderConfig, /productName:\s*["']Longo Code["']/u);
    assert.match(builderConfig, /artifactName:\s*["']Longo-Code-\$\{version\}-\$\{os\}-\$\{arch\}\.\$\{ext\}["']/u);
    assert.match(builderConfig, /asar:\s*true/u);
    assert.match(builderConfig, /mac:\s*\{[\s\S]*?target:\s*\[["']dmg["'],\s*["']zip["']\]/u);
    assert.match(builderConfig, /win:\s*\{[\s\S]*?target:\s*\[["']nsis["']\]/u);
    assert.match(builderConfig, /linux:\s*\{[\s\S]*?target:\s*\[["']AppImage["'],\s*["']deb["']\]/u);
  });
});
