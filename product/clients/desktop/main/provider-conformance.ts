import { isCompatibleBaseUrl, isOpenAiModel, isRecord } from "./product-configuration.js";

const DEFAULT_REQUEST_TIMEOUT_MILLISECONDS = 60_000;
const MAX_RESPONSE_BYTES = 1_048_576;
const PROBE_TOOL_NAME = "longo_conformance_probe";

export interface CompatibleResponsesConfiguration {
  readonly schemaVersion: 1;
  readonly provider: "openai-compatible";
  readonly model: string;
  readonly baseUrl: string;
  readonly wireApi: "responses";
}

export interface CompatibleResponsesConformanceResult {
  readonly schemaVersion: 1;
  readonly provider: "openai-compatible";
  readonly model: string;
  readonly wireApi: "responses";
  readonly stream: false;
  readonly promptCacheKeySupplied: boolean;
  readonly requestTimeoutMilliseconds: number;
  readonly latencyMilliseconds: number;
  readonly httpStatus: number;
  readonly passed: boolean;
  readonly checks: {
    readonly completed: boolean;
    readonly responseIdPresent: boolean;
    readonly functionCallItemIdPresent: boolean;
    readonly callIdPresent: boolean;
    readonly toolNameMatches: boolean;
    readonly argumentsValid: boolean;
    readonly usagePresent: boolean;
  };
  readonly usage: {
    readonly inputTokens: number;
    readonly cachedInputTokens: number;
    readonly outputTokens: number;
    readonly totalTokens: number;
  } | null;
}

export class ProviderConformanceError extends Error {
  constructor(
    readonly phase: "configuration" | "request" | "response",
    readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = "ProviderConformanceError";
  }
}

export function decodeCompatibleResponsesConfiguration(
  text: string,
): CompatibleResponsesConfiguration {
  let decoded: unknown;
  try {
    decoded = JSON.parse(text);
  } catch {
    throw new ProviderConformanceError("configuration", "INVALID_JSON", "Product configuration is not valid JSON");
  }
  if (!isRecord(decoded)
    || Object.keys(decoded).sort().join(",") !== "baseUrl,model,provider,schemaVersion,wireApi"
    || decoded.schemaVersion !== 1
    || decoded.provider !== "openai-compatible"
    || !isOpenAiModel(decoded.model)
    || typeof decoded.baseUrl !== "string"
    || !isCompatibleBaseUrl(decoded.baseUrl)
    || decoded.wireApi !== "responses") {
    throw new ProviderConformanceError(
      "configuration",
      "UNSUPPORTED_CONFIGURATION",
      "Conformance requires one exact OpenAI-compatible Responses configuration",
    );
  }
  return Object.freeze({
    schemaVersion: 1,
    provider: "openai-compatible",
    model: decoded.model,
    baseUrl: decoded.baseUrl,
    wireApi: "responses",
  });
}

