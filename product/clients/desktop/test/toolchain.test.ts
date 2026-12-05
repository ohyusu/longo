import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  REQUIRED_BUN_VERSION,
  verifyBunVersion,
} from "../scripts/verify-bun.js";

describe("Desktop toolchain preflight", () => {
  test("accepts only the repository-pinned Bun before expensive work", () => {
    assert.doesNotThrow(() => verifyBunVersion(REQUIRED_BUN_VERSION));
    assert.throws(
      () => verifyBunVersion("1.3.11"),
      /requires Bun 1\.3\.14; received 1\.3\.11/u,
    );
  });
});
