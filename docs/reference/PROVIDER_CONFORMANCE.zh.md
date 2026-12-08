# Provider Conformance 门禁

本页列出各模型适配器支持的请求、响应和流事件，以及离线回放和在线验证的执行方式。

DeepSeek Chat Completions 与 Spring AI 的阻塞、流式入口使用运行和模型轮次生成
`AgentMessage.id()`。关联服务端日志时读取 `ModelResponse.providerResponseId()`。
两个请求可以返回相同的服务端编号。同一条流内编号改变仍视为响应不一致，工具结果继续按
`ToolCallId` 配对。

## 内容与最终交付的支持范围

下面区分 **Longo 适配器可以无损表达的请求形态** 与 **具体 Provider/模型已经通过的网络资格**。
这张表描述当前适配器合同，不承诺某个厂商的全部模型、MIME 类型或区域都支持这些输入。
资源描述符本身不读取文件或下载 URI；外部引用由实际 Provider 按其协议处理。

| 内容或能力 | 原生 OpenAI Responses | Spring AI ChatModel 桥接 | 当前 DeepSeek 适配器 |
|---|---|---|---|
| USER / CONTEXT 文本 | 支持 | 支持 | 支持 |
| USER / CONTEXT 嵌入资源、URI 引用 | 图像映射为 image，其余映射为 file；模型/MIME 另做网络资格 | 映射为 Media；具体 ChatModel/Provider 能力另验证 | 请求前拒绝 |
| 文本与资源的顺序 | 保留有序 parts | 以 Spring AI 2.1 MessagePart 保留输入顺序；实际模型/MIME 另验证 | 请求前拒绝资源 |
| Provider 私有资源 ID | 只接受 OpenAI 身份；不跨 Provider 复用 | 通用桥接无法证明归属，请求前拒绝 | 请求前拒绝 |
| Tool 结果中的资源 | 保留资源、文本与可选 structured JSON | 文本 Tool-output 协议不承载资源，请求前拒绝 | 文本 Tool-output 协议不承载资源，请求前拒绝 |
| 纯文本 Tool 结果附带 structured JSON | 保留 ordered parts 与 JSON | 保持既有 JSON 优先投影；原 payload 不改写 | 保持既有 JSON 优先投影；原 payload 不改写 |
| 原生 structured output | 可映射；模型须具备能力 | 需显式声明能力且 options 能无损表达 schema | 当前适配器不提供 |
| AgentResult 最终答案 | 三条路径共同遵守 Longo 最终接纳合同：text + 可选 structured output | 同左 | 同左 |

Tool payload 的 ordered parts 与 structured JSON 是并列事实。Spring AI 与 DeepSeek 在选择 JSON
投影前始终执行现有 `requireTextOnly()` 校验，不能因 JSON 存在而静默丢弃资源。
需要给模型看图像/文件的 Tool 结果，应选择能表达它的适配路径，或由 Harness 显式形成经过授权的内容投影；
适配器不会自行下载、转码或猜测一个文本替代值。

`ModelCapabilities` 当前用于 tool calling 与 structured output 的快速兼容检查，不是完整媒体能力目录。
媒体资格由上述实际映射和 Provider conformance 证明。输入/历史能携带资源，也不自动扩展
`AgentResult` 的最终交付范围；文件或图像交付还需要产品的资源所有权、授权与消费者合同。

### 真正派发前的有效性

请求映射完成不等于调用已经开始。Spring AI 的宿主 executor 可以让 BLOCKING 请求排队；
options 准备也可能消耗时间或观察到取消。因此适配器在映射前，以及实际进入
`ChatModel.call/stream` 前，使用同一规则核对 cancellation、绝对 deadline 和 URI 引用期限。
排队期间到期或取消时不进入 Provider，也不重新执行 optionsFactory。

