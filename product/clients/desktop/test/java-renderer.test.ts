import assert from "node:assert/strict";
import test from "node:test";
import {
  isOwnedJavaRendererUrl,
  javaRendererLocation,
  javaRendererLoadFailure,
  ownedJavaRendererSessionId,
} from "../main/java-renderer.js";
import type { JavaHostStartupFrame } from "../main/startup-frame.js";

const startup: JavaHostStartupFrame = Object.freeze({
  protocolVersion: 1,
  appProtocolSha256: "a".repeat(64),
  pid: 12_345,
  port: 41_329,
  epoch: "E".repeat(22),
  capability: "C".repeat(43),
});

test("builds a Java-owned same-origin renderer URL without request credential leakage", () => {
  const location = javaRendererLocation(startup);
  assert.equal(location.origin, "http://127.0.0.1:41329");
  assert.equal(location.url, `http://127.0.0.1:41329/#token=${"C".repeat(43)}`);
  assert.equal(new URL(location.url).search, "");
  assert.equal(new URL(location.url).hash.slice(1), `token=${"C".repeat(43)}`);
});

test("carries an optional task selection only in the one-time bootstrap fragment", () => {
  const location = javaRendererLocation(startup, "session:review-12");
  const parsed = new URL(location.url);
  assert.equal(parsed.search, "");
  assert.equal(new URLSearchParams(parsed.hash.slice(1)).get("session"), "session:review-12");
  assert.equal(new URLSearchParams(parsed.hash.slice(1)).get("token"), "C".repeat(43));
});

test("does not expose bootstrap URLs through renderer navigation failures", () => {
  const location = javaRendererLocation(startup);
  const nativeFailure = Object.assign(new Error("ERR_CONNECTION_REFUSED (-102) loading " + location.url), {
    code: "ERR_CONNECTION_REFUSED",
    errno: -102,
    url: location.url,
  });
  const failure = javaRendererLoadFailure(nativeFailure);
  assert.equal(failure.message, "Java Host renderer could not be loaded (network error -102)");
  assert.equal(failure.cause, undefined);
  assert.equal(Object.hasOwn(failure, "url"), false);
  assert.doesNotMatch(failure.stack ?? "", /token=|C{43}/u);

  const malformedFailure = { code: location.url, errno: location.url, message: location.url };
  assert.equal(javaRendererLoadFailure(malformedFailure).message, "Java Host renderer could not be loaded");
});

test("owns only the exact active Java Host origin", () => {
  const origin = javaRendererLocation(startup).origin;
  for (const accepted of [
    `${origin}/`,
    `${origin}/index.html`,
    `${origin}/settings?tab=models`,
  ]) {
    assert.equal(isOwnedJavaRendererUrl(accepted, origin), true, accepted);
  }
  for (const rejected of [
    "http://127.0.0.1:41330/",
    "http://localhost:41329/",
    "http://127.0.0.1.attacker.example:41329/",
    "https://127.0.0.1:41329/",
    "http://user@127.0.0.1:41329/",
    "longo-app://renderer/index.html",
    "not a URL",
  ]) {
    assert.equal(isOwnedJavaRendererUrl(rejected, origin), false, rejected);
  }
});

test("extracts a task launch hint only from an owned Renderer URL", () => {
  const origin = javaRendererLocation(startup).origin;
  assert.equal(
    ownedJavaRendererSessionId(`${origin}/?session=session%3Areview-12`, origin),
    "session:review-12",
  );
  assert.equal(ownedJavaRendererSessionId(`${origin}/?session=bad%20task`, origin), undefined);
  assert.equal(ownedJavaRendererSessionId(`${origin}/`, origin), undefined);
  assert.equal(
    ownedJavaRendererSessionId("http://127.0.0.1:41330/?session=session:review-12", origin),
    undefined,
  );
});
