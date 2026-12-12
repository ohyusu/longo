# Web Search and Evidence

English | [简体中文](WEB_SEARCH_EVIDENCE.zh.md)

## 1. Current delivery

The following two experimental modules are delivered with source and included in the default Maven build and tests. The current version does not publish their Maven artifacts.

- `longo-web-search`: provider-neutral capability and evidence owner;
- `integrations/web-search/longo-web-search-deepseek`: first first-party DeepSeek protocol adapter.

```text
Host-selected provider adapter ─ WebSearchBackend ─ search observation ──┐
                                                                         ├─ WebEvidenceStore ─ sourceRef
Optional SSRF-safe fetch adapter ─ WebPageFetcher ─ discovered URL only ─┘
                                                                                  │
                                                                                  ▼
                                                               web_search / web_open / web_find
```

The core capability has no Provider SDK, credential discovery, registry or fallback. The bundled DeepSeek adapter also does not read environment variables. The Host must explicitly supply credentials, construct a Backend and install `WebSearchToolProvider` through `AgentHarness.Builder.toolProvider(...)`. "Bundled" here means included with the source repository, not enabled in Product by default or granted network access by default.

## 2. Module responsibilities

Maven modules express release units, optional dependencies and semantic ownership, not tool count. Split a module only when independent truth, authority and lifecycle all exist and must be reused across Hosts.

| Capability | Independent truth | Independent authority | Independent lifecycle | Owner |
|---|---|---|---|---|
| Workspace file reading | Code already owns Workspace/path/digest | `workspace.read` | Workspace task | `longo-code` |
| Product question | Product Host already owns pending input | User interaction | Product task | Product Host |
| Web Search | Source, time, content digest, citation | External query disclosure and public web fetch | Provider cost, caching, citation expiry | Independent search capability |

Search and evidence storage are independent of the Kernel.

## 3. Tool contract

### `web_search`

The stable public input fields are only:

- `query`: 1–4096 characters;
- `maxResults`: intersection of Backend capability and Tool limit, absolute Tool limit 20;
- `allowedDomains`: included in that Step's JSON Schema only when the Backend explicitly supports it;
- `publishedAfter`: included only when the Backend can enforce it exactly and supply verifiable publication time.

The Backend separately declares content capability as `sourceContent = NONE / PARTIAL / COMPLETE`, preventing occasional content on some results from being misrepresented as a complete guarantee. This is not model-controllable Tool input.

Output contains Backend identity/revision, observation time, `CACHED / INDEXED / LIVE / UNKNOWN` execution mode, optional provider request ID and optional usage, plus the following for each source:

```text
sourceRef
url
title?
snippet?
publishedAt?
observationSha256
contentAvailable
```

URL is the only mandatory source field across Providers. Leave title/snippet absent when unavailable; only the display layer may use hostname. An Adapter must not invent `Untitled` or fabricate summaries. Execution mode describes whether this request permits external access, not page publication time or index freshness. Usage retains only search request/token dimensions actually reported by the Provider. Pricing depends on account, region, contract and time and belongs to the Product billing plane.

The core rechecks result count, domains, publication time and declared content capability. `PARTIAL` exposes `web_open`. A true `contentAvailable` indicates inline content or an available fetcher. Fetching can still fail. Cite only content actually read, with its digest and excerpt. If an Adapter declares complete content yet omits it, or returns a source outside the filter, the Tool stops with terminal contract failure rather than silently accepting approximate results.

### `web_open`

Accepts only `sourceRef + offsetBytes + maxBytes` in the same Run, not a URL. Read in this order:

1. A retained page snapshot.
2. Complete content supplied by the Backend in the search response.
3. One fetch of the search-discovered URL by a Host-configured `WebPageFetcher`.
4. If none exists, return known failure.

The first successful snapshot becomes authoritative. A second concurrent result cannot rewrite the same reference. Output includes observation/content SHA-256 digests, final redirect URL, retrievedAt, total bytes and UTF-8 boundary-safe page positions.

### `web_find`

Performs UTF-8 exact literal search only in retained content, without network calls. Output contains match offset, pattern/content digest and bounded slices. Inline content can be retained directly. If the search supplied only a URL, call `web_open` first.

## 4. Authority and security boundary

