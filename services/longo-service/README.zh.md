# Longo Service

[English](README.md) | 简体中文

Longo Service 通过 HTTP 提供 Managed 会话服务，将 `PostgresDurableAgentApplication` 与共享 `SessionHttpServer` 装配在一起。显式注册每个租户/应用执行域，分别提供专用数据库、持久加密密钥和 CompileFlow 工作进程。请求先认证再路由，实际调用时再次检查当前权限和服务生命周期。

可运行接入示例见 [Managed 应用](../../examples/managed-application-standalone/README.zh.md)及[安装指南](../../packaging/managed/README.zh.md)。

## 启动服务

使用 Java 21 或以上版本，[构建配套 CompileFlow 依赖](../../integrations/compileflow/README.zh.md)。在接收请求前显式安装 CompileFlow、Durable Agent 和 Session 所需数据库结构。

可信应用实现 `ManagedServiceBootstrap.create(Path)`，读取本地配置，创建数据源和模型/工具资源，校验 Release，返回 `ManagedServiceLaunch`。将 Bootstrap 放入本地 classpath。下面的类名仅用于演示，由应用自行实现，并非 Longo 自带类：

```sh
java -cp "$LONGO_CLASSPATH" io.github.ohyusu.longo.service.ManagedServiceMain \
  com.example.orders.OrdersBootstrap /etc/longo/orders.json
```

工作进程及 HTTP 监听器启动后打印 `READY http://host:port`。Bootstrap 类由可信本地配置选择，不从请求取得类名或 URL。启动及关闭诊断不输出凭据、JDBC URL 或原始模型服务异常。密钥及凭据轮换由应用管理，认证器检查当前身份与权限。

启动装配示例：

```java
PublishedRelease publication = PublishedRelease.of(manifestBytes, closureBytes, deployment);
ManagedReleaseCatalog releases = ManagedReleaseCatalog.of(List.of(publication));
// Use publication.releaseRef() as the SessionContractSettings defaultReleaseRef,
// and releases as both its SessionReleaseCatalog and ManagedDomain deployment source.
ManagedDomain domain = ManagedDomain.of(domainKey, executionScope, dataSource, persistentInboxKey,
    releases, applicationArtifactDigest, applicationSettings, sessionSettings, configureCf);
return new ManagedServiceLaunch(List.of(domain), 64, authenticator, bindAddress, 8, 256, resourceOwner);
```

启动参数限制域容量为 1–1024、HTTP 工作线程为 1–256、待处理请求容量为 1–65536。这是配置上限，并非性能承诺。示例配置 64 个域、8 个 HTTP 工作线程及 256 个排队请求。重复路由、执行范围、DataSource 对象标识或密钥指纹均被拒绝。不同的 DataSource 对象本身不能证明数据库隔离；应为每个域配置独立数据库。管理接口需要显式独立认证器及已启用的管理配置。

## 注册应用 Release

`PublishedRelease` 绑定规范发布清单，实际部署另有运行时绑定。发布时检查已保留 Blob、制品/编解码器/资源/凭据引用、有序 classpath 和声明入口，不因此授予实测运行时或数据库资格。

通过 `ManagedApplicationFactory` 定义有明确边界的 READ 工具或经批准的业务写入。`BusinessWrite` 声明线上资源、永久回执命名空间及适配器实现；`Instance` 提供确切原适配器。`ManagedApplications.businessAssembly` 选择 `RegisteredManagedExecutionHost.createBusiness` 和 `PostgresManagedBusinessRuntime`，实测运行时及原部署均须具备所需独立 ACTIVE 资格。

目标适配器必须原子提交业务变更及永久原回执，Longo 不能替任意目标系统提供此保证。当前发布拒绝将业务写入与 Context、Child、已审查 Skills 或显式 Managed 模型计量组合。项目自带 PG_REFUND_EXACT 参考实现使用固定 SQL/schema、审批及目标回执恢复；生产数据库角色和部署需要单独验证。

