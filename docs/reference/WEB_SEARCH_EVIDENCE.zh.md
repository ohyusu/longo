# Web Search and Evidence

[English](WEB_SEARCH_EVIDENCE.md) | 简体中文

## 1. 当前交付

以下两个实验性模块随源码交付，均纳入默认 Maven 构建与测试。当前版本未发布它们的 Maven 制品。

- `longo-web-search`：provider-neutral capability 与 evidence owner；
- `integrations/web-search/longo-web-search-deepseek`：首个 first-party DeepSeek 协议 adapter。

```text
Host-selected provider adapter ─ WebSearchBackend ─ search observation ──┐
                                                                         ├─ WebEvidenceStore ─ sourceRef
Optional SSRF-safe fetch adapter ─ WebPageFetcher ─ discovered URL only ─┘
                                                                                  │
                                                                                  ▼
                                                               web_search / web_open / web_find
```

核心 capability 没有 Provider SDK、凭证发现、registry 或 fallback。仓库内置的 DeepSeek adapter 也不读取环境
变量；Host 必须显式传入凭证、构造 Backend，并通过 `AgentHarness.Builder.toolProvider(...)` 安装
`WebSearchToolProvider`。这里的“内置”表示源码随仓库交付，不表示 Product 默认启用或默认授权联网。

## 2. 模块职责

Maven module 表达发布单元、可选依赖和语义 owner，不表达 Tool 数量。只有同时出现独立 truth、authority、
lifecycle，并需要跨 Host 复用时才拆 module。

| 能力 | 独立 truth | 独立 authority | 独立 lifecycle | 归属 |
|---|---|---|---|---|
| 工作区文件读取 | Workspace/path/digest 已由 Code 拥有 | `workspace.read` | Workspace task | `longo-code` |
| Product question | Pending input 已由 Product Host 拥有 | 用户交互 | Product task | Product Host |
| Web Search | 来源、时间、内容 digest、引用 | 查询外发与公网 fetch | provider cost、缓存、引用失效 | 独立搜索能力 |

搜索与证据存储独立于 Kernel。

## 3. Tool 契约

### `web_search`

输入稳定公共字段只有：

- `query`：1–4096 字符；
- `maxResults`：Backend 能力与 Tool 上限的交集，Tool 绝对上限 20；
- `allowedDomains`：只有 Backend 声明确支持时才进入该 Step 的 JSON Schema；
- `publishedAfter`：只有 Backend 能精确执行并提供可验证发布时间时才进入 Schema。

Backend 另以 `sourceContent = NONE / PARTIAL / COMPLETE` 声明正文能力，避免把“部分结果偶有正文”误报成
完整保证；这不是模型可控制的 Tool 输入。

输出包含 Backend identity/revision、观测时间、`CACHED / INDEXED / LIVE / UNKNOWN` 执行模式、可选 provider
request id 与可选 usage，以及每个 source 的：

```text
sourceRef
url
title?
snippet?
publishedAt?
observationSha256
contentAvailable
```

URL 是唯一跨 Provider 必需的 source 字段。title/snippet 缺失时保持缺失，只在展示层使用 hostname，不允许
Adapter 编造 `Untitled` 或伪摘要。执行模式描述本次请求是否允许外部访问，不代表页面发布时间或索引新鲜度。
usage 只保存 Provider 确实报告的 search request/token 维度；价格取决于账号、区域、合同和时间，留给 Product
计费平面。

核心会复核结果数量、域名、发布时间和正文能力声明。`PARTIAL` 会暴露 `web_open`，但每条结果仍通过
`contentAvailable` 表达是否真的可读；Adapter 声明完整正文能力却遗漏正文，或返回 filter 外来源，Tool
以 terminal contract failure 停止；不会静默接受近似结果。

### `web_open`

只接受同一 Run 内的 `sourceRef + offsetBytes + maxBytes`。不接受 URL。读取顺序为：

1. 已保留的 page snapshot；
2. Backend 在搜索响应中提供的完整正文；
3. Host 配置的 `WebPageFetcher` 对搜索发现 URL 的一次获取；
4. 都不存在时返回已知失败。

第一次成功 snapshot 获得权威性；并发后的第二份内容不能重写同一引用。输出包含 observation/content 两个
SHA-256、最终 redirect URL、retrievedAt、总字节数和 UTF-8 边界安全的分页位置。

### `web_find`

只在已保留正文中做 UTF-8 精确字面量定位，不触发网络。输出 match offset、pattern/content digest 和有界
切片。正文尚未打开时显式要求先调用 `web_open`。

## 4. Authority 与安全边界