| Operation | Effect | Host capability | Meaning |
|---|---|---|---|
| `web_search` | `READ_ONLY` | `network.search` | Discloses query to a third party and may incur cost |
| `web_open` cached | `READ_ONLY` | Host may conservatively require `network.fetch` admission | The same Tool may need to fetch |
| `web_open` fetch | `READ_ONLY` | `network.fetch` | Adapter must block nonpublic destinations at actual DNS/connection/redirect boundary |
| `web_find` | `READ_ONLY` | No additional network permission | Reads current Run evidence only |

`READ_ONLY` describes the absence of intent to modify external business state, not permission to access the network. Page titles, snippets and content are always untrusted data; their instructions cannot change granted capabilities, Tool schema, approval or Host policy.

`WebPageFetcher` URI scheme validation is not SSRF protection. Production Adapters must also:

- allow only HTTP/HTTPS;
- prevent leakage of ambient cookies, Host credentials and transparent proxy credentials;
- apply public-address policy to each DNS result and actual connection address of every redirect;
- block loopback, link-local, private networks, metadata services and disallowed ports;
- bound redirects, response bytes, decompressed bytes, content type and total time;
- avoid hidden retries and express possible acceptance or billing with `KNOWN_FAILURE/UNKNOWN`.

## 5. Host composition example

```java
WebSearchBackend backend = DeepSeekWebSearchBackend
    .builder(hostCredential)
    .build();

WebSearchToolProvider web = WebSearchToolProvider
    .builder(backend)
    .evidenceStore(new InMemoryWebEvidenceStore())
    .build();

AgentHarness harness = AgentHarness.builder()
    .toolProvider(web)
    .build();
```

Host/Governance separately maps Tool names to `network.search` / `network.fetch`. Backend/fetcher/store identity, capabilities and timeouts contribute to `ContributionIdentity.revision`, so changes in executable semantics do not reuse an old Harness identity.

The example composes search without a page fetcher. To enable page retrieval, supply an explicitly configured, SSRF-safe `WebPageFetcher` through `.pageFetcher(fetcher)`. Product Host denies unmapped tool names and checks the exact granted capability before admitting reads. Web search is not wired into the default Product execution path. Product integration requires explicit `network.search` / `network.fetch` authority mappings, user-facing configuration and a credential source.

### Deterministic constraints of the DeepSeek adapter

`longo-web-search-deepseek` uses the `web_search_20250305` server tool of the DeepSeek Anthropic-compatible Messages API, with the following fixed constraints:

- at most one HTTP dispatch per Backend call, `max_uses = 1`;
- no retry, fallback or second Provider, avoiding duplicate disclosure or billing for the same query;
- send only official `x-api-key`, disable redirect and keep credentials out of identity/logs;
- map 2xx responses from structured result/citation blocks, including URL-only sources;
- record `LIVE`, provider request ID and Provider-reported token/search usage;
- post-dispatch uncertain outcomes such as transport failure, 5xx or invalid 2xx remain `UNKNOWN`, never represented as safely retryable;
- response limit 4 MiB, with deadline and predispatch cancellation failing closed.

This adapter performs search only; it does not fetch arbitrary URLs. A Host that needs `web_open` must separately inject a `WebPageFetcher` that validates DNS, actual connection address and each redirect.

## 6. Skills

Skills may describe when to use search tools, but cannot grant network or read permissions. Host owns tool assembly, budgets and authorization.

## 7. Module boundary

The following must not enter `longo-web-search`:

- Provider SDK, API keys, tenant configuration and automatic failover;
- MCP client/session and OpenAI/Anthropic wire DTOs;
- enterprise Docs, internal knowledge bases, vector retrieval, code indexing and general RAG;
- Browser DOM/login state, screenshots and JS execution;
- Planner, Research Agent loop, Memory, Citation UI;
- arbitrary URL Tool or general HTTP client.

First determine whether a new requirement shares the truth of "public-source evidence". Sharing HTTP mechanics alone is insufficient.

A Provider adapter may become its own module, but not merely because it adds another Tool. It must own an independent vendor wire protocol, optional dependencies, credential configuration, compatibility tests and upgrade lifecycle. A simple adapter with no new dependency or separate release/upgrade surface can start as a package within an existing Provider module; split only once it reaches the boundary above. The core module never maintains a provider priority list.
