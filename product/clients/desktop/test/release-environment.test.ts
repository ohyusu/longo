import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { releaseEnvironmentFailure } from "../scripts/verify-release-environment.js";

describe("signed Desktop release environment", () => {
  test("requires signing and notarization for macOS", () => {
    assert.match(releaseEnvironmentFailure("darwin", {}) ?? "", /CSC_LINK/u);
    assert.match(releaseEnvironmentFailure("darwin", {
      CSC_LINK: "identity",
      CSC_KEY_PASSWORD: "password",
    }) ?? "", /Notarization/u);
    assert.equal(releaseEnvironmentFailure("darwin", {
      CSC_LINK: "identity",
      CSC_KEY_PASSWORD: "password",
      APPLE_API_KEY: "/private/key.p8",
      APPLE_API_KEY_ID: "KEY123",
      APPLE_API_ISSUER: "issuer",
    }), undefined);
  });

  test("requires a signing identity for Windows", () => {
    assert.match(releaseEnvironmentFailure("win32", {}) ?? "", /CSC_LINK/u);
    assert.equal(releaseEnvironmentFailure("win32", {
      CSC_LINK: "identity",
      CSC_KEY_PASSWORD: "password",
    }), undefined);
  });

  test("rejects unsupported release hosts and unbounded secret input", () => {
    assert.match(releaseEnvironmentFailure("linux", {}) ?? "", /unsupported/u);
    assert.match(releaseEnvironmentFailure("win32", {
      CSC_LINK: "identity\ninvalid",
      CSC_KEY_PASSWORD: "password",
    }) ?? "", /CSC_LINK/u);
  });
});
