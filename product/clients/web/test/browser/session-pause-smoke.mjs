import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createServer } from "node:http";
import { cpSync, existsSync, mkdirSync, readFileSync, readdirSync, symlinkSync, writeFileSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";
import { chromium, expect } from "@playwright/test";

// Bounded local UI fixture: freezes product source, reuses installed dependencies, and never starts a real backend.
const web = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const repository = resolve(web, "../../..");
const allowed = join(repository, "target/session-pause-smoke");
const output = resolve(process.argv[2] ?? join(allowed, "browser"));
assert.ok(output.startsWith(allowed + "/") && !existsSync(output), "Use a new evidence directory within this task target");
mkdirSync(output, { recursive: true });
const frozen = join(output, "frozen");
mkdirSync(frozen);
cpSync(join(web, "src"), join(frozen, "src"), { recursive: true });
cpSync(join(web, "tsconfig.json"), join(frozen, "tsconfig.json"));
mkdirSync(join(frozen, "test/browser"), { recursive: true });
mkdirSync(join(frozen, "test/runtime-fixtures"), { recursive: true });
cpSync(join(web, "test/browser/session-pause-fixture.tsx"), join(frozen, "test/browser/session-pause-fixture.tsx"));
cpSync(join(web, "test/runtime-fixtures/session-authority.ts"), join(frozen, "test/runtime-fixtures/session-authority.ts"));
mkdirSync(join(frozen, "node_modules/@ohyusu/longo-app-client"), { recursive: true });
const sdk = join(repository, "product/clients/typescript");
cpSync(join(sdk, "dist"), join(frozen, "node_modules/@ohyusu/longo-app-client/dist"), { recursive: true });
cpSync(join(sdk, "package.json"), join(frozen, "node_modules/@ohyusu/longo-app-client/package.json"));
for (const dependency of ["react", "react-dom", "scheduler"]) {
  symlinkSync(join(web, "node_modules", dependency), join(frozen, "node_modules", dependency), "dir");
}
function files(root) {
  return readdirSync(root, { withFileTypes: true }).flatMap(item => item.isDirectory()
    ? files(join(root, item.name)) : item.isFile() ? [join(root, item.name)] : []);
}
const frozenFiles = files(frozen).sort().map(path => {
  const bytes = readFileSync(path);
  return { path: relative(frozen, path), bytes: bytes.length, sha256: createHash("sha256").update(bytes).digest("hex") };
});
writeFileSync(join(output, "source-hashes.json"), JSON.stringify({ repository, frozenFiles }, null, 2) + "\n");
const bundled = await build({
  entryPoints: [join(frozen, "test/browser/session-pause-fixture.tsx")],
  outfile: join(output, "app.js"), bundle: true, format: "esm", platform: "browser", target: "es2022",
  jsx: "automatic", tsconfig: join(frozen, "tsconfig.json"), sourcemap: "external", metafile: true,
  plugins: [{
    name: "fixture-function-wrapper",
    setup(builder) {
      // The shared fixture only uses vi.fn to wrap functions. Browser assertions live in this runner.
      builder.onResolve({ filter: /^vitest$/ }, () => ({ path: "fixture-functions", namespace: "fixture" }));
      builder.onLoad({ filter: /.*/, namespace: "fixture" }, () => ({ contents: "export const vi = { fn: implementation => implementation };", loader: "js" }));
    },
  }],
});
writeFileSync(join(output, "bundle-metafile.json"), JSON.stringify(bundled.metafile, null, 2) + "\n");
const html = '<!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>Session pause controlled fixture</title><style>'
  + 'body{font:17px/1.6 system-ui,sans-serif;background:#f4f6f8;color:#152536;margin:0}main{max-width:1000px;margin:40px auto;padding:24px}h1{font-size:27px}section{background:white;border:1px solid #a9b9c7;border-radius:10px;padding:24px}h3{margin-top:0}button{font:inherit;padding:8px 16px;margin:6px;border:1px solid #5f7b92;border-radius:6px;background:#e8f1fa;cursor:pointer}button:disabled{opacity:.45;cursor:default}li{margin:12px 0}pre{font-size:12px;max-height:220px;overflow:auto;white-space:pre-wrap}.fixture-notice,aside{padding:14px;background:#fff5d9;border-left:4px solid #ad7c00}aside{font-size:13px;margin-top:20px;background:#eef2f5}aside p{margin:5px 0}summary{cursor:pointer}</style><div id="root"></div><script type="module" src="/app.js"></script></html>';
const server = createServer((request, response) => {
  if (new URL(request.url ?? "/", "http://127.0.0.1").pathname === "/app.js") {
    response.writeHead(200, { "Content-Type": "text/javascript; charset=utf-8" }); response.end(readFileSync(join(output, "app.js")));
  } else {
    response.writeHead(200, { "Content-Type": "text/html; charset=utf-8" }); response.end(html);
  }
});
await new Promise((done, fail) => { server.once("error", fail); server.listen(0, "127.0.0.1", done); });
const address = server.address();
assert.ok(address && typeof address !== "string");
const base = "http://127.0.0.1:" + address.port;
let browser, context;
const events = [], errors = [];
try {
  const executable = chromium.executablePath();
  assert.ok(existsSync(executable), "Installed Chromium is required; this runner never downloads one");
  browser = await chromium.launch({ headless: true });
  context = await browser.newContext({ viewport: { width: 1280, height: 900 }, locale: "zh-CN" });
  await context.tracing.start({ screenshots: true, snapshots: true, sources: true });
  const page = await context.newPage();
  page.on("pageerror", error => errors.push(error.message));
  const capture = () => page.evaluate(() => window.__pauseFixture.capture());
  const ready = async mode => {
    await page.goto(base + "/?mode=" + mode);
    await page.waitForFunction(() => window.__pauseFixture?.ready === true);
  };
  await ready("supported");
  await expect(page.getByRole("button", { name: "暂停执行", exact: true })).toBeEnabled();
  const initial = await capture();
  assert.equal(initial.support, "SUPPORTED"); assert.equal(initial.journalCount, 0); assert.ok(initial.creationReads > 0);
  await page.getByRole("button", { name: "暂停执行", exact: true }).click();
  await expect(page.getByTestId("ack")).toHaveText("ACCEPTED");
  await expect(page.getByText("已暂停", { exact: true })).toHaveCount(0);
  const ack = await capture(); assert.equal(ack.gate, undefined); assert.equal(ack.accepted, "ACCEPTED");
  events.push({ scenario: "ack-does-not-settle", observed: ack });
  await page.screenshot({ path: join(output, "01-ack-waiting.png"), fullPage: true });

  await page.evaluate(() => window.__pauseFixture.requested());
  await expect(page.locator("section").getByRole("status")).toHaveText("正在暂停");
  await page.screenshot({ path: join(output, "02-pause-requested.png"), fullPage: true });
  await page.evaluate(() => window.__pauseFixture.paused());
  await expect(page.locator("section").getByRole("status")).toHaveText("已暂停");
  const paused = await capture(); assert.equal(paused.activeCauses.length, 2);
  events.push({ scenario: "source-observation-settles", observed: paused });

  await page.evaluate(() => window.__pauseFixture.reopenWithoutJournal());
  await expect(page.locator("section").getByRole("status")).toHaveText("已暂停");
  const reopened = await capture();
  assert.equal(reopened.journalCount, 0); assert.ok(reopened.creationReads > initial.creationReads);
  assert.deepEqual(reopened.activeCauses, paused.activeCauses);
  events.push({ scenario: "reopen-original-profile-without-journal", observed: reopened });
  await page.screenshot({ path: join(output, "03-reopened-two-causes.png"), fullPage: true });

  await page.getByRole("button", { name: /继续/ }).first().click();
  await expect(page.getByRole("button", { name: /继续/ })).toHaveCount(1);
  const firstRelease = await capture();
  assert.equal(firstRelease.gate, "PAUSED");
  assert.deepEqual(firstRelease.activeCauses, [paused.activeCauses[1]]);
  assert.deepEqual(firstRelease.offers.at(-1).params.request.causeRef, paused.activeCauses[0]);
  assert.equal(JSON.stringify(firstRelease.offers.at(-1)).includes('"actor"'), false);
  events.push({ scenario: "release-exact-first-cause", observed: firstRelease });
  await page.screenshot({ path: join(output, "04-second-cause-remains.png"), fullPage: true });
  await page.getByRole("button", { name: /继续/ }).click();
  await expect(page.getByRole("button", { name: "暂停执行", exact: true })).toBeEnabled();
  const open = await capture(); assert.equal(open.gate, "OPEN"); assert.equal(open.activeCauses.length, 0);
  assert.deepEqual(open.offers.at(-1).params.request.causeRef, paused.activeCauses[1]);
  events.push({ scenario: "release-exact-second-cause", observed: open });

  for (const mode of ["unsupported", "unknown"]) {
    await ready(mode);
    await expect(page.getByRole("button", { name: "暂停执行", exact: true })).toHaveCount(0);
    await expect(page.getByRole("button", { name: /继续/ })).toHaveCount(0);
    const state = await capture();
    assert.equal(state.support, mode === "unsupported" ? "UNSUPPORTED" : "UNKNOWN"); assert.equal(state.pauseReads, 0);
    assert.equal(state.offers.length, 0); assert.ok(state.creationReads > 0);
    events.push({ scenario: mode + "-profile-hides-controls-and-skips-state-read", observed: state });
    await page.screenshot({ path: join(output, mode + "-profile.png"), fullPage: true });
  }
  assert.deepEqual(errors, []);
  const result = { status: "PASS", scope: "Installed Chromium; frozen actual SessionPauseControls, SessionControlStore and i18n; controlled authority fixture, not a real backend",
    scenarios: events.length, executable, browserVersion: browser.version(), downloads: false, realProvider: false, resourceWorkspace: false, errors, events };
  writeFileSync(join(output, "result.json"), JSON.stringify(result, null, 2) + "\n");
  process.stdout.write(JSON.stringify({ status: result.status, scenarios: result.scenarios, output, browserVersion: result.browserVersion, fixture: true }) + "\n");
} catch (error) {
  writeFileSync(join(output, "failure.json"), JSON.stringify({ error: String(error), errors, events }, null, 2) + "\n");
  throw error;
} finally {
  if (context) await context.tracing.stop({ path: join(output, "trace.zip") });
  if (browser) await browser.close();
  await new Promise(done => server.close(done));
}
