# Longo Service

[English](README.md) | 简体中文

此第一方 Preview 在 `PostgresDurableAgentApplication` 和共享 `SessionHttpServer` 之上装配显式注册的 tenant/application 执行域。每个域拥有独立数据库、持久加密密钥及现有 CF-backed worker。请求先认证再固定路由；每次 authority 调用再次检查当前权限与服务生命周期。

可信应用实现 `ManagedServiceBootstrap.create(Path)`。它读取本地配置，打开自身数据源及 model/tool 资源，校验并注册正式 Release，返回 `ManagedServiceLaunch`。launch 的 `resources` owner 在 HTTP 和 service shutdown 后关闭这些借用资源。若 bootstrap 在返回前失败，由 bootstrap 负责部分资源清理。

具名入口要求 Java 21 或以上，classpath 上具备应用 Bootstrap。以下演示扩展 SPI：`com.example.orders.OrdersBootstrap` 是占位符，并非随包交付的可运行 class。第一方应用装配见 [Managed 打包指南](../../packaging/managed/README.zh.md)。独立编译消费者示例及数据库前置条件见下方链接。

```sh
java -cp "$LONGO_CLASSPATH" io.github.ohyusu.longo.service.ManagedServiceMain \
  com.example.orders.OrdersBootstrap /etc/longo/orders.json
```

bootstrap class 是可信本地 classpath 条目，不是 URL 或由请求数据选择的 class。启动行是 `READY http://host:port`。配置错误及关闭失败不打印凭据、JDBC 字符串或 provider exception message。部署特定 secret 及认证轮换仍由 bootstrap 负责；`SessionRequestAuthenticator` 在当前 authority 检查时再次调用。

launch 使用以下实际装配：

```java
PublishedRelease publication = PublishedRelease.of(manifestBytes, closureBytes, deployment);
ManagedReleaseCatalog releases = ManagedReleaseCatalog.of(List.of(publication));
// Use publication.releaseRef() as the SessionContractSettings defaultReleaseRef,
// and releases as both its SessionReleaseCatalog and ManagedDomain deployment source.
ManagedDomain domain = ManagedDomain.of(domainKey, executionScope, dataSource, persistentInboxKey,
    releases, applicationArtifactDigest, applicationSettings, sessionSettings, configureCf);
return new ManagedServiceLaunch(List.of(domain), 64, authenticator, bindAddress, 8, 256, resourceOwner);
```

正式 Release digest 覆盖精确 canonical manifest。独立 runtime binding 从实际部署计算。发布验证每个保留 Blob、artifact/codec/resource/credential reference、有序 classpath 和声明入口。它不建立 runtime 兼容资格，也不授予 pg-session 保证。registered execution host 支持有界 READ tool 及基于精确已发布业务 adapter 的 `BUSINESS_OPERATIONS`。独立第一方 `PG_REFUND_EXACT` 参考分支保留固定 SQL/schema、审批、native adoption 及原 target receipt 链；运行此参考实现不证明生产 Host 或 SQL role 部署资格。

