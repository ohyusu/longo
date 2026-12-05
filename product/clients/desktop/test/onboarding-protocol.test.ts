import assert from "node:assert/strict";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import {
  ONBOARDING_URL,
  onboardingAsset,
  onboardingProtocolResponse,
} from "../main/onboarding-protocol.js";

test("admits only the fixed owned onboarding resources", () => {
  assert.deepEqual(onboardingAsset(ONBOARDING_URL), {
    file: "index.html",
    contentType: "text/html; charset=utf-8",
  });
  assert.deepEqual(onboardingAsset("longo-onboarding://app/i18n.js"), {
    file: "i18n.js",
    contentType: "text/javascript; charset=utf-8",
  });
  for (const rejected of [
    "longo-onboarding://attacker/index.html",
    "longo-onboarding://app/../package.json",
    "longo-onboarding://app/%2e%2e/package.json",
    "longo-onboarding://user@app/index.html",
    "longo-onboarding://app:42/index.html",
    "longo-onboarding://app/index.html?path=/tmp/secret",
    "longo-onboarding://app/index.html#alternate",
    "file:///tmp/index.html",
    "not a URL",
  ]) assert.equal(onboardingAsset(rejected), undefined, rejected);
});

test("serves bounded assets with explicit security headers", async (t) => {
  const root = await mkdtemp(join(tmpdir(), "longo-onboarding-protocol-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  await writeFile(join(root, "index.html"), "<!doctype html><title>Setup</title>\n");
  const served = await onboardingProtocolResponse(new Request(ONBOARDING_URL), root);
  assert.equal(served.status, 200);
  assert.equal(served.headers.get("content-type"), "text/html; charset=utf-8");
  assert.equal(served.headers.get("cache-control"), "no-store");
  assert.equal(served.headers.get("x-content-type-options"), "nosniff");
  assert.match(await served.text(), /Setup/u);

  const missing = await onboardingProtocolResponse(
    new Request("longo-onboarding://app/index.css"),
    root,
  );
  assert.equal(missing.status, 404);
  const rejected = await onboardingProtocolResponse(new Request(ONBOARDING_URL, {
    method: "POST",
  }), root);
  assert.equal(rejected.status, 405);
});