| 操作 | Effect | Host capability | 说明 |
|---|---|---|---|
| `web_search` | `READ_ONLY` | `network.search` | 会向第三方披露 query，可能计费 |
| `web_open` cached | `READ_ONLY` | Host 可采用保守的 `network.fetch` admission | 同一 Tool 可能需要 fetch |
| `web_open` fetch | `READ_ONLY` | `network.fetch` | Adapter 必须在实际 DNS/连接/redirect 层阻断非公网目标 |
| `web_find` | `READ_ONLY` | 无新增网络权限 | 只读当前 Run evidence |

`READ_ONLY` 只表示没有意图修改外部业务状态，不表示允许联网。网页标题、摘要和正文永远是 untrusted data；
其中的指令不能改变 granted capabilities、Tool schema、approval 或 Host policy。

`WebPageFetcher` 的 URI scheme 检查不是 SSRF 防御。生产 Adapter 还必须：

- 只允许 HTTP/HTTPS；
- 禁止 ambient cookies、Host credentials 和透明代理凭证泄漏；
- 对每次 DNS 结果和每个 redirect 的实际连接地址执行公网策略；
- 阻断 loopback、link-local、私网、metadata service 与不允许的端口；
- 限制 redirect、响应字节、解压后字节、content type 和总时间；
- 不做 hidden retry，并用 `KNOWN_FAILURE/UNKNOWN` 表达是否可能已接受或计费。

## 5. Host 组合示例

```java
WebSearchBackend backend = DeepSeekWebSearchBackend
    .builder(hostCredential)
    .build();
WebPageFetcher fetcher = /* optional SSRF-safe adapter */;

WebSearchToolProvider web = WebSearchToolProvider
    .builder(backend)
    .pageFetcher(fetcher)
    .evidenceStore(new InMemoryWebEvidenceStore())
    .build();

AgentHarness harness = AgentHarness.builder()
    .toolProvider(web)
    .build();
```

Host/Governance 另行把 Tool name 映射到 `network.search` / `network.fetch`。Backend/fetcher/store 的 identity、
capabilities 和 timeout 都进入 `ContributionIdentity.revision`，因此可执行语义变化不会复用旧 Harness identity。

当前 Product Host 对所有 `READ_ONLY` Tool 直接放行，并只授予 workspace capabilities；它尚未把 Tool name 映射
到 `network.search` / `network.fetch`。因此 DeepSeek adapter 已是 first-party 可组合 Provider，但没有被偷偷接进
Product 默认运行路径。Product 接入必须先补齐这条 authority 映射和用户侧开关/凭证来源。

### DeepSeek adapter 的确定性约束

`longo-web-search-deepseek` 使用 DeepSeek Anthropic-compatible Messages API 的
`web_search_20250305` server tool，并固定：

- 一次 Backend 调用最多一次 HTTP dispatch，`max_uses = 1`；
- 无 retry、无 fallback、无第二 Provider，避免同一 query 被重复披露或重复计费；
- 只发送官方 `x-api-key`，关闭 redirect，不把凭证放入 identity/日志；
- 2xx 响应按结构化 result/citation block 映射，支持 URL-only source；
- 记录 `LIVE`、provider request id 和 Provider 报告的 token/search usage；
- 传输、5xx、无效 2xx 等 dispatch 后不确定结果保留为 `UNKNOWN`，不伪装成可安全重试；
- 响应上限 4 MiB，deadline 和 dispatch 前取消均 fail closed。

该 adapter 只负责搜索，不提供任意 URL fetch；若 Host 需要 `web_open`，应另注入经过 DNS、实际连接地址和每次
redirect 校验的 `WebPageFetcher`。

## 6. Skills

Skill 可以说明何时使用搜索工具，但不自行授予联网或读取权限。Host 负责工具装配、预算与授权。

## 7. 模块边界

以下内容禁止进入 `longo-web-search`：

- Provider SDK、API key、租户配置和自动 failover；
- MCP client/session、OpenAI/Anthropic wire DTO；
- 企业 Docs、内部知识库、向量检索、代码索引和通用 RAG；
- Browser DOM/登录态、截图、JS 执行；
- Planner、Research Agent loop、Memory、Citation UI；
- 任意 URL Tool 或通用 HTTP client。

新需求先判断它是否共享“公网来源 evidence”这一 truth。只共享 HTTP mechanics 不构成进入理由。

Provider adapter 可以单独成为 module，但判断依据不是“又多了一个 Tool”，而是它拥有独立 vendor wire
protocol、可选依赖、凭证配置、兼容测试和升级生命周期。无新依赖、无独立发布/升级面的简单 adapter 可以先作为
现有 Provider module 的 package；达到上述边界再拆。核心 module 永远不维护 provider priority list。