`ManagedServiceBootstrap` 装配可信服务资源。应用作者使用 `ManagedApplicationFactory` 定义有界 READ tool 和经批准的业务写入：`BusinessWrite` 声明固定线上资源、永久 receipt namespace 和 adapter 实现；`Instance` 提供精确原 adapter。`ManagedApplications.businessAssembly` 选择 `RegisteredManagedExecutionHost.createBusiness` 与 `PostgresManagedBusinessRuntime`，要求测量的 runtime 与原部署具备独立 ACTIVE 资格。adapter 必须原子绑定目标 mutation 和原永久 receipt；Longo 不提供该目标保证。当前发布拒绝业务写入与 Context、Child、已审查 Skills 或显式 managed-model accounting 声明的组合。见 [READ 应用](../../examples/managed-application-standalone/README.zh.md)、[业务 WRITE 消费者](../../examples/campaign-publish-consumer/MANAGED.zh.md) 和[当前作者/runtime 矩阵](../../docs/reference/CAPABILITY_COMPOSITION.zh.md#5-host-配置)。

可信 bootstrap 可对已注册域调用 `ManagedAgentService.operations`，通过 `DurableOperationsHttpHandler` 将返回 gate 挂载在现有企业认证之后。直接持有原 Durable Host 的应用也可从该 Host 构建 `DurableAgentOperations`。对 business assembly，`ManagedApplications.businessProofs` 将原 adapter 的 receipt 查询提供给同一 Operations gate。[原操作恢复指南](../../docs/reference/DURABLE_OPERATIONS.zh.md) 包含完整挂载 class、独立 status/payload/reconciliation 权限、精确版本 proof 选择和同请求响应恢复。借用入口查询原目标 receipt，不接纳客户端提供的 actor 或 result；恢复不会派发替代业务 WRITE。

关闭时停止 HTTP，在不发送业务取消命令的情况下关闭自有 application，再关闭 bootstrap 资源。编程式 `drain()` 关闭新写入，保留读取及用于重启的持久工作。registry 和 worker 上限是 Host 配置约束，并非新协议保证。schema 安装是显式部署操作，而非请求时操作；应用要求已有 CF、durable agent 及 Session schema。

独立 consumer suite 通过真实 HTTP 与 SQL 测试具名 Main、资源 owner 关闭、原键竞争、响应丢失、JVM 重启、固定 snapshot page、凭据轮换及 queued/active 取消。独立 direct 恢复 case 检查原 Run 上当前稳定 principal 权限及批次公平性，不使用 HTTP 且需要第三个专用数据库。针对候选 runtime 遵循[消费者命令与前置条件](../../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.zh.md)。这些检查不替代部署资格。

类型化 `AgentClient`/借用 `SessionHandle` 提供严格观察 reader、固定多页 projection、cursor 过期及丢失 read cache 的显式恢复。独立消费者仅依赖 API/Protocol/Client 编译，运行使用 Protocol 声明的 jackson-core 依赖。使用 consumer suite 验证 service JVM replacement 和实际 SQL 观察；见 [Client API 指南](../longo-client/README.zh.md)。

Interaction 路由现支持精确审批 view、独立 approver 授权、原键响应查询及 native Wait adoption。Managed refund 消费者覆盖 read → proposal → approval → write、未知 commit 确认、原 receipt reconciliation 及强制进程重启。Effects 在固定 cut 保留已采纳 READ/WRITE 事实；覆盖仍为 PARTIAL，因此空结果永不证明无效果。为选定候选运行当前消费者并记录精确范围。完整 Profile、实测 Java runtime 资格及生产 readiness 仍是独立门禁。

只读执行不是披露授权。`SessionContractSettings` 默认拒绝 tool-derived data 披露。对于数据完全受当前 Session owner READ 管控的资源，可信 bootstrap 必须显式提供 `EffectDisclosure.ownerAuthorizedReads`；每个 grant 固定精确已发布 Release、tool binding、resource slot/contract 和 credential slot。单独保护的目标资源使用其当前目标授权。第一方 refund runtime 要求原冻结 SessionBinding 及 Host 对经验证原 ToolCall 的 `readTarget` selector；它检查实际 viewer，不借用 executor 权限。不支持或无效 selector 隐藏衍生数据，不改变原执行结果。

READ provenance 保留在现有私有 material store 中，永不授予其 source material 的公开访问权。Effects、output page、content、direct result 和 history 共享当前披露检查。Managed disclosure policy version 参与 view identity，因此旧策略产生的 snapshot 无法绕过更严格 READ 检查。READ-only consumer 通过 V1/V2 入口验证这些披露边界；生产资格必须针对实际部署建立。

## 默认模型进度

`ManagedAgentService.assemble` 为每个固定域拥有有界暂态模型文本观察。应用作者无需额外 worker、store、observer 配置或 HTTP mount。装配仅将其 delivery 提供给没有显式 observer 的模型 binding，保留原 Model executor、Tool binding、Harness generation、registration 及语义 deployment identity。作者提供的 observer 保留原所有权；该自定义 binding 不隐式将观察镜像至 service 默认 preview。

通过 `SessionHandle.modelProgress(turn)`、HTTP `GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress` 路由，或 App 方法 `turn/modelProgress` 读取当前 Turn。每次成功观察标识原 Turn。可选 preview 含不透明 observation ID、十进制字符串序列、累计文本、truncation flag 及 observation-closed flag。[HTTP 指南](../longo-http/README.zh.md#模型进度预览)描述精确 wire 结构。

默认 owner 最多保留 64 个 Run preview，每个文本前缀最多 65,536 个 UTF-16 code unit。关闭的 preview 在 60 秒后停止可读；下次读取或 delivery 移除过期条目。需要容量时先驱逐 closed preview，再考虑 active preview。不会为接纳另一个 observer 驱逐 active preview。delivery 饱和时拒绝观察，不阻塞执行或控制。读取不延长保留期。delivery 使用一个有界 worker；模型 callback 更新有界内存，永不为单个 fragment 查询 Session 数据库。service shutdown 在关闭域 application 后关闭此 observer，并丢弃剩余展示状态。

每次 preview 读取使用原 Turn owner 及当前 READ 权限。复制 preview 前后也检查与 output/history 相同的保留 source-content disclosure policy。撤销线上业务资源访问权限会隐藏已缓存及后来衍生文本，而不含载荷的 Turn 状态可以保持可读。缺失 preview 或读取错误要求消费者清除先前展示前缀；两种情况均不取消或重启原模型。

只有 OutputTextDelta 成为公开 preview 文本。Provider metadata 与未提交 tool argument 不进入此 view。观察关闭、截断、驱逐、断连及进程替换均不建立最终执行结果。权威 Turn、已采纳 output、原 command receipt 和 native effect 仍是结果和恢复面。不存在 progress journal、replay cursor 或新 admission ledger。

[enterprise-read-standalone](../../examples/enterprise-read-standalone/README.zh.md) 的独立 `example.enterprise.ManagedProgressVerification` 及 `example.enterprise.ManagedProgressDisclosureVerification` 消费者，在自有 PostgreSQL 与 HTTP fixture 上执行公开 prepare/install/launch/assemble 路径。后者执行真实线上报告读取，保持下一模型 pending，撤销 source 权限并检查已缓存和后来 preview 文本消失，同时原状态仍可读。受控结果是行为验收证据；生产资格仍是单独 Host 部署决策。
