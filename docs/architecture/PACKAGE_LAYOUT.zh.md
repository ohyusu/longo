# Longo Java 包布局

[English](PACKAGE_LAYOUT.md) | 简体中文

## 设计规则

Java package 同时表达语义所有权、依赖方向和可见性边界。目录不按文件数量机械切分，也不能因为既有 `package-private` 依赖而维持巨型平包。

1. 根 package 只保留模块的主要门面、组合根或不可再分的核心状态机；
2. 子 package 必须拥有清晰领域词汇、状态或生命周期，禁止为对称而制造一类一包；
3. 跨 package 协作使用有领域含义的公开类型和最小操作面；局部辅助状态仍可保持 `private` 或 owner package 内可见；
4. 测试 package 与被测语义 owner 对齐，跨领域场景测试放在组合根；
5. 禁止 `internal`、`impl`、`util`、`utils`、`support`、`misc`、`spi` 等泛化 package；
6. package 不是模块边界的替代品：跨发布单元或可选依赖仍由 Maven module 表达。

Java 子包在语言层面是彼此独立的 package，因此默认可见性不会自动跨子包继承；本项目据此显式设计协作契约，而不是依赖目录外观制造“层级可见性”。

## 当前语义分区

| 模块 | package | 所有权 |
|---|---|---|
| API | `api.*` | Agent、Model、Tool、Runtime、identity、message、admission 等调用者契约 |
| API wire implementation | `api.wire` | canonical writer、wire 标量与格式校验；公开 Ref 保持 API 原语义包。第一方编码实现不属于稳定用户 API；仅精确支持的 Actor 与 CanonicalMaterial 值例外，不复制 writer 或反向依赖 Protocol |
| Protocol | `protocol.json` / `protocol.decode` / `protocol.runtime` / `protocol.management` | 有界语法读取，以及运行观察、执行限制和管理数据的版本化编解码；供同版本模块协作，不是稳定用户 API，也不负责执行或准入 |
| HTTP | `http` | 共同 Session Protocol 的 HTTP 服务端适配、认证与观察；Local 固定 loopback，Managed 借用已有权威并显式配置监听地址 |
| Client | `client` | 基于 API、Protocol 与 JDK HTTP 的有界远程 Session 消费；服务端继续拥有执行和授权权威 |
| Core | `core.causal` | 所有解释器共同遵守的因果事实 |
| Core | `core.model` | Model 调用、尝试预算及模型输入输出处理 |
| Core | `core.diagnostics` | 固定有界 transition 采集与纯值投影；不扫描文件、JAR 或 JDK，不拥有文件导出和回放执行 |
| Diagnostics | `diagnostics` | 可选 Host 适配器，显式运行环境测量、私有文件导出与离线纯 reducer 回放；无执行或授权权威 |
| Core | `core.interpreter` | 本地参考解释器的一体化状态机；边界调用、控制收件箱、step materialization 与 causal commit 共同维护单次 run 的线性化 |
| Harness | `harness` | Harness 配置与运行组合根 |
| Harness | `harness.step` | 不可变 Step、admission、provider identity、诊断与 materialization |
| Harness | `harness.context` / `model` / `tool` | Context、Model、Tool 三类可扩展 contribution |
| Harness | `harness.session` | Session journal、paging 与 Session-bound execution |
| Harness | `harness.session.input` | retained steering/follow-up input 与 mutation |
| Durable | `durable` | deployment、installation 与对外 service 门面 |
| Durable | `durable.protocol` | 持久化 frame、state codec、outcome 和 exact step evidence |
| Durable | `durable.runtime` | CompileFlow action bridge 与 live run coordination |
| Durable | `durable.binding` | Model/Tool binding 与 canonical identity |
| Durable | `durable.effect` | Effect attempt、执行与 reconciliation |
| Durable | `durable.material` | 不可变发布材料、业务操作身份、绑定描述和材料闭包；不执行或授权 |
| Durable | `durable.admission` / `session` | 命令接纳、Session 权威读取与绑定 |
| Durable | `durable.postgres` / `jdbc` | PostgreSQL 持久化实现与连接事务边界 |
| Durable | `durable.business` / `child` / `context` | 业务操作、子会话及上下文工作 |
| Durable | `durable.evidence` / `progress` / `model` / `extension` | 证据保留、进度、模型事实与 CompileFlow 扩展 |
| Governance | `governance.manifest` | Application manifest、contract digest 与 verification |
| Governance | `governance.attestation` | Runtime attestation、audit persistence 与 step admission |
| Governance | `governance.policy` / `approval` | Tool policy 与 exact-call approval |
| Web Search | `websearch` | provider-neutral search/page adapter contract 与失败 certainty |
| Web Search | `websearch.evidence` | Run-scoped source truth、digest、引用与 bounded retention |
| Web Search | `websearch.tool` | `web_search` / `web_open` / `web_find` Harness Tool projection |
| MCP Client | `mcp` | 独立应用通过 Harness ToolProvider 使用的 MCP 集成；位于 `integrations/longo-mcp` |
| ACP | `acp` | 面向外部编辑器和客户端的产品协议适配；位于 `product/protocols/longo-acp` |
| DeepSeek Web Search adapter | `websearch.deepseek` | DeepSeek Anthropic-compatible wire、显式凭证、单 dispatch 映射与 usage provenance |
| App Server | `appserver` | 对外 server 门面与启动入口 |
| App Server | `appserver.protocol` | Wire value、schema、JSON codec 与 bounded transport |
| App Server | `appserver.runtime` | Per-run projection、approval brokerage 与 lifecycle coordination |
| App Server | `appserver.task` / `session` / `store` | Product Host 契约（含保留 Run 与工作区能力接口）、Session 数据契约与存储接口 |
| Code | `code` | `CodeAgent`、`CodeAgentRun`、`CodeAgentService` 产品门面 |
| Code | `code.workspace` | Workspace ownership、安全路径、mutation、artifact 与 change evidence |
| Code | `code.execution` | Execution backend、capability profile、command settlement 与 fault boundary |
| Code | `code.context` | Repository instruction 与 environment snapshot |
| Code | `code.evidence` | Host-facing outcome、artifact page、recovery、diff 与 canonical evidence encoding |
| Product Host | `producthost` | 第一方 `CodeProductHost` 的唯一组合入口与单次 run 编排 |
| Product Host | `producthost.session` | Catalog、lineage、run lease、title 与 retained input |
| Product Host | `producthost.context` | Prompt resolution、skill、recovery context 与 projection |
| Product Host | `producthost.workspace` | Canonical workspace identity、reference 与 preview |
| Product Host | `producthost.evidence` | Artifact ingress、run evidence、review reference 与 delivery recovery |
| Product Host | `producthost.delivery` | Git handoff、workspace revert 与交付路由 |
| Product Host | `producthost.state` | UI state 与 project approval grant |
| Product Host | `producthost.statefile` | owner-private 文件权限与原子发布机制 |
| Product Host | `producthost.terminal` | Session-bound 交互终端生命周期 |
| Product Host | `producthost.configuration` / `provider` | Host 配置、execution profile 与 provider-pack contract |
| Product Host | `producthost.governance` | 产品能力授权策略 |
| Service | `service` / `service.operations` | Managed Service 组合入口与运维操作 |
| Service | `service.application` / `service.application.release` / `service.application.storage` | 应用发布、运行制品和部署文件 I/O |
| Session stores | `session.codec` / `file` / `postgres` | 会话格式及文件、数据库实现 |
| Model adapters | `openai` / `deepseek` / `springai` | 独立模型供应商适配器 |
| Integration | `process` / `opentelemetry` | CompileFlow 流程桥与 OpenTelemetry 观察适配 |
| Extensions | `extension` / `skill` | Harness 扩展装配及 Skill 加载与校验 |
| Testkit / CLI | `testkit` / `cli` | 测试能力和开发者命令行入口 |

