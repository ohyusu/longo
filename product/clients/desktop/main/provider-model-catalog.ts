import type {
  ProductModelCatalogSource,
  ProductModelCatalogView,
  ProductModelCatalogWarning,
  ProductProvider,
} from "@ohyusu/longo-app-client/platform";
import {
  DEEPSEEK_PRODUCT_MODELS,
  OPENAI_PRODUCT_MODELS,
  ZHIPU_PRODUCT_MODELS,
} from "@ohyusu/longo-app-client/platform";
import { createHmac, randomBytes, randomUUID } from "node:crypto";
import { mkdir, rename, rm, writeFile } from "node:fs/promises";
import { readBoundedStateFile } from "./bounded-state-file.js";
import { dirname, join } from "node:path";

const CACHE_SCHEMA_VERSION = 4;
const CACHE_TTL_MILLISECONDS = 5 * 60_000;
const REQUEST_TIMEOUT_MILLISECONDS = 10_000;
const MAX_RESPONSE_BYTES = 256 * 1_024;
const MAX_MODELS = 1_024;
const MAX_VISIBLE_MODELS_PER_PROVIDER = 8;
const cacheUpdates = new Map<string, Promise<void>>();
const inFlightCredentials = new Map<string, Promise<string | undefined>>();
const inFlightDirectories = new Map<string, Promise<readonly string[]>>();
const directoryRequestKey = randomBytes(32);
const fetchIdentities = new WeakMap<object, number>();
let nextFetchIdentity = 1;

interface CachedProviderModels {
  /** Process-keyed, one-way account identity. A cold start must revalidate. */
  readonly accountTag: string;
  readonly fetchedAt: string;
  readonly models: readonly string[];
  /** Empty for official providers; the normalized endpoint for compatible ones. */
  readonly baseUrl: string;
}

interface CatalogCache {
  readonly schemaVersion: 4;
  readonly providers: Partial<Record<ProductProvider, CachedProviderModels>>;
}

export interface DiscoverProductModelsInput {
  readonly provider: ProductProvider;
  readonly baseUrl?: string;
  readonly apiKey?: string;
  /** Electron-main-only lazy credential access, required before trusting an account-specific directory. */
  readonly resolveApiKey?: () => Promise<string | undefined>;
  readonly forceRefresh: boolean;
  readonly cacheFile: string;
  readonly fetchImplementation?: typeof fetch;
  readonly now?: () => Date;
}

/**
 * Discovers account-visible model IDs without ever persisting the credential.
 * The provider directory determines availability; the product filter keeps
 * non-agent endpoints such as embeddings, images, audio and fine-tunes out of
 * the task model selector.
 */