不支持的内容或已过期引用保持本地 `KNOWN_FAILURE`；尚未派发时观察到的取消/运行截止保留
`AgentCancellationException`。一旦进入 Provider，异常继续遵守原有保守分类，不能仅凭一个取消异常
认定远端没有执行；已经返回的有效事实也不因后来到期而被覆盖。适配器不自动重试。

确定性回归使用可控 executor、内部 Clock 和真实 ChatModel 入口计数，分别检查排队跨截止、
资源到期、options 准备期间取消、已派发异常和晚于截止返回的原结果。DeepSeek 的资源 + JSON
反例使用本地 HTTP 端点核对零请求；原生 OpenAI 的资源正向映射仍由既有 corpus 验证。

## 两层证据

### Recorded protocol gate

默认 `mvn verify` 同时覆盖原生 OpenAI Responses adapter，以及 Spring AI 2.1 的真实
OpenAI/Anthropic `ChatModel` 生态桥接边界。它们连接本地 `MockWebServer` 回放原始 HTTP
JSON/SSE；不是 mock adapter，只有网络端点被固定，因此可以稳定复现 SDK 解析与 adapter 映射行为。

当前 corpus 覆盖：

- 原生 OpenAI Responses request 精确落线 model/options、strict Tool schema、structured output、
  `parallel_tool_calls=false` 与 `store=true`；
- 原生 Tool continuation 保留稳定 `call_id`，并持久化 Provider 输出的 message、function/custom ToolCall
  与加密 reasoning item；恢复时无状态重放这些 output item 及其后的 Tool output，不依赖 Provider 侧存储；
- 原生 response/failure 保留显式 Provider-reported `0/0` usage；缺失 Tool ID 与 5xx/断连在
  dispatch 后 fail closed 为 `UNKNOWN`，SDK retry 为 0；未知 option 在 dispatch 前拒绝；
- 原生 Responses streaming 按 output item/index 投影有界 text/Tool observations，稳定 call ID 与
  Tool ordinal 不从字符串猜测；只有 completed/incomplete/failed terminal event 聚合出的完整 Response
  可以提交，终态前 EOF 保持 `UNKNOWN`；已观察的 Tool identity、类型和参数必须与终态一致，
  完整参数快照不得替换已有证据，终态后新增事件拒绝；
- OpenAI blocking text/image/text 顺序和本地 assistant metadata 隔离：实际请求保持原始顺序，
  不把本地 `reasoningContent` 属性提升为 outbound reasoning；
- OpenAI blocking tool call：response ID、ToolCall ID/name/arguments、finish reason、
  token usage 和 outbound tool definition；
- OpenAI blocking 并行 ToolCall：两个完整调用的 ID、参数与 wire order 均保留，且
  outbound request 明确启用 `parallel_tool_calls`；
- Anthropic blocking thinking + text + `tool_use`：隐藏 reasoning 不进入应用正文，
  ToolCall identity、usage 与 stop reason 保留；
- OpenAI streaming text：有序 delta、终态 usage、response ID 和 `include_usage`；
- OpenAI streaming 多 ToolCall：真实 SDK 解析 `tool_calls[].index/id/function`，Spring
  逐调用聚合分段 arguments，adapter 保持两个调用的 ID、参数与首次出现顺序；
- OpenAI 单 chunk 多个并行 delta 及跨调用交错分片：Spring AI 2.1 按工具 index 聚合，
  固定协议回放验证原始 ID、参数、顺序与单次 HTTP 请求；
- Anthropic streaming thinking + text：`thinking`/`signature` 隔离、可见 text delta、
  message start/delta 合并 usage；Spring AI 2.1 已将 Anthropic 未缓存、缓存读取和缓存写入
  Token 计入总输入量，Product 不再重复累加，缺失的缓存明细仍不视为已报告的零；
- Anthropic streaming 多 `tool_use` block：两个 content block 的 ID、参数和顺序均保留；
- Spring AI scoped continuation：使用真实 SDK 的本地双轮 HTTP/SSE 回放，验证 Anthropic blocking/streaming
  thinking/signature 与 GLM-compatible Chat Completions reasoning_content 经新建 adapter 精确恢复；
  拒绝 scope 内不一致的工具数据、未资格化的私有 payload，禁止跨协议、Provider、模型、route 复用，
  最终普通回答不携带私有续接。该门禁不代替实际模型在线资格验证；
