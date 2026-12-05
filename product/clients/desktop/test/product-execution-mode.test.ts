import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { test } from "node:test";
import {
  productBuildProfile,
  productExecutionManifest,
  productExecutionMode,
  productHostClass,
  PRODUCT_STATUS_HOST_CLASS,
  productRuntimeModules,
  productRuntimeClasses,
  productSbomComponents,
  requireProductJavaVersion,
  requirePackagedExecutionMode,
  type ProductExecutionMode,
} from "../../../../scripts/product-execution-mode.js";
import { bundledProductHostArguments } from "../main/product-execution-mode.js";
import { productHostEnvironment } from "../main/product-host-environment.js";

const privateConfiguration = Object.freeze({
  LONGO_MANAGED_CONFIGURATION_FILE: "/private/managed configuration.json",
});

test("execution mode is explicit, defaults to local, and has no unknown fallback", () => {
  assert.equal(productExecutionMode(undefined), "local");
  for (const mode of ["local", "managed"] as const) {
    assert.equal(productExecutionMode(mode), mode);
    requirePackagedExecutionMode(mode, productExecutionManifest(mode));
  }
  for (const mode of ["", "durable-v1", "durable", "DURABLE-V1", " durable-v1", "local\n", "managed-session", "MANAGED"]) {
    assert.throws(() => productExecutionMode(mode), /must be local or managed/u);
  }
  assert.throws(() => requirePackagedExecutionMode("local", "local\nunknown\n"), /invalid/u);
  assert.throws(() => requirePackagedExecutionMode("managed", productExecutionManifest("local")), /does not include/u);
  assert.throws(() => requirePackagedExecutionMode("local", "local\ndurable-v1\n"), /invalid/u);
});

test("Managed runtime includes the compiler required by native COMPILED execution", () => {
  assert.ok(productRuntimeModules("managed").split(",").includes("jdk.compiler"));
  assert.equal(productRuntimeModules("local").split(",").includes("jdk.compiler"), false);
});

test("Managed packaging requires its real Host/runtime closure and a measured JDK 21 or later", () => {
  for (const major of [21, 25]) {
    assert.doesNotThrow(() => requireProductJavaVersion("managed", `openjdk version "${major}.0.1" 2026-10-20`));
  }
  for (const output of ['openjdk version "17.0.19"', 'openjdk version "20.0.2"', 'unknown runtime', 'version "1.8.0"']) {
    assert.throws(() => requireProductJavaVersion("managed", output), /requires JDK 21 or later/u);
  }
  assert.doesNotThrow(() => requireProductJavaVersion("local", 'openjdk version "17.0.19"'));
  assert.throws(() => requireProductJavaVersion("local", 'openjdk version "25.0.1"'), /requires JDK 17/u);
  assert.ok(productRuntimeClasses("managed").includes(productHostClass("managed").replaceAll(".", "/") + ".class"));
  assert.ok(productRuntimeClasses("managed").includes("io/github/ohyusu/longo/durable/postgres/PostgresManagedWorkspaceRuntime.class"));
  assert.ok(productSbomComponents("managed").includes("longo-client"));
  assert.ok(productSbomComponents("managed").includes("longo-service"));
  assert.equal(productRuntimeClasses("managed").some(value => value.includes("DurableCodeProductHost")), false);
});

test("Desktop Managed selection keeps its trusted configuration out of Java arguments and never falls back", () => {
  withDirectory((root) => {
    mkdirSync(join(root, "product"));
    writeFileSync(join(root, "product/EXECUTION_MODES"), productExecutionManifest("managed"));
    const environment = productHostEnvironment(
      { ...privateConfiguration, LONGO_EXECUTION_MODE: "managed" },
      { provider: "deepseek", model: "deepseek-v4-flash", reasoningEffort: "auto", credentialConfigured: false },
      {}, "/user-data", "/workspace", "deepseek",
    );
    assert.equal(environment.LONGO_MANAGED_CONFIGURATION_FILE, privateConfiguration.LONGO_MANAGED_CONFIGURATION_FILE);
    const arguments_ = bundledProductHostArguments(root, environment);
    assert.equal(arguments_[0], `-Dlongo.appserver.host=${productHostClass("managed")}`);
    assert.equal(arguments_.some(value => value.includes(privateConfiguration.LONGO_MANAGED_CONFIGURATION_FILE)), false);
    assert.deepEqual(bundledProductHostArguments(root, {}), [
      `-Dlongo.appserver.host=${productHostClass("local")}`,
      `-Dlongo.appserver.statusHost=${PRODUCT_STATUS_HOST_CLASS}`,
    ]);
    writeFileSync(join(root, "product/EXECUTION_MODES"), productExecutionManifest("local"));
    assert.throws(() => bundledProductHostArguments(root, environment), /does not include/u);
  });
});

