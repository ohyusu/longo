import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { desktopStartupSurfaceUrl } from "../main/startup-surface.js";

function decodeSurface(url: string): string {
  assert.match(url, /^data:text\/html;charset=utf-8,/u);
  return decodeURIComponent(url.slice(url.indexOf(",") + 1));
}

describe("Desktop startup surface", () => {
  test("shows user-facing Chinese cold-start progress without runtime terminology", () => {
    const html = decodeSurface(desktopStartupSurfaceUrl("zh-CN", false, "longo"));
    assert.match(html, /正在打开 longo/u);
    assert.match(html, /正在恢复本机任务记录/u);
    assert.match(html, /background:#f3f4f1/u);
    assert.doesNotMatch(html, /Java|Host|WebSocket|Runtime/u);
    assert.doesNotMatch(html, /<script/u);
  });

  test("uses the restrained dark palette and escapes an untrusted directory label", () => {
    const html = decodeSurface(desktopStartupSurfaceUrl("en-US", true, "<repo>&\"name\""));
    assert.match(html, /Opening &lt;repo&gt;&amp;&quot;name&quot;/u);
    assert.match(html, /background:#0c0f0d/u);
    assert.match(html, /default-src 'none'/u);
    assert.doesNotMatch(html, /<repo>/u);
  });

  test("keeps supplementary project characters whole at the UTF-16 display boundary", () => {
    for (const [prefixLength, expected] of [
      [79, "x".repeat(79)],
      [78, "x".repeat(78) + "😀"],
    ] as const) {
      const html = decodeSurface(desktopStartupSurfaceUrl(
        "en-US", false, "x".repeat(prefixLength) + "😀",
      ));
      assert.ok(html.includes(`<p class="title">Opening ${expected}</p>`));
      assert.doesNotMatch(html, /�/u);
    }
  });

  test("bounds the displayed project label", () => {
    const html = decodeSurface(desktopStartupSurfaceUrl("en-US", true, "x".repeat(200)));
    assert.match(html, new RegExp(`Opening ${"x".repeat(80)}<`, "u"));
    assert.doesNotMatch(html, new RegExp("x".repeat(81), "u"));
  });
});