- OpenAI 超过 1 MiB 的 streaming Tool arguments：真实经过 SDK 与 Spring buffer 后仍被
  adapter 拒绝，不生成可提交响应；adapter unit 另证明重复 argument fragment 不被启发式
  去重、同 ID 异名 fail closed；
- OpenAI 429、Anthropic 503 和 OpenAI 请求发送后断连：SDK retry 明确为 0，均只产生
  1 个 HTTP request，并保持 `MODEL_OUTCOME_UNKNOWN`；
- OpenAI/Anthropic SSE 在终止事件前 EOF：即使 SDK 把 EOF 当作正常 Flux completion，
  adapter 也要求真实 finish reason，不能把部分正文合成为成功；
- OpenAI streaming 缺少 usage：Spring AI 合成的 `DefaultUsage(0,0)` 不算 Provider
  证据，`inputTokensReported/outputTokensReported` 保持 false；
- dispatch 前取消零 Provider 调用；STREAMING 取消 dispose 上游 subscription；BLOCKING
  取消中断实际 executor task。
- Product Host 的 JDK 17 原生 direct-SSE gate 把 `deepseek` 保持为独立 identity/key namespace，发送
  `thinking.type=enabled`、`reasoning_effort=max`、serial tools 与 usage；它要求 `text/event-stream`，
  以严格 UTF-8 处理一字节分片、CRLF/LF、16 MiB line/event、64 MiB 聚合界限和唯一 `[DONE]`，
  并逐 index 组装 ToolCall，
  将 reasoning 与可见正文分离，在第二请求精确回送私有 `reasoning_content`，并核对 Bearer credential
  不进入 JSON body；分别验证非法 UTF-8、缺少流终止标记、429，以及工具轮省略 reasoning 时的续接行为；
- OpenAI native Product pack 与 Anthropic Spring bridge pack 分离，并分别用真实 `ServiceLoader`
  回归证明可发现、identity 稳定且不会互相隐式安装；主产品构建仍拒绝两套 SDK class，并由
  Terminal/Host 双重拒绝选择未安装的 pack；
- 打包测试通过本地 SSE 端点执行 `read_file`、提交工具结果、分叉并恢复会话。检查工具轮的私有续接在重启后可用，凭据和最终轮的推理内容不会写入会话。

