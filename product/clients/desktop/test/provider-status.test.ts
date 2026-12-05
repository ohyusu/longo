import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  decodeProviderStatusResult,
  providerStatusFailureReason,
} from "../main/provider-status.js";

describe("Desktop first-run Provider status boundary", () => {
  test("accepts one exact Java-authoritative result", () => {
    const result = decodeProviderStatusResult(JSON.stringify({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      status: "READY",
      checkedAt: "2026-08-26T04:05:06Z",
    }));

    assert.deepEqual(result, {
      provider: "deepseek",
      model: "deepseek-v4-flash",
      status: "READY",
      checkedAt: "2026-08-26T04:05:06Z",
    });
    assert.equal(providerStatusFailureReason(result!.status), undefined);
  });

  test("accepts an OpenAI status result", () => {
    assert.deepEqual(decodeProviderStatusResult(JSON.stringify({
      provider: "openai",
      model: "gpt-5.6-terra",
      status: "READY",
      checkedAt: "2026-08-26T04:05:06Z",
    })), {
      provider: "openai",
      model: "gpt-5.6-terra",
      status: "READY",
      checkedAt: "2026-08-26T04:05:06Z",
    });
  });

  test("accepts an OpenAI-compatible status result", () => {
    assert.equal(decodeProviderStatusResult(JSON.stringify({
      provider: "openai-compatible",
      model: "gpt-5.6-sol",
      status: "READY",
      checkedAt: "2026-08-26T04:05:06Z",
    }))?.provider, "openai-compatible");
  });

  test("accepts a Zhipu status result", () => {
    assert.deepEqual(decodeProviderStatusResult(JSON.stringify({
      provider: "zhipu",
      model: "glm-5.2",
      status: "READY",
      checkedAt: "2026-08-26T04:05:06Z",
    })), {
      provider: "zhipu",
      model: "glm-5.2",
      status: "READY",
      checkedAt: "2026-08-26T04:05:06Z",
    });
  });

  test("rejects malformed, extended, invalid-model, and non-time facts", () => {
    for (const value of [
      "not json",
      JSON.stringify({ provider: "deepseek", model: "invalid model", status: "READY", checkedAt: "2026-08-26T04:05:06Z" }),
      JSON.stringify({ provider: "deepseek", model: "deepseek-v4-pro", status: "UNKNOWN", checkedAt: "2026-08-26T04:05:06Z" }),
      JSON.stringify({ provider: "deepseek", model: "deepseek-v4-pro", status: "READY", checkedAt: "not-time" }),
      JSON.stringify({ provider: "deepseek", model: "deepseek-v4-pro", status: "READY", checkedAt: "0" }),
      JSON.stringify({ provider: "deepseek", model: "deepseek-v4-pro", status: "READY", checkedAt: "2026-08-26T04:05:06Z", credential: "secret" }),
    ]) assert.equal(decodeProviderStatusResult(value), undefined, value);
  });

  test("maps every non-ready status to bounded onboarding copy", () => {
    assert.deepEqual([
      "UNAUTHENTICATED",
      "PERMISSION_DENIED",
      "MODEL_UNAVAILABLE",
      "PROVIDER_UNAVAILABLE",
      "UNREACHABLE",
      "INVALID_RESPONSE",
    ].map((status) => providerStatusFailureReason(status as never)), [
      "desktop.providerUnauthenticated",
      "desktop.providerPermissionDenied",
      "desktop.providerModelUnavailable",
      "desktop.providerUnavailable",
      "desktop.providerUnreachable",
      "desktop.providerCheckInvalid",
    ]);
  });
});