`core.interpreter`、`harness.session` 和 `appserver.session` 文件数相对较多，但分别是单一状态机、单一 Session journal 领域和纯 wire DTO family。它们没有混合第二个所有者；继续拆分只会把同一不变量分散到多个 package，因此保留为语义聚合，不属于平包豁免。

## Maven 目录规则

- 所有 leaf module 使用 Maven 标准的 `src/main/java`、`src/main/resources`、`src/test/java`、`src/test/resources`；
- leaf 目录名与 `artifactId` 一致；
- `extensions`、`models`、`sessions`、`integrations`、`product`、`testing` 等仅是仓库分类目录，不伪装成无意义 Maven aggregator；
- 根 `pom.xml` 显式聚合 leaf module，可选生态能力由 profile 激活；公开 `longo-bom` 独立于开发父 POM，只对齐实际发布的 Java 制品版本；
- 运行时、集成、产品及一致性测试保留在同一仓库，便于同时审查相关契约的变更。
- 当前计划发布 19 个 Java 制品；Protocol/Session codec 为同版内部协作制品，HTTP 为 Ring 2 preview 适配器，Client 为远程 Session 消费者，Diagnostics 为可选 Host 适配器；
  Harness/quickstart 示例只随源码提供，不部署 Maven 制品。完整名单以 `scripts/release-modules.txt` 为准。

API canonical wire 由 API 的 `api.wire` 包拥有，支持等级由精确 unsupported ledger 控制。
源码、测试与发布制品共同接受全仓边界检查；不为 generic internal-package 禁令增加例外，
也不把 writer 迁入或复制到 Protocol。

## 文档与客户端目录

- `docs/reference` 保存当前版本的参考契约、API 清单和运行指南，不以未来发布版本为目录名；
- `product/clients/typescript` 为第一方 App Protocol 客户端 SDK；Terminal、Web、Desktop 通过包导出消费，不跨目录导入 SDK 实现或生成协议源码；
- 客户端各自保存锁文件和独立构建快照，快照与缓存不进入源代码制品。

## 自动门禁

`scripts/verify-repository-boundaries.sh` 自动拒绝：

- 空目录和泛化/`internal` package；
- Java package 与物理路径不一致；
- 跨 Maven module 的 split package；
- 已完成迁移的类型回到旧 package；
- leaf 目录名与 `artifactId` 不一致；
- category 目录变成无语义 aggregator；
- Product 反向进入 Framework，或 API/Core 依赖上层模块。

门禁不设置“每包最多 N 个类”。新增子包必须说明 owner、状态、不变量和调用者；合并 package 也必须证明它们共享同一生命周期与不变量。