for (const mode of ["local", "managed"] as const) {
  test(`source shell selects ${mode} profile and Host without leaking private config into argv`,
    { skip: process.platform === "win32" }, () => withDirectory((root) => {
      copySource("../../../../scripts/run-source-web-host.sh", join(root, "scripts/run-source-web-host.sh"));
      const capture = join(root, "calls.jsonl");
      writeFakeExecutable(join(root, "mvnw"));
      writeFakeExecutable(join(root, "test-jdk/bin/java"));
      const result = spawnSync("sh", [join(root, "scripts/run-source-web-host.sh"),
        "--no-open", "--startup-frame=json", "--parent-pid=123"], {
        encoding: "utf8",
        env: { ...testEnvironment(mode, capture), JAVA_HOME: join(root, "test-jdk") },
      });
      assert.equal(result.status, 0, result.stderr);
      const calls = readFileSync(capture, "utf8").trim().split("\n").map(parseCall);
      assert.equal(calls.length, 3);
      for (const call of calls) {
        assert.deepEqual(call.privateConfiguration, privateConfiguration);
        for (const secret of Object.values(privateConfiguration)) assert.equal(call.args.includes(secret), false);
      }
      for (const call of calls.slice(0, 2)) assert.ok(call.args.includes(productBuildProfile(mode)));
      assert.ok(calls[1]!.args.includes("org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath"));
      assert.ok(calls[1]!.args.includes("-Dmdep.regenerateFile=true"));
      const javaArguments = calls[2]!.args;
      assert.ok(javaArguments.includes(`-Dlongo.appserver.host=${productHostClass(mode)}`));
      assert.ok(javaArguments.includes(`-Dlongo.appserver.statusHost=${PRODUCT_STATUS_HOST_CLASS}`));
      assert.equal(javaArguments[javaArguments.indexOf("-cp") + 1],
        `${root}/product/longo-web/target/classes:/fixture dependency/runtime.jar`);
      assert.deepEqual(javaArguments.slice(-3), ["--no-open", "--startup-frame=json", "--parent-pid=123"]);
      const exportedClasspath = calls[1]!.args.find(argument => argument.startsWith("-Dmdep.outputFile="))!.slice("-Dmdep.outputFile=".length);
      assert.throws(() => readFileSync(exportedClasspath), { code: "ENOENT" });
    }));

  for (const launcher of ["longo-web", "longo-app-server"]) {
    test(`packaged ${launcher} selects ${mode} before dispatching Java`,
      { skip: process.platform === "win32" }, () => withDirectory((root) => {
        for (const file of [launcher, "longo-host-mode"]) {
          copySource(`../../../../packaging/runtime/bin/${file}`, join(root, "runtime/bin", file));
        }
        mkdirSync(join(root, "runtime/lib"), { recursive: true });
        writeFakeExecutable(join(root, "runtime/jre/bin/java"));
        writeFileSync(join(root, "EXECUTION_MODES"), productExecutionManifest(mode));
        const capture = join(root, "calls.jsonl");
        const result = spawnSync("sh", [join(root, "runtime/bin", launcher), "--provider-status=json"], {
          encoding: "utf8", env: testEnvironment(mode, capture),
        });
        assert.equal(result.status, 0, result.stderr);
        const call = parseCall(readFileSync(capture, "utf8").trim());
        assert.ok(call.args.includes(`-Dlongo.appserver.host=${productHostClass(mode)}`));
        assert.ok(call.args.includes(`-Dlongo.appserver.statusHost=${PRODUCT_STATUS_HOST_CLASS}`));
        assert.deepEqual(call.privateConfiguration, privateConfiguration);
        if (mode !== "local") {
          writeFileSync(join(root, "EXECUTION_MODES"), productExecutionManifest("local"));
          const denied = spawnSync("sh", [join(root, "runtime/bin", launcher)], {
            encoding: "utf8", env: testEnvironment(mode, capture),
          });
          assert.equal(denied.status, 126);
          assert.match(denied.stderr, /does not include/u);
          assert.equal(readFileSync(capture, "utf8").trim().split("\n").length, 1);
        }
      }));
  }
}

