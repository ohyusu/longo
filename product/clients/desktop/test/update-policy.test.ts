import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { allowPrereleaseUpdates } from "../main/update-policy.js";

describe("Desktop update channel policy", () => {
  test("keeps prerelease builds on the prerelease channel", () => {
    assert.equal(allowPrereleaseUpdates("0.1.0-alpha.1"), true);
    assert.equal(allowPrereleaseUpdates("2.0.0-rc.3+build.7"), true);
  });

  test("keeps stable builds off prerelease channels", () => {
    assert.equal(allowPrereleaseUpdates("1.0.0"), false);
    assert.equal(allowPrereleaseUpdates("1.0.0+build.7"), false);
  });

  test("fails closed for malformed package versions", () => {
    assert.equal(allowPrereleaseUpdates("v1.0.0"), false);
    assert.equal(allowPrereleaseUpdates("1.0"), false);
    assert.equal(allowPrereleaseUpdates("1.0.0-alpha..1"), false);
  });
});
