# 企业已有体系中的 Agent 接入

[English](ENTERPRISE_ADOPTION.md) | 简体中文

本文说明 Java 应用如何接入 Agent。各模块的发布范围与运行条件见[发布标准](RELEASE_CRITERIA.zh.md)。

## 1. 接入目标与已有体系的分工

目标是让已有 Java 业务、登录、网关、审批、发布和监控体系的团队，为一个有明确资源范围的 Agent 业务增加少量适配代码，并使业务人员、运维人员能从正式入口处理异常。接入完成以完整业务链路和异常处置能闭合为准，不能只验证一次模型返回。

| 已有体系 | 应用需要提供 | Longo / CF 负责 |
| --- | --- | --- |
| 登录与身份 | 现有网关验证后的凭据、稳定 actor 与当前权限 | 每次请求与关键执行边界核对原身份；不维护第二份用户或角色库 |
| Java 业务接口 | 原版本、有界的 READ callback，或有原操作查询合同的业务写适配器；固定资源与参数合同 | 固定原 Release、原目标与最终调用；保留观察、业务回执与采用事实 |
| 资源权限 | 当前用户对声明业务范围的访问判断；业务 API 的行级可见性 | 派发、结果采用、历史正文及预览披露分别检查 |
| 审批 | 已有审批入口和身份，按原 Interaction / Effect 提交决定 | 保留批准与原最终意图的绑定；不从角色或模型文本推导批准 |
| 发布 | 已验证的制品、配置、凭据引用、运行材料与资格 | 原 Release 校验、接纳和执行资格；不使用最新同名实现替代旧版本 |
| 运维与工单 | 原 Run 对应业务记录、原凭证只读查询、当前资源策略、审计出口 | 原 Run / Effect 查询、原调用检查与原结果核验；不重复派发业务动作 |
| 监控 | 已有 OTel / 指标 / 日志 / 告警接收端 | 沿用现有事件与指标合同；业务成功仍由目标业务凭证证明 |

CF 保留通用执行、租约、Effect resolution 和终止事实。Longo 保留模型循环、Tool 意图、Session、结果采用和上下文事实。Host 把企业身份、资源、版本、传输与生命周期装配到这两层。

## 2. 从一个实际 Java READ 业务开始

完整独立消费者位于 [Enterprise READ](../../examples/enterprise-read-standalone/README.zh.md)，无仓库父 POM。源码中的工厂、HTTP 业务接口、验证入口和 Reviewed 装配类共同给出可编译路径。

运行时要求按具体入口核对：平台 JAR 的 Java 17 编译目标不代表所有应用发布入口可在 Java 17 执行。当前 `ApplicationPublication` 的平台合同要求 Java feature 至少 21。准备并记录实际 measured runtime，保留原资格检查；其他独立入口仍遵循各自最低版本与配对要求。

业务作者主要完成四件事：

1. **发布应用定义。** 声明模型、工具输入 schema、限额、资源和逻辑凭据；将实现与原有序 JAR 闭包一起准备为 Release。
2. **提供真实 Java callback。** `OnlineReader` 可以调用现有 HTTP、RPC 或数据库层。它收到可信的原 Session/Run/Turn、当前稳定用户和固定资源；模型只提供工具参数。
3. **连接当前身份与资源权限。** 实现 `ManagedApplicationAccess`，将已有身份与策略接口适配为当前判断。注入该接口时，配置须省略静态 `auth`，避免两份身份来源同时生效。
4. **装配已有服务生命周期。** 以 `ManagedAgentService.assemble(...)` 装配域，并借用已有网关、HTTP 容器和审计出口。需要持久恢复的会话使用 Managed；仅需进程内执行的业务可用 Local。

服务拥有者需要遵守关闭确认合同：开始关闭即拒绝新请求和重新启动，先确认 delivery scheduler 与原 worker 在既有预算内退出，再关闭其事务入口和 model-progress 依赖。超时或中断会保留同一批未退出资源；保留原 service 对象，解除阻塞后对它再次 close，不装配另一实例来代替原清理。借用的数据源、模型与其他依赖仍由企业应用拥有，只有原应用全部退出得到确认后才可释放。该顺序覆盖 Managed 正式拥有路径；调用方直接借用的底层 CF 对象仍需遵守各自生命周期。