Spring AI 2.1 提供有序 MessagePart 与流式分片元数据。OpenAI 路径的 `ChunkMerger`
已通过同 chunk 并行调用和跨调用交错的固定协议回放。Longo bridge 使用有序 MessagePart 映射 USER/CONTEXT 内容，图片前后的文本不会在桥接层重排。
本地消息 metadata 不传入 ChatModel，避免旧 reasoning replay key 将本地事实变成 Provider 协议数据。
带 index 的 ToolCallPart partial 只产生观察事件，必须有对应完整 part 才能进入终态；完整参数不能
与已观察分片冲突，亦不能被重复累加。TextPart 的 complete snapshot 只补充尚未观察到的后缀，
最终正文按 part index 组装；同一 index 不得跨类型复用，不能混合有序与无序正文。终态之后禁止任何
新增内容（包括私有 reasoning），允许仅含 usage 的 trailer。未声明 index 的旧式 ChatModel 分片仍按既有兼容合同处理。
默认通用 bridge 仍只投影可移植的正文与工具调用。需要私有续接时，宿主必须显式选择已验证的 wire family
（`OPENAI_CHAT_COMPLETIONS` 或 `ANTHROPIC_MESSAGES`）和精确的 Provider、model、非秘密 route identity。
第一方 Zhipu 和 Anthropic pack 绑定各自协议、配置模型及 endpoint；这不是跨账户或凭据身份的证明，
需要此隔离的宿主还须将非秘密的账户/租户身份纳入 route identity。不同 scope 只回送可移植历史。
同 scope 的工具轮保留有界、版本化的私有 envelope，验证正文和工具 ID、名称、参数完全一致后才恢复有序 parts；
当前仅资格化 Chat Completions 普通 reasoning 和 Anthropic signed/redacted thinking，不把未知 opaque
payload、part 属性或分片当作可执行终态，也不保留最终普通回答的私有推理。
Longo 的统一 `ProviderContinuation` 归属由 Provider、Protocol、精确 Model selector 和可选
`routeFingerprint` 组成；路由指纹是非秘密 route identity 的 SHA-256，不包含凭据。
Scoped 新记录的指纹进入 Session/Observation codec、请求身份及容量计量；无指纹的旧记录仍可精确读取、
重新编码及计算原请求身份，但不凭空升级其授权。旧版严格 reader 不保证读取带新字段的记录。
私有续接归属与物理调用身份是两个独立合同：`AgentModel.executionScope()` 将已知的非秘密
执行绑定（端点及适配器固定配置）纳入原始模型调用、Harness step 和 Durable binding 身份。
即使请求未携带续接，另一路由也不能采用相同 Run/Turn 的原账本结果。调用包装层和独立证据 reader
须保留同一 scope；没有可信路由的借用模型仅限实例内作用域。未声明 scope 的应用模型保留原身份格式，
由宿主保证其逻辑 ID 的绑定正确性。新 scope 不会给旧账本补造归属事实。
原生 DeepSeek 绑定规范化后的实际 HTTP endpoint，原生 OpenAI Product pack 显式设置 endpoint
及 `continuationScope(baseUrl)`；借用 SDK 的通用 OpenAI adapter 若未设置 scope，仅允许该 adapter
实例内的私有续接。宿主需要跨重建精确恢复时，应声明可信、非秘密的路由身份。
OpenAI 无匹配 scope 时只发送可移植历史；DeepSeek 直接 adapter 拒绝无匹配 scope 的 continuation。
DeepSeek Product Host 在历史投影中删除不匹配的普通回答私有状态，对工具轮保留可移植调用/结果及
独立的 `deepseek.reasoning-content-withheld/1` 本地标记（发送空 reasoning 字段），不伪造模型原始推理，
不修改原 Session 记录。该回退不是精确续接；真实 Provider 可能要求原始 reasoning 而拒绝请求。
已签发的 Spring AI 私有 envelope 已有 route hash，可按原有精确 scope 验证读取，新记录同时保存统一字段。
第一方 endpoint 指纹不代表账户/租户隔离证明，不能从密钥推导、或猜测账户身份；
Durable binding 的 endpoint/account contract 仍由宿主维护。
Longo Core 不依赖 Spring AI 类型或 SDK 序列化格式。是否启用并行提议仍取决于具体模型和已验证的请求形态；
升级时重跑协议语料，并通过独立在线门禁验证真实服务。
OpenAI Responses adapter 由独立模块提供；
Spring OpenAI corpus 继续作为差分兼容证据，而不是产品必选路径。Runtime 的本地 Tool 执行并发仍由
Effect policy 独立决定。

第一方 OpenAI、Zhipu、Anthropic pack 将 SDK retry 设为 0、禁止重定向，并限制请求体只能写入一次，
避免 OkHttp 在 503 + Retry-After: 0 等场景透明重放模型请求。Anthropic 使用受控官方 SDK transport
而非 Spring AI 自带的连接恢复 HTTP client；Spring AI 仍只负责模型协议映射。真实本地 HTTP 回放核对
302/307/503 的请求次数，不能据此推断远端没有执行。任意借用的 OpenAI SDK client 或 ChatModel
默认不允许进入严格 physical-attempt 计量；只有宿主验证整个调用链并显式调用
`singlePhysicalAttemptGuaranteed()` 才可准入。请求已经离开 adapter 后，Runtime 不猜测 Provider
是否开始计费或生成。
通用 Spring adapter 保守地把请求后故障保持为 UNKNOWN。第一方 DeepSeek adapter 只按官方、可证明的
HTTP 边界收紧分类：429 为 RETRYABLE，400/401/402/403/404/422 为 TERMINAL，其余 HTTP、断流或非法
SSE 为 UNKNOWN；分类为 retryable 也不等于 adapter 自动重试。