参见 [READ 应用](../../examples/managed-application-standalone/README.zh.md)、[业务 WRITE 示例](../../examples/campaign-publish-consumer/MANAGED.zh.md)及[支持的能力组合](../../docs/reference/CAPABILITY_COMPOSITION.zh.md#5-host-配置)。

## 访问、恢复及关闭

可信 Bootstrap 可以为已注册域调用 `ManagedAgentService.operations`，在企业认证之后挂载 `DurableOperationsHttpHandler`。直接持有原 Durable Host 的应用也可以使用 `DurableAgentOperations`。业务装配通过 `ManagedApplications.businessProofs` 提供原适配器的回执查询。[业务恢复操作指南](../../docs/reference/DURABLE_OPERATIONS.zh.md)给出完整挂载类、状态/正文/核验独立权限、历史证明选择及同请求恢复。客户端提供的操作者或结果不能作为可信依据；核验只查询原操作，不重新派发业务写入。

`drain()` 关闭新写入入口并停止工作进程，不发送业务取消。读取仍可用，已经授权的受理调用可能继续完成。`start()` 可以重新启动已排空服务。Main 关闭时先停止 HTTP，再关闭自有应用，最后关闭 Bootstrap 资源。如果无法确认借用方已停止，则报告失败并保留仍可能使用的资源，而不是提前关闭。Bootstrap 在返回 launch 前失败，由自己清理部分资源。

通过类型化 `AgentClient` 及借用的 `SessionHandle` 读取固定分页、处理过期游标及显式恢复丢失的读取缓存。独立客户端仅依赖 API/Protocol/Client 编译，运行时使用 Protocol 声明的 jackson-core。见[客户端 API 指南](../longo-client/README.zh.md)。

交互接口提供确切审批内容、独立审批者权限、原键响应查询及原生 Wait 接纳。Managed 退款示例覆盖 READ → 方案 → 审批 → WRITE、提交确认丢失及原回执恢复。Effect 视图在固定观察位置保留已接纳的 READ/WRITE 记录，但覆盖范围仍为 PARTIAL。空结果不能证明没有发生外部操作。

## 工具衍生数据的披露

有权执行 READ 工具，不代表有权查看其结果。`SessionContractSettings` 默认拒绝披露工具衍生内容。

如果源数据完全由当前 Session owner 的 READ 权限管理，可信 Bootstrap 可以显式配置 `EffectDisclosure.ownerAuthorizedReads`。每项授权固定已发布 Release、工具绑定、资源 slot 和契约及凭据 slot。否则检查目标资源的当前权限。项目自带退款实现使用原冻结 SessionBinding，以及 Host 针对已核验 ToolCall 的 `readTarget` 选择器，检查实际查看者而非执行者权限。不支持或无效选择器隐藏衍生内容，不改变执行结果。

READ 来源信息保留在私有材料存储中，不授予访问原材料的权限。Effect、输出分页、content、direct result 和历史均执行当前披露检查。披露策略版本参与视图标识，旧快照不能绕过更严格的 READ 检查。

## 默认模型进度

`ManagedAgentService.assemble` 为每个域创建有明确上限的内存模型预览。无需新增执行域、数据库，也无需手动配置观察器或挂载 HTTP 接口。默认投递器只连接没有显式观察器的模型绑定，保持原执行及部署标识不变。自定义观察器仍由原创建者管理，不自动将内容同步到服务默认预览。

通过 `SessionHandle.modelProgress(turn)`、HTTP `GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress` 或 App `turn/modelProgress` 读取当前轮次。成功观察标识原 Turn；可选预览包含不透明观察 ID、十进制字符串序号、累计文本、截断及关闭标记。见[协议格式](../longo-http/README.zh.md#模型进度预览)。

| 每个域的预览限制 | 上限 |
|---|---|
| 保留的 Run 预览 | 64 个 |
| 文本前缀 | 65,536 个 UTF-16 码元 |
| 已关闭预览保留时间 | 60 秒 |

读取不延长保留期，下次读取或投递清除过期的关闭预览。容量不足时可以驱逐已关闭预览，不会为另一个 Run 驱逐活动预览。如果全部名额被活动预览占用，拒绝新观察，但不阻塞执行或控制。投递器使用一个有界工作线程，不会为每个流式片段查询会话数据库。域应用关闭后再关闭观察器，丢弃剩余展示数据。

只有 OutputTextDelta 成为预览文本，不包含模型服务元数据及未提交工具参数。复制预览前后检查原 Turn owner、当前 READ 及源内容披露权限。撤销目标资源访问权限时，已经缓存及后续生成的衍生文本均隐藏，不含载荷的 Turn 状态仍可能可读。预览缺失或读取失败时清除原展示内容，不取消或重启模型。观察关闭、截断、驱逐或重启不是执行终态；执行及恢复以实际 Turn、已接纳输出、原命令回执和 Effect 为准。

## 验证部署

按照 [Managed 消费者测试说明](../../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.zh.md)运行。独立 HTTP READ 测试使用两个专用数据库，另需独立控制恢复及观察数据库。覆盖 Main 生命周期、命令回执、同键竞争、响应丢失、JVM 重启、固定分页、凭据轮换和取消。直接控制测试验证原 Run 的当前权限及批次公平性，不属于 HTTP 恢复。

[企业 READ 示例](../../examples/enterprise-read-standalone/README.zh.md)中的 `example.enterprise.ManagedProgressVerification` 和 `example.enterprise.ManagedProgressDisclosureVerification` 使用公开 prepare/install/launch/assemble 接入路径，连接专用 PostgreSQL 及受控 HTTP 测试服务。后者读取报告，使下一次模型调用保持待完成，撤销源权限，并检查缓存及后续预览消失，同时状态仍可读。

READ 消费者还通过 V1/V2 入口验证披露规则。针对实际候选版本运行相关消费者；受控场景验证服务行为，不代表真实模型效果或生产部署资格。