`OnlineResource` 明确资源种类、authority、account、namespace、resourceId 和 credential reference。tenant/application 来自可信 Host 域。模型参数不能改变这些目标；`kind` 也不是授权。当前通用 READ 合同使用有限、显式的业务资源范围，不能把一个全局数据源的粗粒度授权描述成任意行级授权。业务 API 仍应按可信用户限制实际数据。

HTTP callback 使用覆盖凭据解析、请求发送和完整正文接收的同一绝对预算。凭据解析器自身必须有界；同步解析消耗原预算，解析结束时预算已耗尽则不再派发。示例对同一次 `sendAsync` future 的完整完成作有界等待，以原绝对 deadline 与声明窗口中更早者为上限，并在派发前复查取消与剩余预算；响应头或首字节到达不会结束这个等待期限。该机制不承诺抢占任意阻塞的 Java 凭据回调。发出后超时或中断时取消原 future、保留中断，返回 `UNKNOWN / STOP`，不自动重发。调用前已经取消或过期则不派发；正文仍受字节上限约束。可独立运行的 `EnterpriseReadHttpVerification` 覆盖正常返回、正文停顿、中断、超限和派发前拒绝。

`authenticate` 处理当前请求；`currentOwner` 在恢复与后台边界检查原稳定 owner，不依赖原 token 永久有效；`permitsRead` 默认拒绝；管理身份与 Child owner 各自独立。权限 callback 可能运行在原数据库事务边界，必须有界且不阻塞远端网络；企业策略分发及其新鲜度合同仍由已有身份系统负责。

## 3. 原观察、采用与披露

接入时最容易混淆的三个动作具有不同责任：

| 动作 | 判断的问题 | 撤权后的行为 |
| --- | --- | --- |
| 观察外部结果 | 原调用实际返回了什么 | 已发生的真实结果仍保留为原观察，不能伪造为没有执行 |
| 采用结果 | 当前运行能否把结果交给后续模型或步骤 | 原选择记录 STOP；后来恢复权限不改写该选择 |
| 披露正文 | 当前查看者能否看到原输出及其派生内容 | 历史正文、缓存页和模型预览按当前资源权限拒绝披露 |

在线 READ 复用原 Step-source adoption proof 和原 receipt 选择事务。历史披露从原 Session 保留的资源合同核对目标，不能根据当前新工厂重建旧结果的资源身份。订单与其他业务资源各自保持明确的原合同。

对于原版代码或材料缺失，恢复应定位到原版本。部署新版本时保留需要继续服务的原制品与运行容量；原 JAR 闭包改变后，不得修改旧 bundle 的摘要来制造“恢复成功”。新制品的受控回归和旧制品的真实运行是不同证据。

## 4. 业务页面中的进度与控制

默认 Managed 装配提供有界的模型输出预览，Java Client、TypeScript SDK 和 Web 使用同一公开 Session 路由：

`GET /v1/sessions/{sessionRef}/turns/{turnRef}/model-progress`

预览只有输出正文、原 observation 标识、序号、截断与关闭标记。它不包含 Provider 属性、凭据、Tool 参数草稿或可继续执行的游标。预览关闭不等于 Turn 完成；最终结果和终止仍由原 Turn、receipt 与历史输出确定。

预览缓存按执行域有界保存在内存，未配置作者观察器时才装配默认观察器；不逐 token 写数据库。每次读取先后复核当前身份、原 Turn 归属及原业务资源披露权。正文暂时不可用时，状态读仍可保持可用。页面对缺失、读取失败、切换任务和终止清除旧预览，同时推进原观察 generation，使此前在途响应失效。后续状态元数据恢复也不会重新接纳旧正文，下一次读取必须取得新的当前观察。

第一方 `SessionHttpServer` 为普通请求、控制命令和原对象恢复观察分别保留有界 HTTP 执行容量。取消、暂停、恢复和交互决定使用控制池；原命令回执、Turn/暂停/Interaction 状态及原 Context/Child work 查询使用恢复观察池，管理命令回执、当前准入政策和原 Release 的执行资格也进入该观察池。控制池与恢复观察池各有 2 个 worker、8 个排队请求；普通请求使用装配时配置的容量。普通请求占满其 HTTP worker 时，控制命令与恢复观察仍有各自的有界送达容量；慢恢复查询不会占用取消线程。