Provider 失败的两个维度不得混成一个枚举：`ModelFailureKind` 只回答 occurrence 的结果是否已知；
完整终态因 output/context limit 截断由 `ModelResponseStatus.INCOMPLETE` 表达，异常原因先保留为稳定的
adapter `errorCode`。Harness 不得匹配异常 message 来触发 compaction、retry 或降级。只有至少两个
异构 adapter 证明 `CONTEXT_LIMIT` 等原因会触发同一种 Provider-neutral Runtime decision 后，才将该
原因提升为新的 typed public fact；不能预先扩张成通用 Provider error hierarchy。

### Live provider gate

`live-providers` Maven profile 和显式手工触发的 GitHub workflow 运行 8 项 IT、发起 9 次 Provider 请求。默认离线验证不触发真实模型请求；只在已确认免费调用额度时运行在线测试：
原生 OpenAI Responses、Spring OpenAI bridge 和 Anthropic bridge 各一次文本、一次 forced ToolCall；
DeepSeek 一次 thinking 文本，加一次由两请求组成的
thinking ToolCall→私有续接回送→最终正文循环。OpenAI 与 DeepSeek 使用 Provider 原生
`tool_choice=required` 并禁止 parallel ToolCall；DeepSeek 最终轮固定 `tool_choice=none`，并要求工具轮
正常返回非空的私有 continuation。若 DeepSeek 返回完整 ToolCall 却明确省略 `reasoning_content`，adapter
以独立的 `deepseek.reasoning-content-omitted/1` continuation 保存这一事实，并在工具结果轮回放空字段；不会
伪造 reasoning、自动重试或把 omitted 与正常 continuation 混为一种协议。Anthropic 指定
唯一工具并设置 `disable_parallel_tool_use=true`，不依赖模型是否遵循
提示词的概率。缺少任一密钥会让对应测试明确失败，绝不用 skip 冒充通过。workflow 不在 Maven 前用 shell 预检短路，
而是始终进入这 8 项 IT；因此缺密钥、Provider 拒绝、协议断裂和断言失败都由同一
测试入口判定，并在 job 失败后保存 Failsafe XML/文本报告。

这些 Provider IT 直接调用模型适配器，不启动 Managed 服务，使用 JDK 17+。
`managed-product` 在这里用于选择产品测试模块；该验证下限不改变实际 Managed Host 和 Desktop 源码入口的 JDK 21+ 要求：

```bash
OPENAI_API_KEY=... \
DEEPSEEK_API_KEY=... \
ANTHROPIC_API_KEY=... \
./mvnw -B -ntp \
  -pl :longo-openai,:longo-spring-ai,:longo-product-host -am \
  -Pmanaged-product,live-providers verify
```

可用 `LONGO_OPENAI_MODEL`、`LONGO_DEEPSEEK_MODEL` 与
`LONGO_ANTHROPIC_MODEL` 覆盖默认模型。本仓库 DeepSeek live profile 的默认模型为
`deepseek-flash`；实际模型可用性、别名路由和账户权限仍需由当前 Provider 验证。
若只验证 DeepSeek，从受控 secret manager 注入凭据，并显式允许三次付费请求：

```bash
LONGO_ALLOW_PAID_DEEPSEEK_LIVE_TEST=true \
DEEPSEEK_API_KEY=... \
JAVA_HOME=/absolute/path/to/jdk-17-or-newer \
sh scripts/verify-live-deepseek-conformance.sh
```

