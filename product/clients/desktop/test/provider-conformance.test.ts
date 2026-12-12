import assert from "node:assert/strict";
import { describe, test } from "node:test";
import {
  decodeCompatibleResponsesConfiguration,
  ProviderConformanceError,
  runCompatibleResponsesConformance,
} from "../main/provider-conformance.js";

const configuration = decodeCompatibleResponsesConfiguration(JSON.stringify({
  schemaVersion: 1,
  provider: "openai-compatible",
  model: "gpt-5.6-sol",
  baseUrl: "https://provider.example/gateway/v1",
  wireApi: "responses",
}));

describe("OpenAI-compatible Responses conformance", () => {
  for (const partial of [false, true]) test(`times out and releases a stalled response body (partial=${partial})`, async () => {
    let cancelled = false;
    let signal: AbortSignal | null | undefined;
    await assert.rejects(runCompatibleResponsesConformance(configuration, "fixture-secret", {
      timeoutMilliseconds: 15,
      fetch: async (_input, options) => {
        signal = options?.signal;
        return new Response(new ReadableStream({
          start(controller) { if (partial) controller.enqueue(new TextEncoder().encode('{"id":')); },
          cancel() { cancelled = true; },
        }));
      },
    }), (error: unknown) => error instanceof ProviderConformanceError && error.code === "REQUEST_TIMEOUT");
    assert.equal(signal?.aborted, true);
    assert.equal(cancelled, true);
  });

  test("accepts one complete non-stream function call and records content-free usage", async () => {
    let requestUrl = "";
    let requestAuthorization = "";
    let requestRedirect: RequestRedirect | undefined;
    let requestBody: unknown;
    const result = await runCompatibleResponsesConformance(configuration, "fixture-secret", {
      fetch: async (input, init) => {
        requestUrl = String(input);
        requestAuthorization = new Headers(init?.headers).get("authorization") ?? "";
        requestRedirect = init?.redirect;
        requestBody = JSON.parse(String(init?.body));
        return new Response(JSON.stringify({
          id: "resp_fixture",
          status: "completed",
          output: [{
            id: "fc_fixture", status: "completed",
            type: "function_call",
            call_id: "call_fixture",
            name: "longo_conformance_probe",
            arguments: "{\"ok\":true}",
          }],
          usage: {
            input_tokens: 100,
            input_tokens_details: { cached_tokens: 64 },
            output_tokens: 8,
            total_tokens: 108,
          },
        }), { status: 200, headers: { "content-type": "application/json" } });
      },
      monotonicNow: sequenceClock(100, 112.6),
      promptCacheKey: "session-fixture",
      timeoutMilliseconds: 1_000,
    });

    assert.equal(requestUrl, "https://provider.example/gateway/v1/responses");
    assert.equal(requestAuthorization, "Bearer fixture-secret");
    assert.equal(requestRedirect, "error");
    assert.deepEqual(requestBody, {
      model: "gpt-5.6-sol",
      input: "Call the probe tool exactly once with ok set to true.",
      tools: [{
        type: "function",
        name: "longo_conformance_probe",
        description: "Confirms the Responses function-call transport contract.",
        parameters: {
          type: "object",
          properties: { ok: { type: "boolean" } },
          required: ["ok"],
          additionalProperties: false,
        },
        strict: true,
      }],
      tool_choice: { type: "function", name: "longo_conformance_probe" },
      store: false,
      stream: false,
      prompt_cache_key: "session-fixture",
    });
    assert.equal(result.passed, true);
    assert.equal(result.stream, false);
    assert.equal(result.promptCacheKeySupplied, true);
    assert.equal(result.latencyMilliseconds, 13);
    assert.deepEqual(result.usage, {
      inputTokens: 100,
      cachedInputTokens: 64,
      outputTokens: 8,
      totalTokens: 108,
    });
    assert.doesNotMatch(JSON.stringify(result), /fixture-secret/u);
  });

  test("rejects incomplete and duplicate function calls", async () => {
    const call = { type: "function_call", id: "fc_1", call_id: "call_1", name: "longo_conformance_probe",
      status: "completed", arguments: JSON.stringify({ ok: true }) };
    for (const output of [[{ ...call, status: "incomplete" }], [call, { ...call, id: "fc_2", call_id: "call_2" }]]) {
      const result = await runCompatibleResponsesConformance(configuration, "fixture", {
        fetch: async () => new Response(JSON.stringify({ id: "resp", status: "completed", output,
          usage: { input_tokens: 1, output_tokens: 1, total_tokens: 2 } })),
      });
      assert.equal(result.passed, false);
    }
  });

  test("reports a missing function-call id instead of accepting a partial stream-shaped object", async () => {
    const result = await runCompatibleResponsesConformance(configuration, "fixture-secret", {
      fetch: async () => new Response(JSON.stringify({
        id: "resp_fixture",
        status: "completed",
        output: [{
          type: "function_call",
          call_id: "call_fixture",
          name: "longo_conformance_probe",
          arguments: "{\"ok\":true}",
        }],
        usage: {
          input_tokens: 1,
          input_tokens_details: { cached_tokens: 0 },
          output_tokens: 1,
          total_tokens: 2,
        },
      }), { status: 200 }),
    });

    assert.equal(result.passed, false);
    assert.equal(result.checks.functionCallItemIdPresent, false);
    assert.equal(result.checks.callIdPresent, true);
  });

  test("rejects non-Responses configuration before any provider request", () => {
    assert.throws(() => decodeCompatibleResponsesConfiguration(JSON.stringify({
      schemaVersion: 1,
      provider: "openai-compatible",
      model: "gpt-5.6-sol",
      baseUrl: "https://provider.example/v1",
      wireApi: "chat-completions",
    })), (cause) => cause instanceof ProviderConformanceError
      && cause.phase === "configuration"
      && cause.code === "UNSUPPORTED_CONFIGURATION");
  });

  test("keeps transport failure diagnostics content-free", async () => {
    const canary = "Bearer sk-conformance-canary private request body";
    for (const thrown of [new Error(canary), canary]) {
      let requests = 0;
      await assert.rejects(runCompatibleResponsesConformance(configuration, "fixture-secret", {
        fetch: async () => {
          requests += 1;
          throw thrown;
        },
      }), (error: unknown) => {
        assert.ok(error instanceof ProviderConformanceError);
        assert.equal(error.phase, "request");
        assert.equal(error.code, "REQUEST_FAILED");
        assert.doesNotMatch(error.message, /conformance-canary|private request body/u);
        return true;
      });
      assert.equal(requests, 1);
    }
  });

  test("bounds non-success responses without retaining their body", async () => {
    await assert.rejects(
      runCompatibleResponsesConformance(configuration, "fixture-secret", {
        fetch: async () => new Response("sensitive upstream diagnostic", { status: 401 }),
      }),
      (cause) => cause instanceof ProviderConformanceError
        && cause.phase === "response"
        && cause.code === "HTTP_401"
        && !cause.message.includes("sensitive upstream diagnostic"),
    );
  });
});

function sequenceClock(...values: number[]): () => number {
  let index = 0;
  return () => values[Math.min(index++, values.length - 1)]!;
}
