import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { describe, test } from "node:test";
import { join } from "node:path";
import { createContext, runInContext } from "node:vm";
import * as ts from "typescript";
import { credentialEnvironmentName } from "../main/product-credential-scope.js";
import { compiledCredentialMode } from "../scripts/packaged-credential-mode.js";

describe("Desktop packaging mode", () => {
  test("matches the compiled file scope and credential backend together", () => {
    const factory = (local: boolean, backend: string) => `
      function desktopCredentialStore(provider, baseUrl) {
        const file = join9(app.getPath("userData"), credentialFileName(provider, baseUrl, ${local}));
        return new ${backend};
      }`;
    const secure = "SecureDesktopCredentialStore(file, safeStorage, process.platform)";
    const local = "OwnerPrivateDesktopCredentialStore(file)";
    assert.equal(compiledCredentialMode(factory(false, secure)), "release");
    assert.equal(compiledCredentialMode(factory(true, local)), "local-directory");
    assert.equal(compiledCredentialMode(factory(false, local)), undefined);
    assert.equal(compiledCredentialMode(factory(true, secure)), undefined);
    assert.equal(compiledCredentialMode(factory(false, secure) + factory(true, local)), undefined);
    assert.equal(compiledCredentialMode(factory(false, secure).replace("safeStorage", "untrustedStorage")), undefined);
  });

  test("never replaces the release credential boundary with the source-only local mode", () => {
    const manifest = JSON.parse(
      readFileSync(new URL("../package.json", import.meta.url), "utf8"),
    ) as { scripts?: Record<string, string> };
    const directoryPackage = manifest.scripts?.["package:dir"] ?? "";
    const localDirectoryPackage = manifest.scripts?.["package:local-dir"] ?? "";
    const localDirectoryVerification =
      manifest.scripts?.["verify:packaged:local-directory"] ?? "";
    const sourceSmoke = manifest.scripts?.["smoke:source"] ?? "";

    assert.match(directoryPackage, /package:prepare/u);
    assert.doesNotMatch(directoryPackage, /build:local-directory/u);
    assert.match(localDirectoryPackage, /package:prepare:local-directory/u);
    assert.match(localDirectoryPackage, /verify:packaged:local-directory/u);
    assert.match(
      localDirectoryVerification,
      /verify-packaged-layout\.ts --local-directory/u,
    );
    assert.match(sourceSmoke, /build:local-directory/u);

    const preparation = readFileSync(
      new URL("../scripts/prepare-packaging.ts", import.meta.url),
      "utf8",
    );
    assert.match(preparation, /const sdkRoot = join\(projectRoot, "product\/clients\/typescript"\)/u);
    const sdkSteps = preparation.split("\n").filter(line => line.endsWith("], sdkRoot);"));
    assert.equal(sdkSteps.length, 2);
    assert.match(sdkSteps[0]!, /\["install", "--frozen-lockfile", "--ignore-scripts"/u);
    assert.match(sdkSteps[1]!, /\["run", "check"\]/u);
    assert.match(preparation, /productRoot, "--host-only"/u);
    assert.match(
      preparation,
      /localDirectory \? "build:local-directory" : "build"/u,
    );

    const verification = readFileSync(
      new URL("../scripts/verify-packaged-layout.ts", import.meta.url),
      "utf8",
    );
    assert.match(
      verification,
      /verifyPackagedCredentialMode\(appArchive, localDirectory\)/u,
    );
    assert.match(verification, /credential mode does not match/u);
  });
});

describe("packaged smoke configuration isolation", () => {
  test("configured cold start reaches Java configuration despite ambient Provider selection", async () => {
    const f = smokeConfigurationFixture("configured", {
      LONGO_PROVIDER: "openai",
      LONGO_MODEL: "ambient-model-canary",
      OPENAI_API_KEY: "non-secret-ambient-key",
    });
    const selected = await f.selectHostConfiguration();
    assert.equal(f.configurationReads(), 1, "The configured smoke must read the Java-owned configuration");
    assert.equal(selected.provider, "deepseek");
    assert.equal(selected.model, "saved-model-canary");
  });

  test("onboarding starts with fresh configuration and no inherited product settings or provider keys", () => {
    const f = smokeConfigurationFixture("onboarding", {
      LONGO_CONFIG_DIRECTORY: "/ambient/configuration",
      LONGO_EXECUTION_MODE: "managed",
      LONGO_BASE_URL: "https://fixture.invalid",
      LONGO_SANDBOX_BACKEND: "oci",
      DEEPSEEK_API_KEY: "fixture-deepseek",
      openai_api_key: "fixture-openai",
      OPENAI_COMPATIBLE_API_KEY: "fixture-compatible",
      ZHIPU_API_KEY: "fixture-zhipu",
      ANTHROPIC_API_KEY: "fixture-anthropic",
      DISPLAY: ":7",
    });
    assert.equal(f.environment.LONGO_CONFIG_DIRECTORY, "/isolated/onboarding-configuration");
    for (const key of ["LONGO_EXECUTION_MODE", "LONGO_BASE_URL", "LONGO_SANDBOX_BACKEND",
      "DEEPSEEK_API_KEY", "openai_api_key", "OPENAI_COMPATIBLE_API_KEY", "ZHIPU_API_KEY", "ANTHROPIC_API_KEY"]) {
      assert.equal(f.environment[key], undefined, key);
    }
    assert.equal(f.environment.DISPLAY, ":7");
  });

  test("explicit smoke scenarios keep their own Provider while preserving native launch controls", () => {
    const f = smokeConfigurationFixture("explicit", {
      LONGO_PROVIDER: "openai",
      LONGO_MODEL: "ambient-model-canary",
      JAVA_HOME: "/ambient/jdk",
      JAVA_TOOL_OPTIONS: "-Dambient.tools=1",
      _JAVA_OPTIONS: "-Dambient.legacy=1",
      JDK_JAVA_OPTIONS: "-Dambient.launcher=1",
      NODE_OPTIONS: "--ambient-option",
      PATH: "/ambient/bin",
      LANG: "en_US.UTF-8",
    });
    assert.equal(f.environment.LONGO_PROVIDER, "deepseek");
    assert.equal(f.environment.LONGO_MODEL, "deepseek-v4-flash");
    assert.equal(f.environment.JAVA_HOME, "/longo/missing-system-jdk");
    assert.equal(f.environment.JAVA_TOOL_OPTIONS, undefined);
    assert.equal(f.environment._JAVA_OPTIONS, undefined);
    assert.equal(f.environment.JDK_JAVA_OPTIONS, '"-Duser.home=/isolated/jvm home"');
    assert.equal(f.environment.NODE_OPTIONS, undefined);
    assert.equal(f.environment.PATH, "/usr/bin:/bin");
    assert.equal(f.environment.LANG, "en_US.UTF-8");
    assert.equal(f.environment.LONGO_PRODUCT_LAUNCHER, "/usr/bin/false");
    assert.equal(f.environment.LONGO_HOST_LAUNCHER, "/usr/bin/false");
  });
});

function smokeConfigurationFixture(
  kind: "configured" | "onboarding" | "explicit",
  inherited: NodeJS.ProcessEnv,
) {
  const source = (relative: string) => {
    const url = new URL(relative, import.meta.url);
    return ts.createSourceFile(url.pathname, readFileSync(url, "utf8"), ts.ScriptTarget.Latest, true);
  };
  const smoke = source("../scripts/smoke-packaged-app.ts");
  const main = source("../main/index.ts");
  const configuration = source("../main/product-configuration.ts");
  const declaration = (file: ts.SourceFile, name: string) => {
    const node = file.statements.find((item) => ts.isFunctionDeclaration(item) && item.name?.text === name);
    assert.ok(node, `Missing first-party function: ${name}`);
    return node.getText(file).replace(/^export\s+/u, "");
  };
  const initializer = (name: string) => {
    let value: ts.Expression | undefined;
    const visit = (node: ts.Node) => {
      if (value !== undefined) return;
      if (ts.isVariableDeclaration(node) && ts.isIdentifier(node.name) && node.name.text === name) {
        value = node.initializer;
      } else ts.forEachChild(node, visit);
    };
    visit(smoke);
    assert.ok(value, `Missing smoke initializer: ${name}`);
    return value;
  };
  const configured = initializer(kind === "onboarding" ? "onboardingResult" : "configuredColdStartResult");
  assert.ok(ts.isAwaitExpression(configured) && ts.isCallExpression(configured.expression));
  const configuredEnvironment = configured.expression.arguments[0];
  assert.ok(configuredEnvironment);
  const expression = kind === "explicit" ? initializer("environment") : configuredEnvironment;
  assert.ok(ts.isObjectLiteralExpression(expression));
  let reads = 0;
  const saved = { provider: "deepseek", model: "saved-model-canary", reasoningEffort: "high",
    credentialConfigured: true, baseUrl: "" };
  const context = createContext({
    process: { env: inherited, platform: "darwin" },
    join,
    jvmUserHome: "/isolated/jvm home",
    smokeRoot: "/isolated",
    configurationRoot: "/isolated/configuration",
    workspace: "/isolated/workspace",
    sessions: "/isolated/sessions",
    stateRoot: "/isolated/state",
    PLACEHOLDER_CREDENTIAL: "non-secret-smoke-key",
    getProductConfiguration: async () => {
      reads += 1;
      return { supported: true, value: saved };
    },
    credentialEnvironmentName,
    javaHostCredentialEnvironment: async () => ({ DEEPSEEK_API_KEY: "test-packaged-key" }),
    productHostEnvironment: (_environment: unknown, selected: typeof saved) => selected,
    app: { getPath: () => "/isolated/user-data" },
    BUNDLED_PRODUCT_PROVIDERS: "deepseek,openai",
  });
  // Run the actual smoke environment expressions and production selection path.
  // Only the Java configuration I/O, credential lookup and process spawn boundary
  // are fakes; the decision to read configuration is not reproduced by this test.
  const code = [
    declaration(smoke, "cleanRoomBaseEnvironment"),
    ...configuration.statements.filter(ts.isFunctionDeclaration)
      .map((node) => node.getText(configuration).replace(/^export\s+/u, "")),
    declaration(main, "javaHostProcessEnvironment"),
    `var childEnvironment = (${expression.getText(smoke)}); process.env = childEnvironment;`,
  ].join("\n");
  runInContext(ts.transpileModule(code, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  }).outputText, context);
  return {
    environment: runInContext("childEnvironment", context) as NodeJS.ProcessEnv,
    configurationReads: () => reads,
    selectHostConfiguration: (): Promise<typeof saved> =>
      runInContext("javaHostProcessEnvironment(workspace)", context),
  };
}