export async function discoverProductModels(
  input: DiscoverProductModelsInput,
): Promise<ProductModelCatalogView> {
  const now = input.now?.() ?? new Date();
  // A compatible provider's model directory is endpoint-specific. Reusing a
  // cache entry from another gateway is a correctness bug: the same provider
  // label can expose entirely different models and permissions.
  const cacheBaseUrl = input.provider === "openai-compatible"
    ? normalizeCompatibleBaseUrl(input.baseUrl)
    : "";
  const cached = await readCache(input.cacheFile);
  const candidateCache = cached.providers[input.provider];
  const builtin = builtinModels(input.provider);

  if (input.provider === "zhipu") {
    return catalog(input.provider, builtin, "builtin", now.toISOString(), false, "");
  }
  let apiKey = input.apiKey;
  if ((apiKey === undefined || apiKey.length === 0) && input.resolveApiKey !== undefined) {
    try {
      // Settings can issue a refresh and a model-picker hydration at the same
      // time. Coalesce the secure-store read as well as the network request so
      // one user action cannot produce multiple keychain confirmations.
      apiKey = await resolveApiKeyCoalesced(
        input.provider,
        cacheBaseUrl,
        input.cacheFile,
        input.resolveApiKey,
      );
    } catch {
      apiKey = undefined;
    }
  }
  if (apiKey === undefined || apiKey.length === 0) {
    return catalog(input.provider, builtin, "builtin", "", false, "credential-required");
  }
  const accountTag = createHmac("sha256", directoryRequestKey)
    .update(JSON.stringify([input.provider, cacheBaseUrl, apiKey]), "utf8").digest("hex");
  const providerCache = candidateCache?.baseUrl === cacheBaseUrl && candidateCache.accountTag === accountTag
    ? candidateCache : undefined;
  if (!input.forceRefresh && providerCache !== undefined && isFresh(providerCache.fetchedAt, now)) {
    return catalog(input.provider, orderModels(input.provider, providerCache.models, builtin),
      "cache", providerCache.fetchedAt, false, "");
  }

  try {
    const models = await fetchProviderModelsCoalesced(
      input.provider,
      apiKey,
      input.baseUrl,
      input.fetchImplementation ?? fetch,
    );
    const fetchedAt = now.toISOString();
    const visible = orderModels(input.provider, models, builtin);
    await updateProviderCache(
      input.cacheFile,
      input.provider,
      { fetchedAt, models: visible, accountTag, baseUrl: cacheBaseUrl },
    ).catch(() => undefined);
    return catalog(input.provider, visible, "live", fetchedAt, false, "");
  } catch {
    if (providerCache !== undefined) {
      return catalog(input.provider, orderModels(input.provider, providerCache.models, builtin),
        "cache", providerCache.fetchedAt, true, "refresh-failed");
    }
    return catalog(input.provider, builtin, "builtin", "", true, "refresh-failed");
  }
}

async function resolveApiKeyCoalesced(
  provider: ProductProvider,
  baseUrl: string,
  cacheFile: string,
  resolver: () => Promise<string | undefined>,
): Promise<string | undefined> {
  // The cache file identifies the owner-private Product state root. Keeping it
  // in the process-local key prevents isolated smoke profiles from sharing a
  // credential read while never persisting the credential or exposing it to
  // the Renderer.
  const key = [provider, baseUrl, cacheFile, fetchIdentity(resolver)].join("\u0000");
  const existing = inFlightCredentials.get(key);
  if (existing !== undefined) return existing;
  const request = resolver();
  inFlightCredentials.set(key, request);
  try {
    return await request;
  } finally {
    if (inFlightCredentials.get(key) === request) inFlightCredentials.delete(key);
  }
}

async function fetchProviderModelsCoalesced(
  provider: Exclude<ProductProvider, "zhipu">,
  apiKey: string,
  baseUrl: string | undefined,
  fetchImplementation: typeof fetch,
): Promise<readonly string[]> {
  // Coalesce only byte-for-byte equivalent requests. The credential itself is
  // represented by a process-keyed tag and never enters
  // logs, cache files, or the Renderer boundary.
  const endpoint = providerEndpoint(provider, baseUrl);
  const key = [
    provider,
    endpoint,
    createHmac("sha256", directoryRequestKey).update(apiKey, "utf8").digest("hex"),
    fetchIdentity(fetchImplementation),
  ].join("\u0000");
  const existing = inFlightDirectories.get(key);
  if (existing !== undefined) return existing;
  const request = fetchProviderModels(provider, apiKey, baseUrl, fetchImplementation);
  inFlightDirectories.set(key, request);
  try {
    return await request;
  } finally {
    if (inFlightDirectories.get(key) === request) inFlightDirectories.delete(key);
  }
}

export function productModelCatalogFile(userDataDirectory: string): string {
  return join(userDataDirectory, "product-state-v2", "model-catalog.json");
}

function builtinModels(provider: ProductProvider): readonly string[] {
  return provider === "openai"
    ? OPENAI_PRODUCT_MODELS
    : provider === "openai-compatible" ? []
    : provider === "zhipu" ? ZHIPU_PRODUCT_MODELS : DEEPSEEK_PRODUCT_MODELS;
}