该付费入口只编译依赖链并执行指定的 Provider IT；它显式跳过 Spotless 与普通单测，避免把
零费用源码门禁和三次真实请求耦合在一起。完整 Reactor、格式与普通测试必须由各自门禁独立
通过。付费脚本默认使用 `deepseek-flash`，也接受显式指定的 `deepseek-v4-flash` 和 `deepseek-v4-pro`。Failsafe
报告须为所选模型保留恰好两条无秘密边界证据；每条证据包含 elapsed、input/cache/output/reasoning token 与 stream
event 数，不包含 key、prompt、reasoning 内容或响应正文。

文本与 ToolCall 两条门禁现在都通过 Product 的 Provider-neutral usage normalizer 验证 input/output
token 事实，并要求 DeepSeek 官方响应提供完整的 `prompt_cache_hit_tokens` /
`prompt_cache_miss_tokens` 拆分；命中数可以为 0，因为远端缓存是 best-effort，但字段缺失不能冒充
“未命中”。ToolCall 门禁另要求唯一非空 call ID、精确工具名、
Provider-scoped 私有 continuation、第二请求接受工具结果并产生最终 marker，以及 reasoning progress
事件不泄漏内容。Provider
没有返回 cost 时必须保持 `costReported=false`，不能伪造为零。

产品可以另外生成 `ProductCostQuote`，但它必须明确标为“目录估算”，不能冒充 Provider
报告费用。报价只消费 Provider-normalized usage 和一个精确 model binding 的
`ProductModelPricingProfile`；缓存读取/写入存在差异价格时，对应 usage split 未报告就保持
`estimatedCostComplete=false`。每份完整报价固化币种、目录 revision 与官方来源，后续价格变化
不得重算历史。自定义 endpoint、未知模型或未知价格一律不套用官方目录。该能力位于 Product Host，
不进入 Runtime/Harness；Provider adapter 只负责 usage 字段归一化，新增模型只提供 profile 与
conformance 证据。模型目录保留采用的官方价格来源、revision 与时段规则；更新目录前须重新核对
[DeepSeek 官方模型与价格](https://api-docs.deepseek.com/quick_start/pricing/)。仓库中的固定目录
不是实时价格服务，也不能覆盖自定义 endpoint 的计费规则。

同一条 Product 遥测链同时固化 model capability profile：`contextWindowTokens`、
`contextWindowMode` 与 `promptCacheMode`。UI 只用最近一次已结算、Provider 报告的 input tokens
计算“最近请求 / 模型窗口”，绝不拿 Run 累计 token 冒充上下文占用，也不使用浏览器估算驱动
compaction。未知窗口保持 0/UNKNOWN；一个 Run 内 profile 若发生变化，Projection 必须拒绝，不能把
两个不同模型绑定的 usage 混成同一条曲线。上下文准入和有界 Tool-result projection 仍由 Java
Product Host/Harness 边界执行；Renderer 只表达 Java Authority 提供的事实。

每项 IT 通过 JUnit report entry 记录适用的 provider/model、边界类型、耗时、token、stream/reasoning
计数和 cache-read 拆分、response ID、finish reason 和 ToolCall 数；workflow 无论成败都保存
Failsafe 原始报告，但不记录 API key、prompt 或 Tool arguments。

## 状态判定

- recorded tests 通过：说明当前固定协议语料与实际 SDK 栈兼容；
- live tests 通过：说明候选在当时的真实服务、凭据和模型上兼容；
- 两者都不证明所有模型、区域、限流或 Provider 故障窗口已覆盖。

资格矩阵应记录本次候选实际通过的 recorded 范围，并将真实网络验证保留为独立
外部门禁。候选仍需按 Provider/模型执行上述 live 门禁，并补账号/区域/模型的限流与延迟分布、
长响应内存曲线、OpenAI 单 chunk
多 delta/跨 call 交错矩阵，以及 SDK/协议升级后的
corpus 重放。超大 arguments 与重复内容已进入本地真实 SDK/adapter 门禁，但第三方 buffer
形成前的进程 RSS 上限仍需独立 soak。