这项隔离覆盖 HTTP 请求送达。三类请求仍共享入口、认证及下游 authority/数据库依赖；Session 快照聚合、分页、材料、事件、模型正文和 Release 依赖扫描继续使用普通容量。入口过载而未进入 authority 时不制造接纳回执；连接断开不会自动重新派发、取消或重试已进入 authority 的业务操作。网关仍应设置 header、body、response 和连接限额，并为独立挂载的异常核验入口落实[处置容量](DURABLE_OPERATIONS.zh.md#22-在排空和过载期间保留处置入口)。

## 5. 将异常核验挂到企业正式入口

[原业务结果核验指南](DURABLE_OPERATIONS.zh.md)给出完整 HTTP、权限、凭证和界面合同。已有 Managed 服务直接借用其原执行能力：

```java
var service = ManagedAgentService.assemble(launch.domains(), launch.maximumDomains());
var operations = service.operations(
        trustedDomain, currentRunAndResourceAccess, originalVersionProofs, existingAudit);
existingHttpServer.createContext("/agent-operations",
        new DurableOperationsHttpHandler(
                operations, currentManagementIdentity,
                "/agent-operations", publicOrigin));
```

这里的 `trustedDomain` 来自应用配置，不来自浏览器。Spring、RPC 或已有 Servlet 层也可直接调用 `DurableAgentOperations`；无需为了接入再创建第二个 Host。默认 `ManagedServiceMain` 不会隐式开放管理核验路由，应用应明确挂载到既有企业入口。

`publicOrigin` 配置为该企业入口的 HTTP(S) origin，不带路径、查询、片段或用户凭据。入口按浏览器 origin 规则统一主机大小写并省略默认 80/443 端口；不同协议、主机或非默认端口仍是不同 origin，超出 1–65535 的显式端口在装配时拒绝。这使企业域名配置的等价写法不会误拒同源提交。

业务人员与运维人员的操作顺序是：从原业务记录定位 Run → 查看待处理事项 → 有权时检查原最终调用 → 填写处理理由/工单 → 查询原目标凭证并核验 → 分别查看原 Run 与业务处理结果。页面沿用企业登录，不要求用户填写或保存 token。

`READ_OPERATIONS` 只允许状态元数据；`INSPECT_RECOVERY_PAYLOAD` 允许原载荷检查；结果核验同时要求独立的 `RECONCILE_TOOL_RESULT`。这些权限都不能代替原 Run 和当前业务资源访问检查。

Timeline 和 ActiveWork 的 opaque cursor 绑定产生它的原 Run。将一个 Run 的 cursor 用于另一个 Run 会在查询 Store 前被拒绝；不能把游标当作可跨任务复用的页码或授权凭证。游标格式不符时重新从该 Run 的第一页读取，不回退解析旧格式。

原业务查询器通过可信、保留的 `PublishedRelease.binding()` 选择原适配器，再以原最终调用构造业务操作身份。不要把任意请求中的 digest 注册成可信版本，也不能用当前同名工具或新 business key 代替原操作。

## 6. 异常如何处理完

| 场景 | 正式入口的处理 | 必须保留的事实 |
| --- | --- | --- |
| 请求成功但 HTTP 响应丢失 | 查询原状态或重试同一 Run / Effect / review revision 的核验请求 | 不能因缺少响应推断未提交 |
| 目标返回明确业务拒绝 | 提交已知 Tool 结果，按原凭证显示业务拒绝 | Tool SUCCEEDED 不等于业务成功 |
| 目标凭证暂不可读、未知或冲突 | 保持未结清；先处理凭证来源、权限或冲突 | 不伪造失败、不重新执行 WRITE |
| 内部 STEP 缺少原 receipt 而保持 UNKNOWN | 检查原执行与材料证据；决定放弃时使用原 Turn 取消入口 | Tool 结果核验不替代内部 STEP 恢复，取消也不把 UNKNOWN 改写为已恢复或未执行 |
| 原 Run 已取消，旧操作结果晚到 | 记录原结果并结清原事项 | 原取消状态和结束时间保持 |
| 操作期间用户被撤权 | 当前入口拒绝继续披露/提交；已提交事实不被回滚 | 当前权限和已发生事实分别保留 |
| 核验响应丢失后，重试又因登录失效被拒绝 | 页面清除敏感内容，保留最初未确认请求；恢复权限后重试同一请求 | 本次 NOT_ATTEMPTED 不能消除前一次 UNKNOWN |
| 原版本实现不可用 | 找回原制品和查询器，再检查原事实 | 不回退 latest、不改旧材料摘要 |

如果目标业务没有可验证的原操作查询合同，基础设施不能替它创造真相。需要由业务侧补足凭证来源或按原业务处置流程完成处理；普通用户点击“确认成功”不能作为外部结果证据。可核实的已知结果最终仍由原 CF Effect resolution 接纳，原取消和原 Longo 采用决定各自保持。

## 6.1 通过统一工厂接入有回执的业务写

`ManagedApplicationFactory` / `ManagedApplications` 统一承接 `ReadTool` 与 `BusinessWrite` 描述。业务作者提供固定资源、精确业务操作及 `ManagedBusinessAdapter`；当前 `execute` 返回 `BusinessProof`。查询和执行沿同一原操作身份，但查询没有重新执行写入的权力。[Managed Campaign 示例](../../examples/campaign-publish-consumer/README.zh.md)展示现有 Java 业务、正式 Session HTTP、审批和原回执核验的连接方式。

可信的已知结果使用 `BusinessReceipt`（`cfa.business-receipt/1`）绑定目标资源、精确业务操作、业务知识与完整 ToolResult。`APPLIED`、`NOT_APPLIED`、`UNKNOWN` 与 handler 是否成功分别表达；不能从 ToolResult 的成功状态推导业务已经生效。业务回执身份不包含 Run、attempt、当前 actor 或观察时间，原 Run / Effect 的接纳与终止仍由 CF 保留。

参考 SQL 实现的 `executeReceipt` 在目标业务拥有的同一事务和资源锁内执行 mutation 并保存原回执；相同操作命中原回执后不重复 mutation。`queryReceipt` 只查原件：缺失保持 UNKNOWN，无 typed 原件保持 UNVERIFIABLE，矛盾为 OPERATION_CONFLICT。材料结构和摘要校验不证明来源，适配器必须通过原目标的可信查询合同取得事实。新运行时先持久保留可核验的原回执，再将引用加入原 CF 结果，不增加第二个 Effect authority。

审批的公开材料为 `PreparedBusinessView`（`cfa.prepared-business-view/1`）。正式 Java 和 TypeScript reader 校验原 Interaction、revision、目标、业务键、最终输入及材料摘要；显示材料的公开 digest 与批准所用的原 private prepared reference 各自保留。能够读取或解析审批材料本身不授予批准权。

## 7. 采用与发布路径

受控验证可先用 PREVIEW 装配，明确输出资格未评估。正式 Reviewed 路径使用示例 `ReviewedEnterpriseReadHost` 和 `RegisteredManagedExecutionHost.createReviewedWithOnlineReads`：原运行域、当前 ACTIVE 资格、实际 measured runtime、有序制品、原 Skill/发布与兼容/部署证据仍由既有门检查，业务资源 authority 可以按原在线合同独立绑定。

统一工厂和业务写适配合同不自动授予第三方 WRITE 的 Managed 发布资格。WRITE 仍须通过其实际目标的批准、原业务键、幂等/查询及恢复合同接入；[Campaign 独立消费者](../../examples/campaign-publish-consumer/README.zh.md)提供真实 PostgreSQL 条件发布和原回执恢复的有限例子。第一方 Refund / Workspace 保持各自材料合同。

生产评审应引用同一份制品、配置、源记录和场景结果。已有发布审批、监控与工单系统继续拥有其职责，不另建一个能自授资格的 Agent 管理台。发布资格按[发布门禁](RELEASE_CRITERIA.zh.md)及实际候选制品的验证证据认定，不另建评分或资格账本。

## 8. 维护成本与长期取舍

接入成本的主要节省来自复用现有身份、业务接口、原执行、公开客户端和正式操作入口。新增适配应集中在业务事实真正不同的地方：固定资源、真实权限、原版本、可查询的原业务凭证。它们无法由通用 SDK 安全推断。

实现上保留可替换的模型和业务 callback、可重用的 typed 合同，以及跨版本可定位的原事实；没有把某个模型、框架内部事件、企业账号库或临时网页状态提升成执行 authority。这样可以分别更新模型、前端和企业平台，同时明确哪些改变需要新 Release 与重新资格验证。

这是一组可检验的工程取舍，不是“已全面优于竞品”的结论。首次接入工时、业务任务完成率、故障平均处置时间、误拒率、同任务模型总成本和尾延迟，需要实际团队与真实业务持续测量；测试数量不替代这些指标。