test("source launch removes its private classpath file when Maven export fails",
  { skip: process.platform === "win32" }, () => withDirectory((root) => {
  copySource("../../../../scripts/run-source-web-host.sh", join(root, "scripts/run-source-web-host.sh"));
  writeFakeExecutable(join(root, "mvnw"));
  writeFakeExecutable(join(root, "test-jdk/bin/java"));
  const capture = join(root, "calls.jsonl");
  const result = spawnSync("sh", [join(root, "scripts/run-source-web-host.sh"), "--provider-status=json"], {
    encoding: "utf8",
    env: { ...testEnvironment("managed", capture), JAVA_HOME: join(root, "test-jdk"), FAIL_CLASSPATH: "1" },
  });
  assert.equal(result.status, 23);
  const calls = readFileSync(capture, "utf8").trim().split("\n").map(parseCall);
  assert.equal(calls.length, 2, "failed export must not launch execution authority");
  const exportedClasspath = calls[1]!.args.find(argument => argument.startsWith("-Dmdep.outputFile="))!.slice("-Dmdep.outputFile=".length);
  assert.throws(() => readFileSync(exportedClasspath), { code: "ENOENT" });
}));

test("retired Product selection is rejected before source or packaged child dispatch",
  { skip: process.platform === "win32" }, () => withDirectory((root) => {
    copySource("../../../../scripts/run-source-web-host.sh", join(root, "scripts/run-source-web-host.sh"));
    for (const file of ["longo-web", "longo-app-server", "longo-host-mode"]) {
      copySource(`../../../../packaging/runtime/bin/${file}`, join(root, "runtime/bin", file));
    }
    mkdirSync(join(root, "runtime/lib"), { recursive: true });
    writeFakeExecutable(join(root, "runtime/jre/bin/java"));
    writeFakeExecutable(join(root, "mvnw"));
    writeFileSync(join(root, "EXECUTION_MODES"), productExecutionManifest("managed"));
    const capture = join(root, "calls.jsonl");
    for (const launcher of ["scripts/run-source-web-host.sh", "runtime/bin/longo-web",
      "runtime/bin/longo-app-server"]) {
      const result = spawnSync("sh", [join(root, launcher), "--provider-status=json"], {
        encoding: "utf8", env: { ...process.env, LONGO_EXECUTION_MODE: "durable-v1", CAPTURE_CALLS: capture },
      });
      assert.equal(result.status, 2);
      assert.match(result.stderr, /must be local or managed/u);
      assert.throws(() => readFileSync(capture), { code: "ENOENT" });
    }
    writeFileSync(join(root, "EXECUTION_MODES"), "local\ndurable-v1\n");
    const result = spawnSync("sh", [join(root, "runtime/bin/longo-web")], {
      encoding: "utf8", env: testEnvironment("local", capture),
    });
    assert.equal(result.status, 126);
    assert.match(result.stderr, /manifest is invalid/u);
    assert.throws(() => readFileSync(capture), { code: "ENOENT" });
  }));

interface CapturedCall {
  readonly args: readonly string[];
  readonly privateConfiguration: Record<string, string>;
}

function parseCall(line: string): CapturedCall {
  return JSON.parse(line) as CapturedCall;
}

function testEnvironment(mode: ProductExecutionMode, capture: string): NodeJS.ProcessEnv {
  return {
    ...process.env, ...privateConfiguration,
    LONGO_EXECUTION_MODE: mode,
    CAPTURE_CALLS: capture,
  };
}

function writeFakeExecutable(path: string): void {
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, `#!${process.execPath}
const {appendFileSync,writeFileSync} = require("node:fs");
const output = process.argv.find(argument => argument.startsWith("-Dmdep.outputFile="));
if (output) writeFileSync(output.slice("-Dmdep.outputFile=".length), "/fixture dependency/runtime.jar");
const keys = ${JSON.stringify(Object.keys(privateConfiguration))};
appendFileSync(process.env.CAPTURE_CALLS, JSON.stringify({
  args: process.argv.slice(2),
  privateConfiguration: Object.fromEntries(keys.map(key => [key, process.env[key]]))
}) + "\\n");
if (output && process.env.FAIL_CLASSPATH === "1") process.exit(23);
`, { mode: 0o755 });
}

function copySource(source: string, destination: string): void {
  mkdirSync(dirname(destination), { recursive: true });
  copyFileSync(new URL(source, import.meta.url), destination);
}

function withDirectory(action: (root: string) => void): void {
  const root = mkdtempSync(join(tmpdir(), "product-execution-mode-"));
  try { action(root); } finally { rmSync(root, { recursive: true, force: true }); }
}
