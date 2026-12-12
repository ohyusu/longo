import assert from "node:assert/strict";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, test } from "node:test";
import { discoverProductModels } from "../main/provider-model-catalog.js";

const temporaryDirectories: string[] = [];

afterEach(async () => {
  await Promise.all(temporaryDirectories.splice(0).map((directory) => rm(directory, { recursive: true, force: true })));
});

describe("Desktop provider model catalog", () => {
  test("shows only filtered account-visible models and persists no credential", async () => {
    const cacheFile = await temporaryCache();
    const requested: Array<{ url: string; authorization: string | null }> = [];
    const result = await discoverProductModels({
      provider: "openai",
      apiKey: "secret-never-persist",
      forceRefresh: true,
      cacheFile,
      now: () => new Date("2026-08-28T00:00:00Z"),
      fetchImplementation: (async (url, init) => {
        requested.push({
          url: String(url),
          authorization: new Headers(init?.headers).get("authorization"),
        });
        return new Response(JSON.stringify({
          object: "list",
          data: [
            { id: "gpt-5.7-terra", object: "model", owned_by: "openai" },
            { id: "gpt-5.6-sol-2026-07-01", object: "model", owned_by: "openai" },
            { id: "text-embedding-3-large", object: "model", owned_by: "openai" },
          ],
        }), { status: 200, headers: { "content-type": "application/json" } });
      }) as typeof fetch,
    });

    assert.equal(result.source, "live");
    assert.deepEqual(result.models, ["gpt-5.7-terra"]);
    assert.deepEqual(requested, [{
      url: "https://api.openai.com/v1/models",
      authorization: "Bearer secret-never-persist",
    }]);
    assert.doesNotMatch(await readFile(cacheFile, "utf8"), /secret-never-persist/u);
  });

  test("discovers models from a configured OpenAI-compatible endpoint", async () => {
    const cacheFile = await temporaryCache();
    let requested = "";
    const result = await discoverProductModels({
      provider: "openai-compatible",
      baseUrl: "https://gateway.example/v1/",
      apiKey: "compatible-secret",
      forceRefresh: true,
      cacheFile,
      fetchImplementation: (async (url, init) => {
        requested = String(url);
        assert.equal(new Headers(init?.headers).get("authorization"), "Bearer compatible-secret");
        return new Response(JSON.stringify({
          object: "list",
          data: [
            { id: "vendor-reasoner" },
            { id: "vendor-chat" },
            { id: "text-embedding-3-large" },
          ],
        }), {
          status: 200,
          headers: { "content-type": "application/json" },
        });
      }) as typeof fetch,
    });

    assert.equal(requested, "https://gateway.example/v1/models");
    assert.deepEqual(result.models, ["vendor-reasoner", "vendor-chat"]);
    assert.doesNotMatch(await readFile(cacheFile, "utf8"), /compatible-secret/u);
  });

  test("does not invent public OpenAI models for an unqueried compatible endpoint", async () => {
    const result = await discoverProductModels({
      provider: "openai-compatible",
      baseUrl: "https://gateway.example/v1",
      forceRefresh: false,
      cacheFile: await temporaryCache(),
    });

    assert.deepEqual(result.models, []);
    assert.equal(result.source, "builtin");
    assert.equal(result.warning, "credential-required");
  });

  test("does not reuse a compatible-provider cache entry across endpoints", async () => {
    const cacheFile = await temporaryCache();
    const first = await discoverProductModels({
      provider: "openai-compatible",
      baseUrl: "https://gateway.example/v1/",
      apiKey: "gateway-a-key",
      forceRefresh: true,
      cacheFile,
      fetchImplementation: (async () => new Response(JSON.stringify({
        object: "list",
        data: [{ id: "gateway-a-model" }],
      }), { status: 200 })) as typeof fetch,
    });

    assert.deepEqual(first.models, ["gateway-a-model"]);
    const second = await discoverProductModels({
      provider: "openai-compatible",
      baseUrl: "https://gateway-b.example/v1",
      forceRefresh: false,
      cacheFile,
      now: () => new Date("2026-08-28T00:01:00Z"),
      fetchImplementation: (async () => {
        throw new Error("the other endpoint must not be queried without a credential");
      }) as typeof fetch,
    });

    assert.deepEqual(second.models, []);
    assert.equal(second.source, "builtin");
    assert.equal(second.warning, "credential-required");
  });

  test("serves a fresh cache immediately for the same account", async () => {
    const cacheFile = await temporaryCache();
    await seed(cacheFile);

    const result = await discoverProductModels({
      provider: "openai", apiKey: "seed-key",
      forceRefresh: false,
      cacheFile,
      now: () => new Date("2026-08-28T00:04:00Z"),
      fetchImplementation: (async () => {
        throw new Error("network must not run");
      }) as typeof fetch,
    });

    assert.equal(result.source, "cache");
    assert.equal(result.stale, false);
    assert.equal(result.warning, "");
    assert.ok(result.models.includes("gpt-5.7-terra"));
  });

  test("hides another account’s cached models without confirmation", async () => {
    const cacheFile = await temporaryCache();
    await seed(cacheFile);
    let credentialReads = 0;

    const result = await discoverProductModels({
      provider: "openai",
      resolveApiKey: async () => {
        credentialReads++;
        throw new Error("secure storage must remain locked");
      },
      forceRefresh: false,
      cacheFile,
      now: () => new Date("2026-08-28T00:04:00Z"),
      fetchImplementation: (async () => {
        throw new Error("network must not run");
      }) as typeof fetch,
    });

    assert.equal(credentialReads, 1);
    assert.equal(result.source, "builtin");
    assert.equal(result.warning, "credential-required");
    assert.ok(!result.models.includes("gpt-5.7-terra"));
  });

  test("switching accounts at the same endpoint bypasses the fresh directory", async () => {
    const cacheFile = await temporaryCache();
    await seed(cacheFile);
    const result = await discoverProductModels({
      provider: "openai", cacheFile, forceRefresh: false,
      resolveApiKey: async () => "new-account",
      now: () => new Date("2026-08-28T00:04:00Z"),
      fetchImplementation: (async () => new Response(JSON.stringify({ object: "list", data: [{ id: "gpt-5.6" }] }))) as typeof fetch,
    });
    assert.equal(result.source, "live");
    assert.deepEqual(result.models, ["gpt-5.6"]);
  });

  test("resolves a stored credential when an explicit refresh needs the provider", async () => {
    const cacheFile = await temporaryCache();
    await seed(cacheFile);
    let credentialReads = 0;
    let networkReads = 0;

    const result = await discoverProductModels({
      provider: "openai",
      resolveApiKey: async () => {
        credentialReads++;
        return "lazy-key";
      },
      forceRefresh: true,
      cacheFile,
      now: () => new Date("2026-08-28T00:04:00Z"),
      fetchImplementation: (async (_url, init) => {
        networkReads++;
        assert.equal(new Headers(init?.headers).get("authorization"), "Bearer lazy-key");
        return new Response(JSON.stringify({
          object: "list",
          data: [{ id: "gpt-5.7-terra", object: "model", owned_by: "openai" }],
        }), { status: 200 });
      }) as typeof fetch,
    });

    assert.equal(credentialReads, 1);
    assert.equal(networkReads, 1);
    assert.equal(result.source, "live");
  });

  test("coalesces concurrent secure credential reads before fetching the directory", async () => {
    const cacheFile = await temporaryCache();
    let credentialReads = 0;
    let releaseCredential!: () => void;
    const credentialRead = new Promise<void>((resolve) => {
      releaseCredential = resolve;
    });
    let credentialReadStarted!: () => void;
    const credentialStarted = new Promise<void>((resolve) => {
      credentialReadStarted = resolve;
    });
    let networkReads = 0;
    let releaseNetwork!: () => void;
    const networkResponse = new Promise<void>((resolve) => {
      releaseNetwork = resolve;
    });
    let networkStarted!: () => void;
    const networkRequestStarted = new Promise<void>((resolve) => {
      networkStarted = resolve;
    });
    const resolveApiKey = async () => {
      credentialReads++;
      credentialReadStarted();
      await credentialRead;
      return "lazy-key";
    };
    const fetchImplementation = (async (_url, init) => {
      networkReads++;
      networkStarted();
      await networkResponse;
      assert.equal(new Headers(init?.headers).get("authorization"), "Bearer lazy-key");
      return new Response(JSON.stringify({
        object: "list",
        data: [{ id: "gpt-5.7-terra" }],
      }), { status: 200 });
    }) as typeof fetch;

    const first = discoverProductModels({
      provider: "openai",
      resolveApiKey,
      forceRefresh: true,
      cacheFile,
      fetchImplementation,
    });
    await credentialStarted;
    const second = discoverProductModels({
      provider: "openai",
      resolveApiKey,
      forceRefresh: true,
      cacheFile,
      fetchImplementation,
    });

    assert.equal(credentialReads, 1);
    releaseCredential();
    await networkRequestStarted;
    assert.equal(networkReads, 1);
    releaseNetwork();
    const results = await Promise.all([first, second]);
    assert.deepEqual(results.map((result) => result.source), ["live", "live"]);
  });

  test("does not share secure credential reads across isolated state roots", async () => {
    const firstCacheFile = await temporaryCache();
    const secondCacheFile = await temporaryCache();
    let credentialReads = 0;
    const resolveApiKey = async () => {
      credentialReads++;
      return "isolated-key";
    };
    const fetchImplementation = (async () => new Response(JSON.stringify({
      object: "list",
      data: [{ id: "gpt-5.7-terra" }],
    }), { status: 200 })) as typeof fetch;

    await Promise.all([
      discoverProductModels({
        provider: "openai",
        resolveApiKey,
        forceRefresh: true,
        cacheFile: firstCacheFile,
        fetchImplementation,
      }),
      discoverProductModels({
        provider: "openai",
        resolveApiKey,
        forceRefresh: true,
        cacheFile: secondCacheFile,
        fetchImplementation,
      }),
    ]);

    assert.equal(credentialReads, 2);
  });

  test("keeps Settings usable when secure credential access fails during refresh", async () => {
    const cacheFile = await temporaryCache();
    await seed(cacheFile);

    const result = await discoverProductModels({
      provider: "openai",
      resolveApiKey: async () => {
        throw new Error("system credential confirmation was cancelled");
      },
      forceRefresh: true,
      cacheFile,
      now: () => new Date("2026-08-28T01:00:00Z"),
      fetchImplementation: (async () => {
        throw new Error("network must not run without a credential");
      }) as typeof fetch,
    });

    assert.equal(result.source, "builtin");
    assert.equal(result.warning, "credential-required");
    assert.ok(!result.models.includes("gpt-5.7-terra"));
  });

  test("keeps stale cached models when refresh fails", async () => {
    const cacheFile = await temporaryCache();
    await seed(cacheFile);

    const result = await discoverProductModels({
      provider: "openai",
      apiKey: "seed-key",
      forceRefresh: true,
      cacheFile,
      now: () => new Date("2026-08-28T01:00:00Z"),
      fetchImplementation: (async () => {
        throw new Error("offline");
      }) as typeof fetch,
    });

    assert.equal(result.source, "cache");
    assert.equal(result.stale, true);
    assert.equal(result.warning, "refresh-failed");
    assert.ok(result.models.includes("gpt-5.7-terra"));
  });

  test("merges concurrent provider refreshes into one cache snapshot", async () => {
    const cacheFile = await temporaryCache();
    let entered = 0;
    let release!: () => void;
    const bothEntered = new Promise<void>((resolve) => { release = resolve; });
    const fetchImplementation = (async (url: URL | RequestInfo) => {
      entered++;
      if (entered === 2) release();
      await bothEntered;
      const model = String(url).includes("deepseek") ? "deepseek-v3.2-flash" : "gpt-5.7-terra";
      return new Response(JSON.stringify({ object: "list", data: [{ id: model }] }), { status: 200 });
    }) as typeof fetch;

    await Promise.all([
      discoverProductModels({
        provider: "openai",
        apiKey: "openai-key",
        forceRefresh: true,
        cacheFile,
        fetchImplementation,
      }),
      discoverProductModels({
        provider: "deepseek",
        apiKey: "deepseek-key",
        forceRefresh: true,
        cacheFile,
        fetchImplementation,
      }),
    ]);

    const cached = JSON.parse(await readFile(cacheFile, "utf8")) as {
      readonly providers: Readonly<Record<string, unknown>>;
    };
    assert.deepEqual(Object.keys(cached.providers).sort(), ["deepseek", "openai"]);
  });

  test("coalesces identical concurrent directory requests", async () => {
    const cacheFile = await temporaryCache();
    let requestCount = 0;
    let release!: () => void;
    const requestStarted = new Promise<void>((resolve) => {
      release = resolve;
    });
    let started!: () => void;
    const entered = new Promise<void>((resolve) => {
      started = resolve;
    });
    const fetchImplementation = (async (_url, init) => {
      requestCount++;
      started();
      await requestStarted;
      assert.equal(new Headers(init?.headers).get("authorization"), "Bearer same-key");
      return new Response(JSON.stringify({
        object: "list",
        data: [{ id: "gpt-5.7-terra" }],
      }), { status: 200 });
    }) as typeof fetch;

    const first = discoverProductModels({
      provider: "openai",
      apiKey: "same-key",
      forceRefresh: true,
      cacheFile,
      fetchImplementation,
    });
    await entered;
    const second = discoverProductModels({
      provider: "openai",
      apiKey: "same-key",
      forceRefresh: true,
      cacheFile,
      fetchImplementation,
    });

    assert.equal(requestCount, 1);
    release();
    const results = await Promise.all([first, second]);
    assert.deepEqual(results.map((result) => result.source), ["live", "live"]);
    assert.deepEqual(results[0].models, ["gpt-5.7-terra"]);
    assert.deepEqual(results[1].models, ["gpt-5.7-terra"]);
  });

  test("does not coalesce concurrent directory requests across credentials", async () => {
    const cacheFile = await temporaryCache();
    let requestCount = 0;
    const credentials: string[] = [];
    const fetchImplementation = (async (_url, init) => {
      requestCount++;
      credentials.push(new Headers(init?.headers).get("authorization") ?? "");
      return new Response(JSON.stringify({
        object: "list",
        data: [{ id: "gpt-5.7-terra" }],
      }), { status: 200 });
    }) as typeof fetch;

    const results = await Promise.all([
      discoverProductModels({
        provider: "openai",
        apiKey: "first-key",
        forceRefresh: true,
        cacheFile,
        fetchImplementation,
      }),
      discoverProductModels({
        provider: "openai",
        apiKey: "second-key",
        forceRefresh: true,
        cacheFile,
        fetchImplementation,
      }),
    ]);

    assert.equal(requestCount, 2);
    assert.deepEqual(credentials.sort(), ["Bearer first-key", "Bearer second-key"]);
    assert.deepEqual(results.map((result) => result.source), ["live", "live"]);
  });

  test("cancels an oversized streaming directory response before buffering it", async () => {
    let cancelled = false;
    const oversizedBody = new ReadableStream<Uint8Array>({
      start(controller) {
        const chunk = new Uint8Array(128 * 1_024);
        controller.enqueue(chunk);
        controller.enqueue(chunk);
        controller.enqueue(chunk);
      },
      cancel() {
        cancelled = true;
      },
    });

    const result = await discoverProductModels({
      provider: "openai",
      apiKey: "fixture",
      forceRefresh: true,
      cacheFile: await temporaryCache(),
      fetchImplementation: (async () => new Response(oversizedBody, { status: 200 })) as typeof fetch,
    });

    assert.equal(cancelled, true);
    assert.equal(result.source, "builtin");
    assert.equal(result.warning, "refresh-failed");
  });

  test("retains official DeepSeek identities through live discovery and cache", async () => {
    const cacheFile = await temporaryCache();
    const expectedModels = ["deepseek-flash", "deepseek-v4-pro"];
    let requests = 0;
    const fetchImplementation = (async (url) => {
      requests++;
      assert.equal(String(url), "https://api.deepseek.com/models");
      // The current official /models schema returns these exact identities.
      return new Response(JSON.stringify({
        object: "list",
        data: expectedModels.map((id) => ({ id, object: "model", owned_by: "deepseek" })),
      }), { status: 200 });
    }) as typeof fetch;
    const live = await discoverProductModels({
      provider: "deepseek",
      apiKey: "fixture-key-never-persist",
      forceRefresh: true,
      cacheFile,
      now: () => new Date("2026-11-18T00:00:00Z"),
      fetchImplementation,
    });
    const cached = await discoverProductModels({
      provider: "deepseek", apiKey: "fixture-key-never-persist",
      forceRefresh: false,
      cacheFile,
      now: () => new Date("2026-11-18T00:01:00Z"),
      fetchImplementation,
    });

    assert.equal(requests, 1);
    assert.equal(live.source, "live");
    assert.equal(cached.source, "cache");
    assert.equal(cached.stale, false);
    assert.doesNotMatch(await readFile(cacheFile, "utf8"), /fixture-key-never-persist/u);
    assert.deepEqual(
      { live: live.models, cached: cached.models },
      { live: expectedModels, cached: expectedModels },
    );
  });

  test("uses the reviewed Zhipu snapshot without probing an undocumented directory", async () => {
    const result = await discoverProductModels({
      provider: "zhipu",
      apiKey: "fixture",
      forceRefresh: true,
      cacheFile: await temporaryCache(),
      fetchImplementation: (async () => {
        throw new Error("must not fetch");
      }) as typeof fetch,
    });

    assert.deepEqual(result.models, ["glm-5.2", "glm-4.7-flash"]);
    assert.equal(result.source, "builtin");
  });
});

async function temporaryCache(): Promise<string> {
  const directory = await mkdtemp(join(tmpdir(), "longo-model-catalog-"));
  temporaryDirectories.push(directory);
  return join(directory, "state", "model-catalog.json");
}

async function seed(cacheFile: string): Promise<void> {
  await discoverProductModels({
    provider: "openai",
    apiKey: "seed-key",
    forceRefresh: true,
    cacheFile,
    now: () => new Date("2026-08-28T00:00:00Z"),
    fetchImplementation: (async () => new Response(JSON.stringify({
      object: "list",
      data: [{ id: "gpt-5.7-terra", object: "model", owned_by: "openai" }],
    }), { status: 200 })) as typeof fetch,
  });
}
