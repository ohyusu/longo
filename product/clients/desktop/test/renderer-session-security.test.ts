import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { isRendererPermissionAllowed } from "../main/renderer-session-security.js";

const trusted = {
  permission: "clipboard-sanitized-write",
  requestingUrl: "http://127.0.0.1:41329/task/session-1",
  senderId: 7,
  expectedSenderId: 7,
  expectedOrigin: "http://127.0.0.1:41329",
} as const;

describe("Renderer session security", () => {
  test("allows user-initiated clipboard writes only from the current owned Renderer", () => {
    assert.equal(isRendererPermissionAllowed(trusted), true);
  });

  test("denies stale origins, child senders, credentials and malformed URLs", () => {
    assert.equal(isRendererPermissionAllowed({ ...trusted, requestingUrl: "http://127.0.0.1:41330/" }), false);
    assert.equal(isRendererPermissionAllowed({ ...trusted, senderId: 8 }), false);
    assert.equal(isRendererPermissionAllowed({ ...trusted, requestingUrl: "http://user@127.0.0.1:41329/" }), false);
    assert.equal(isRendererPermissionAllowed({ ...trusted, requestingUrl: "not a URL" }), false);
  });

  test("denies every unnecessary Chromium permission even for the owned Renderer", () => {
    for (const permission of ["notifications", "media", "geolocation", "midi", "openExternal"]) {
      assert.equal(isRendererPermissionAllowed({ ...trusted, permission }), false);
    }
  });
});
