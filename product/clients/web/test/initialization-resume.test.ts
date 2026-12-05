import { beforeEach, describe, expect, test } from "vitest";
import {
  readRetainedInitialization,
  retainInitialization,
} from "@/app/bootstrap/initialization-resume";
import type { InitializeResult } from "@ohyusu/longo-app-client/client";

const epoch = "E".repeat(22);

describe("same-process Renderer initialization retention", () => {
  beforeEach(() => window.sessionStorage.clear());

  test("returns negotiation only for the exact authoritative epoch", () => {
    const result = { protocolVersion: "2" } as InitializeResult;
    retainInitialization(epoch, result);
    expect(readRetainedInitialization(epoch)).toEqual(result);
    expect(readRetainedInitialization("N".repeat(22))).toBeUndefined();
  });

  test("fails closed for malformed, extra-field, and invalid-epoch state", () => {
    window.sessionStorage.setItem(
      "compileflow.app-client.initialization.v1",
      JSON.stringify({ epoch, result: {}, authority: "browser" }),
    );
    expect(readRetainedInitialization(epoch)).toBeUndefined();
    retainInitialization("bad", {} as InitializeResult);
    expect(readRetainedInitialization("bad")).toBeUndefined();
  });
});
