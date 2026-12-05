import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { assertSingleJavaDependencyVersion } from "../../../../scripts/java-runtime-dependencies.js";
import { productBuildProfile } from "../../../../scripts/product-execution-mode.js";

test("one shared version is accepted across independent Provider dependency graphs", () => {
  assert.doesNotThrow(() => assertSingleJavaDependencyVersion([
    { group: "org.example", name: "shared", version: "1.0" },
    { group: "org.example", name: "shared", version: "1.0" },
  ]));
});

test("all conflicts are reported instead of selecting whichever jar appears first", () => {
  assert.throws(() => assertSingleJavaDependencyVersion([
    { group: "com.github.victools", name: "jsonschema-generator", version: "4.38.0" },
    { group: "com.github.victools", name: "jsonschema-generator", version: "5.0.0" },
    { group: "com.fasterxml.jackson.core", name: "jackson-databind", version: "2.18.12" },
    { group: "com.fasterxml.jackson.core", name: "jackson-databind", version: "2.21.4" },
  ]), (error: unknown) => {
    assert.ok(error instanceof Error);
    assert.match(error.message, /jsonschema-generator \[4\.38\.0, 5\.0\.0\]/u);
    assert.match(error.message, /jackson-databind \[2\.18\.12, 2\.21\.4\]/u);
    return true;
  });
});

test("Jackson 2 and 3 are different Maven coordinates, not a basename conflict", () => {
  assert.doesNotThrow(() => assertSingleJavaDependencyVersion([
    { group: "com.fasterxml.jackson.core", name: "jackson-core", version: "2.18.12" },
    { group: "tools.jackson.core", name: "jackson-core", version: "3.2.4" },
  ]));
});

test("an incomplete SBOM coordinate cannot bypass the check", () => {
  assert.throws(() => assertSingleJavaDependencyVersion([{ name: "jackson-core", version: "2.18.12" }]),
    /missing its Maven group/u);
});

test("assembly checks every input before bom-ref deduplication or jar copying", () => {
  const source = readFileSync(new URL("../../../../scripts/build-terminal-product-distribution.ts", import.meta.url), "utf8");
  const check = source.indexOf("assertSingleJavaDependencyVersion(documents.flatMap(");
  const deduplication = source.indexOf("const components = new Map");
  assert.ok(check > 0 && check < deduplication);
  assert.doesNotMatch(source, /RUNTIME_MODULES\.slice\(/u);
  assert.ok(source.indexOf("await mergeJavaSboms(") < source.indexOf('"org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies"'));
});

test("source and distribution resolve the same single product graph", () => {
  const source = readFileSync(new URL("../../../../scripts/build-terminal-product-distribution.ts", import.meta.url), "utf8");
  const launcher = readFileSync(new URL("../../../../scripts/run-source-web-host.sh", import.meta.url), "utf8");
  assert.match(source, /const RUNTIME_MODULES = Object\.freeze\(\[":longo-web"\]\)/u);
  assert.match(source, /const PRODUCT_PROFILE = productBuildProfile\(executionMode\)/u);
  assert.equal(productBuildProfile("local"), "-Pmanaged-product,desktop-product-providers");
  assert.equal(productBuildProfile("managed"), "-Pmanaged-product,desktop-product-providers");
  assert.equal(source.match(/\["-q", PRODUCT_PROFILE, "-pl"/gu)?.length, 3);
  assert.equal(launcher.match(/"\$product_profile" \\/gu)?.length, 2);
  assert.match(launcher, /AVAILABLE_PROVIDERS=deepseek,openai,openai-compatible,zhipu\n/u);
  assert.match(launcher, /unset .*OPENAI_COMPATIBLE_API_KEY/u);
});