async function fetchProviderModels(
  provider: Exclude<ProductProvider, "zhipu">,
  apiKey: string,
  baseUrl: string | undefined,
  fetchImplementation: typeof fetch,
): Promise<readonly string[]> {
  const endpoint = `${providerEndpoint(provider, baseUrl)}/models`;
  const response = await fetchImplementation(endpoint, {
    method: "GET",
    redirect: "error",
    signal: AbortSignal.timeout(REQUEST_TIMEOUT_MILLISECONDS),
    headers: {
      Accept: "application/json",
      Authorization: `Bearer ${apiKey}`,
    },
  });
  if (!response.ok) throw new Error(`Model directory returned ${response.status}`);
  const declaredLength = Number(response.headers.get("content-length") ?? "0");
  if (Number.isFinite(declaredLength) && declaredLength > MAX_RESPONSE_BYTES) {
    throw new Error("Model directory response is too large");
  }
  const text = await readBoundedResponseText(response, MAX_RESPONSE_BYTES);
  const decoded = JSON.parse(text) as unknown;
  if (!isRecord(decoded) || decoded.object !== "list" || !Array.isArray(decoded.data)
    || decoded.data.length > MAX_MODELS) {
    throw new Error("Model directory response is invalid");
  }
  const models = decoded.data.map((entry) => {
    if (!isRecord(entry) || typeof entry.id !== "string" || !isProductModelId(entry.id)) {
      throw new Error("Model directory contains an invalid ID");
    }
    return entry.id;
  });
  return models.filter((model) => isAgentModel(provider, model));
}

function providerEndpoint(
  provider: Exclude<ProductProvider, "zhipu">,
  baseUrl: string | undefined,
): string {
  return provider === "openai-compatible"
    ? normalizeCompatibleBaseUrl(baseUrl)
    : provider === "openai" ? "https://api.openai.com/v1" : "https://api.deepseek.com";
}

function fetchIdentity(fetchImplementation: object): string {
  const object = fetchImplementation as unknown as object;
  const existing = fetchIdentities.get(object);
  if (existing !== undefined) return String(existing);
  const identity = nextFetchIdentity++;
  fetchIdentities.set(object, identity);
  return String(identity);
}

