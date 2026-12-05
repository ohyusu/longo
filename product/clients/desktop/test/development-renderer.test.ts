import assert from "node:assert/strict";
import { describe, test } from "node:test";
import { resolveDevelopmentRenderer } from "../main/development-renderer.js";

describe("Desktop development Renderer", () => {
  test("accepts one exact loopback Vite fixture only in an unpackaged app", () => {
    assert.deepEqual(resolveDevelopmentRenderer(
      "http://127.0.0.1:4173/?fixture=changes-ready",
      false,
    ), {
      url: "http://127.0.0.1:4173/?fixture=changes-ready",
      origin: "http://127.0.0.1:4173",
    });
    assert.equal(resolveDevelopmentRenderer(
      "http://127.0.0.1:4173/?fixture=changes-ready",
      true,
    ), undefined);
  });

  test("rejects remote, ambiguous, credentialed, fragmented, and extra-query URLs", () => {
    for (const value of [
      "https://127.0.0.1:4173/?fixture=changes-ready",
      "http://localhost:4173/?fixture=changes-ready",
      "http://127.0.0.1/?fixture=changes-ready",
      "http://user@127.0.0.1:4173/?fixture=changes-ready",
      "http://127.0.0.1:4173/nested?fixture=changes-ready",
      "http://127.0.0.1:4173/?fixture=changes-ready&token=secret",
      "http://127.0.0.1:4173/?fixture=changes-ready#runtime=secret",
      "http://127.0.0.1:4173/?fixture=../../escape",
    ]) {
      assert.throws(() => resolveDevelopmentRenderer(value, false));
    }
  });
});