export async function runCompatibleResponsesConformance(
  configuration: CompatibleResponsesConfiguration,
  apiKey: string,
  options: {
    readonly fetch?: typeof fetch;
    readonly monotonicNow?: () => number;
    readonly promptCacheKey?: string;
    readonly timeoutMilliseconds?: number;
  } = {},
): Promise<CompatibleResponsesConformanceResult> {
  const credential = apiKey.trim();
  if (credential.length === 0 || credential.length > 16_384 || /[\r\n\0]/u.test(credential)) {
    throw new ProviderConformanceError("request", "INVALID_CREDENTIAL", "Provider credential is invalid");
  }
  const timeoutMilliseconds = options.timeoutMilliseconds ?? DEFAULT_REQUEST_TIMEOUT_MILLISECONDS;
  if (!Number.isSafeInteger(timeoutMilliseconds) || timeoutMilliseconds < 1) {
    throw new ProviderConformanceError("request", "INVALID_TIMEOUT", "Request timeout must be a positive safe integer");
  }
  const fetchRequest = options.fetch ?? fetch;
  const monotonicNow = options.monotonicNow ?? performance.now.bind(performance);
  const promptCacheKey = options.promptCacheKey;
  if (promptCacheKey !== undefined
    && (promptCacheKey.length === 0 || promptCacheKey.length > 64 || !/^[A-Za-z0-9._:-]+$/u.test(promptCacheKey))) {
    throw new ProviderConformanceError("request", "INVALID_CACHE_KEY", "Prompt cache key is invalid");
  }
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), timeoutMilliseconds);
  const startedAt = monotonicNow();
  let response: Response;
  try {
    response = await fetchRequest(responsesEndpoint(configuration.baseUrl), {
      method: "POST",
      redirect: "error",
      headers: {
        accept: "application/json",
        authorization: `Bearer ${credential}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({
        model: configuration.model,
        input: "Call the probe tool exactly once with ok set to true.",
        tools: [{
          type: "function",
          name: PROBE_TOOL_NAME,
          description: "Confirms the Responses function-call transport contract.",
          parameters: {
            type: "object",
            properties: { ok: { type: "boolean" } },
            required: ["ok"],
            additionalProperties: false,
          },
          strict: true,
        }],
        tool_choice: { type: "function", name: PROBE_TOOL_NAME },
        store: false,
        stream: false,
        ...(promptCacheKey === undefined ? {} : { prompt_cache_key: promptCacheKey }),
      }),
      signal: controller.signal,
    });
    if (!response.ok) {
      void response.body?.cancel().catch(() => undefined);
      throw new ProviderConformanceError(
        "response",
        `HTTP_${response.status}`,
        `Provider returned HTTP ${response.status}`,
      );
    }

    const decoded = await readBoundedJson(response, controller.signal);
    controller.signal.throwIfAborted();
    const checks = inspectResponse(decoded);
    const usage = decodeUsage(decoded);
    const completeChecks = { ...checks, usagePresent: usage !== null };
    const latencyMilliseconds = Math.max(0, Math.round(monotonicNow() - startedAt));
    return Object.freeze({
      schemaVersion: 1,
      provider: "openai-compatible",
      model: configuration.model,
      wireApi: "responses",
      stream: false,
      promptCacheKeySupplied: promptCacheKey !== undefined,
      requestTimeoutMilliseconds: timeoutMilliseconds,
      latencyMilliseconds,
      httpStatus: response.status,
      passed: Object.values(completeChecks).every(Boolean),
      checks: Object.freeze(completeChecks),
      usage,
    });
  } catch (cause) {
    const timedOut = controller.signal.aborted;
    if (!timedOut && cause instanceof ProviderConformanceError) throw cause;
    throw new ProviderConformanceError(
      "request",
      timedOut ? "REQUEST_TIMEOUT" : "REQUEST_FAILED",
      timedOut
        ? `Provider request did not complete within ${timeoutMilliseconds}ms`
        : "Provider request failed",
    );
  } finally {
    clearTimeout(timeout);
  }
}

function responsesEndpoint(baseUrl: string): string {
  return new URL("responses", `${baseUrl.replace(/\/+$/u, "")}/`).toString();
}

async function readBoundedJson(response: Response, signal: AbortSignal): Promise<unknown> {
  const declaredLength = response.headers.get("content-length");
  if (declaredLength !== null && /^\d+$/u.test(declaredLength)
    && Number(declaredLength) > MAX_RESPONSE_BYTES) {
    void response.body?.cancel().catch(() => undefined);
    throw new ProviderConformanceError("response", "RESPONSE_TOO_LARGE", "Provider response exceeds the bounded envelope");
  }
  if (response.body === null) {
    throw new ProviderConformanceError("response", "EMPTY_RESPONSE", "Provider returned an empty response");
  }
  const reader = response.body.getReader();
  const abort = () => { void reader.cancel(signal.reason).catch(() => undefined); };
  signal.addEventListener("abort", abort, { once: true });
  try {
    signal.throwIfAborted();
    const chunks: Uint8Array[] = [];
    let total = 0;
    while (true) {
      const next = await reader.read();
      signal.throwIfAborted();
      if (next.done) break;
      total += next.value.byteLength;
      if (total > MAX_RESPONSE_BYTES) {
        void reader.cancel().catch(() => undefined);
        throw new ProviderConformanceError("response", "RESPONSE_TOO_LARGE", "Provider response exceeds the bounded envelope");
      }
      chunks.push(next.value);
    }
    const bytes = new Uint8Array(total);
    let offset = 0;
    for (const chunk of chunks) {
      bytes.set(chunk, offset);
      offset += chunk.byteLength;
    }
    try {
      return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
    } catch {
      throw new ProviderConformanceError("response", "INVALID_JSON", "Provider response is not valid UTF-8 JSON");
    }
  } finally {
    signal.removeEventListener("abort", abort);
    reader.releaseLock();
  }
}

function inspectResponse(value: unknown): Omit<CompatibleResponsesConformanceResult["checks"], "usagePresent"> {
  const output = isRecord(value) && Array.isArray(value.output) ? value.output : [];
  const calls = output.filter((candidate): candidate is Readonly<Record<string, unknown>> => (
    isRecord(candidate) && candidate.type === "function_call"
  ));
  const call = calls.length === 1 ? calls[0] : undefined;
  let argumentsValid = false;
  if (call !== undefined && typeof call.arguments === "string") {
    try {
      const parsed: unknown = JSON.parse(call.arguments);
      argumentsValid = isRecord(parsed)
        && Object.keys(parsed).length === 1
        && parsed.ok === true;
    } catch {
      argumentsValid = false;
    }
  }
  return Object.freeze({
    completed: isRecord(value) && value.status === "completed" && call?.status === "completed",
    responseIdPresent: isRecord(value) && isBoundedIdentifier(value.id),
    functionCallItemIdPresent: call !== undefined && isBoundedIdentifier(call.id),
    callIdPresent: call !== undefined && isBoundedIdentifier(call.call_id),
    toolNameMatches: call?.name === PROBE_TOOL_NAME,
    argumentsValid,
  });
}

function decodeUsage(value: unknown): CompatibleResponsesConformanceResult["usage"] {
  if (!isRecord(value) || !isRecord(value.usage)) return null;
  const usage = value.usage;
  const details = isRecord(usage.input_tokens_details) ? usage.input_tokens_details : undefined;
  if (!isTokenCount(usage.input_tokens)
    || !isTokenCount(usage.output_tokens)
    || !isTokenCount(usage.total_tokens)
    || !isTokenCount(details?.cached_tokens)) return null;
  return Object.freeze({
    inputTokens: usage.input_tokens,
    cachedInputTokens: details.cached_tokens,
    outputTokens: usage.output_tokens,
    totalTokens: usage.total_tokens,
  });
}

function isBoundedIdentifier(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 512 && !/[\r\n\0]/u.test(value);
}

function isTokenCount(value: unknown): value is number {
  return Number.isSafeInteger(value) && typeof value === "number" && value >= 0;
}