async function readBoundedResponseText(response: Response, maximumBytes: number): Promise<string> {
  if (response.body === null) return "";
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      totalBytes += value.byteLength;
      if (totalBytes > maximumBytes) {
        await reader.cancel("Model directory response is too large").catch(() => undefined);
        throw new Error("Model directory response is too large");
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const bytes = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
}

function isAgentModel(provider: Exclude<ProductProvider, "zhipu">, model: string): boolean {
  if (provider === "deepseek") {
    return DEEPSEEK_PRODUCT_MODELS.some((known) => known === model)
      || /^deepseek-v\d+(?:\.\d+)?-(?:flash|pro)$/u.test(model);
  }
  if (provider === "openai-compatible") {
    return !/(?:^|[-_.:/])(?:audio|embedding|image|moderation|rerank|speech|transcription|tts|whisper)(?:$|[-_.:/])/iu.test(model);
  }
  // Stable aliases only: dated snapshots are deliberately left to custom-ID
  // entry so the default picker stays concise and upgradeable.
  return /^gpt-5(?:\.\d+)?(?:-(?:sol|terra|luna))?$/u.test(model);
}

function normalizeCompatibleBaseUrl(value: string | undefined): string {
  if (value === undefined) throw new Error("OpenAI-compatible Base URL is required");
  const parsed = new URL(value);
  if (parsed.protocol !== "https:" || parsed.username.length > 0 || parsed.password.length > 0
    || parsed.search.length > 0 || parsed.hash.length > 0) {
    throw new Error("OpenAI-compatible Base URL must be a credential-free HTTPS URL");
  }
  return parsed.toString().replace(/\/$/u, "");
}

function orderModels(
  provider: ProductProvider,
  discovered: readonly string[],
  builtin: readonly string[],
): readonly string[] {
  const unique = new Set(discovered.filter(isProductModelId));
  const priority = new Map(builtin.map((model, index) => [model, index]));
  return [...unique].sort((left, right) => {
    const leftPriority = priority.get(left) ?? Number.MAX_SAFE_INTEGER;
    const rightPriority = priority.get(right) ?? Number.MAX_SAFE_INTEGER;
    return leftPriority - rightPriority || right.localeCompare(left, "en");
  }).filter((model) => provider === "zhipu" || isAgentModel(provider, model))
    .slice(0, MAX_VISIBLE_MODELS_PER_PROVIDER);
}

function isProductModelId(value: string): boolean {
  return value.length > 0 && value.length <= 256
    && /^[A-Za-z0-9][A-Za-z0-9._:/-]*$/u.test(value);
}

function catalog(
  provider: ProductProvider,
  models: readonly string[],
  source: ProductModelCatalogSource,
  fetchedAt: string,
  stale: boolean,
  warning: ProductModelCatalogWarning,
): ProductModelCatalogView {
  return Object.freeze({ provider, models: Object.freeze([...models]), source, fetchedAt, stale, warning });
}

async function readCache(cacheFile: string): Promise<CatalogCache> {
  try {
    const decoded = JSON.parse((await readBoundedStateFile(cacheFile, MAX_RESPONSE_BYTES)).toString("utf8")) as unknown;
    if (!isRecord(decoded) || decoded.schemaVersion !== CACHE_SCHEMA_VERSION || !isRecord(decoded.providers)) {
      return emptyCache();
    }
    const providers: Partial<Record<ProductProvider, CachedProviderModels>> = {};
    for (const provider of ["deepseek", "openai", "openai-compatible", "zhipu"] as const) {
      const candidate = decoded.providers[provider];
      if (!isRecord(candidate) || typeof candidate.accountTag !== "string" || !/^[a-f0-9]{64}$/u.test(candidate.accountTag)
        || typeof candidate.fetchedAt !== "string" || typeof candidate.baseUrl !== "string"
        || !Array.isArray(candidate.models)
        || candidate.models.length > MAX_MODELS || candidate.models.some((model) => typeof model !== "string"
          || !isProductModelId(model))) continue;
      const baseUrl = provider === "openai-compatible"
        ? (() => {
            try {
              return normalizeCompatibleBaseUrl(candidate.baseUrl);
            } catch {
              return undefined;
            }
          })()
        : candidate.baseUrl === "" ? "" : undefined;
      if (baseUrl === undefined) continue;
      providers[provider] = {
        accountTag: candidate.accountTag,
        fetchedAt: candidate.fetchedAt,
        models: candidate.models as string[],
        baseUrl,
      };
    }
    return { schemaVersion: CACHE_SCHEMA_VERSION, providers };
  } catch {
    return emptyCache();
  }
}

async function writeCache(cacheFile: string, cache: CatalogCache): Promise<void> {
  await mkdir(dirname(cacheFile), { recursive: true, mode: 0o700 });
  const staged = `${cacheFile}.${process.pid}.${randomUUID()}.tmp`;
  try {
    await writeFile(staged, `${JSON.stringify(cache)}\n`, { encoding: "utf8", mode: 0o600, flag: "wx" });
    await rename(staged, cacheFile);
  } finally {
    await rm(staged, { force: true }).catch(() => undefined);
  }
}

async function updateProviderCache(
  cacheFile: string,
  provider: ProductProvider,
  providerCache: CachedProviderModels,
): Promise<void> {
  const update = (cacheUpdates.get(cacheFile) ?? Promise.resolve())
    .catch(() => undefined)
    .then(async () => {
      const latest = await readCache(cacheFile);
      await writeCache(cacheFile, {
        schemaVersion: CACHE_SCHEMA_VERSION,
        providers: { ...latest.providers, [provider]: providerCache },
      });
    });
  cacheUpdates.set(cacheFile, update);
  try {
    await update;
  } finally {
    if (cacheUpdates.get(cacheFile) === update) cacheUpdates.delete(cacheFile);
  }
}

function emptyCache(): CatalogCache {
  return { schemaVersion: CACHE_SCHEMA_VERSION, providers: {} };
}

function isFresh(fetchedAt: string, now: Date): boolean {
  const timestamp = Date.parse(fetchedAt);
  const age = now.getTime() - timestamp;
  return Number.isFinite(timestamp) && age >= 0 && age < CACHE_TTL_MILLISECONDS;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
