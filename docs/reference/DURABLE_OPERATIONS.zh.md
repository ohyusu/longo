# 原业务结果核验：接入与操作指南

[English](DURABLE_OPERATIONS.md) | 简体中文

当前入口为 Developer Preview。应用可以在自己的服务中挂载原 Run 查询、原 Tool 检查及结果核验；已有 CF Run/Effect、Longo 原调用和目标业务凭证继续拥有各自事实。它复用已装配的 `DurableAgentHost`，不创建新的执行域、worker 或恢复账本。

本入口处理的是“原操作的结果现在是否已经可核实”。它不接受客户端填写成功结果，不执行新的业务 WRITE，不把取消当作撤销已经发生的作用，也不为任意 WRITE 工具授予 Managed 资格。普通 Managed READ 应用和第一方 Refund/Workspace 的发布合同保持各自范围，见[能力矩阵](CAPABILITY_COMPOSITION.zh.md#5-host-配置)。

## 1. 接入前准备哪些原事实

| 应用已有责任 | 接入内容 | 不能代替它的东西 |
| --- | --- | --- |
| 原执行域 | 已装配的 `DomainKey` 与 `DurableAgentHost` | HTTP 请求中的任意 tenant/application/host 选择 |
| 当前身份 | `ManagementRequestAuthenticator` 从已验证凭据取得稳定 issuer/subject/kind 与当前权限 | 请求体中的 actor、浏览器输入或仅知道 Run UUID |
| Run 与资源权限 | `DurableAgentOperations.AccessPolicy` 分别检查原 Run、原最终 Tool 及业务资源 | 仅有全局管理角色或原 executor 凭据 |
| 原业务身份和查询 | `ProofResolver` 按原 `bindingDigest`、原最终调用与应用保留的业务身份返回只读查询 | 同名新 Tool、最新 Release、临时生成的新 business key |
| 审计出口 | `AuditSink` 写入应用现有的有界审计出口 | 第二份可自行裁定结果的恢复数据库 |

业务 key 由应用可信入口保留，独立于 Run、Turn、Effect 和 attempt。相同业务操作可能跨 Run 继续核验；不要把执行 ID 自动改造成永久业务幂等键。最终参数以原派发前保留的 `ToolInvocation` 为准，不能使用当前表单或新模型生成的参数。

对同库 SQL WRITE，`PostgresBusinessReceipts` 可以在同一连接、同一事务中提交目标变更和原回执。对远端 HTTP 或跨库操作，必须使用目标实际提供的原操作查询/凭证合同；本入口不会把它们升级成同库事务保证。Campaign 的[业务实现](../../examples/campaign-publish-consumer/src/main/java/example/campaign/CampaignTarget.java)与[独立运行说明](../../examples/campaign-publish-consumer/README.zh.md)提供一个有限、可运行的条件发布例子。

## 2. 挂载到已有服务

依赖公开 `longo-service` 及其配对依赖。当前快照按 [Service README](../../services/longo-service/README.zh.md) 的源码装配要求准备，不假设 Maven Central 已发布。SDK 和本适配器的编译目标可以为 Java 17；Managed 发布与具体产品的实际 JVM 门禁仍按[运行条件](CAPABILITY_COMPOSITION.zh.md#5-host-配置)执行，不能由编译成功推导资格。

已经使用 `ManagedAgentService` 注册应用时，在可信启动装配中调用 `service.operations(originalDomain, currentAccess, originalProofs, existingAudit)`，再把返回值交给 `DurableOperationsHttpHandler`。`originalDomain` 必须来自服务的原注册表，不能由 HTTP 请求任意选择。这个入口借用该应用原有的 operator/recovery，每次 Run 或资源授权前后同时复查服务状态；已有事实的核验在 drain 期间仍可用，关闭或失败后拒绝访问。它不接管应用、数据库或 HTTP Server 的生命周期。

下面是直接持有原 `DurableAgentHost` 时的完整应用侧挂载类。调用方传入自己的现有 HTTP Server、原 Host、当前身份/资源策略和审计出口：

```java
package example.operations;

import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.http.ManagementRequestAuthenticator;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.operations.DurableAgentOperations;
import io.github.ohyusu.longo.service.operations.DurableOperationsHttpHandler;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpServer;
import java.net.URI;

public final class MountOperations {
    private MountOperations() {}

    public static HttpContext mount(
            HttpServer enterpriseServer,
            String mountPath,
            URI publicOrigin,
            DomainKey originalDomain,
            DurableAgentHost originalHost,
            ManagementRequestAuthenticator currentIdentity,
            DurableAgentOperations.AccessPolicy currentAccess,
            DurableAgentOperations.ProofResolver originalProofs,
            DurableAgentOperations.AuditSink existingAudit) {
        var operations = new DurableAgentOperations(
                originalDomain, originalHost, currentAccess, originalProofs, existingAudit);
        var handler = new DurableOperationsHttpHandler(
                operations, currentIdentity, mountPath, publicOrigin);
        return enterpriseServer.createContext(mountPath, handler);
    }
}
```

调用前由应用配置有界 HTTP executor；网关负责连接、header/body/response 时限。adapter 自身不创建线程池、不启动/停止 server、不关闭借用的 Host。按现有服务生命周期关闭 worker、HTTP 和其他资源，不能因页面关闭发送新的业务取消。

`mountPath` 使用完整路径，例如 `/agent-operations`，不带尾斜线；`publicOrigin` 使用外部可见的精确 origin，例如 `https://operations.example.com`，不带 path、query 或 fragment。保留原路径和同源关系，避免反向代理重写后让请求进入其他域。

页面位于 `/agent-operations/`。浏览器只使用企业现有登录会话；网关验证会话后，为后端请求提供已验证的 Bearer 凭据。网关必须隔离直接访问，并覆盖来自客户端的同名认证头。页面不接收、保存或要求用户填写 token。直接 API 客户端可使用应用现有管理认证方式提供 Bearer 凭据。不要在 URL、代码仓库、诊断日志或示例结果中记录真实凭据。

适配器提供 no-store、禁止嵌入与受限 CSP，不启用跨域请求。网关的认证、TLS、连接和资源保护仍是部署责任；示例的 loopback 身份夹具不构成 SSO 实现。

### 2.1 复用已装配的 Managed 服务

已有 `ManagedAgentService` 时，使用 `service.operations(trustedDomain, currentAccess, originalProofs, existingAudit)` 取得原域的核验入口，再按上例挂载 `DurableOperationsHttpHandler`。它借用该域既有 application 的 operator/recovery，并复核服务生命周期；不要求应用自行取得内部 Host，不创建另一个执行者。关闭服务之后该借用入口拒绝调用。

`trustedDomain` 必须来自可信装配；原查询器只认应用预先保留的 `PublishedRelease.binding()` 与对应原适配器。不要根据 inspection 返回的未知 digest 动态创建可信映射。装配示例及已有企业体系的责任见[企业接入指南](ENTERPRISE_ADOPTION.zh.md)。默认 `ManagedServiceMain` 不会自动开放该路由；应用应明确选定现有企业登录、网关和资源权限入口。

### 2.2 在排空和过载期间保留处置入口

部署方应在现有企业网关和有界 HTTP executor 中，为核验页面、静态资源及第 4 节的全部 API 保留有限的并发、队列和响应预算。按精确 `mountPath` 和完整路由表统一配置，确保页面加载后仍能查询、检查和核验原事项。该独立挂载的 `DurableOperationsHttpHandler` 不拥有 executor，第一方 `SessionHttpServer` 的请求分池不会自动覆盖这里；接入时复用企业现有管理流量的容量策略，并验证实际分配。

`ManagedAgentService.readiness().ready()` 只在 `RUNNING` 且各原应用健康时为真。新业务停止接纳时，网关应分别判断原事实处置入口：后端在 `DRAINING` / `DRAINED` 仍允许有当前权限的核验，在 `CLOSED` / `FAILED` 拒绝访问。保留处置路由仍须执行原认证、资源授权、连接和请求限额；网关配置不能把所有 `ready=false` 状态视为可执行核验。

部署验证应覆盖以下实际场景；这些是接入方待执行的验证，不代表本文已经验证企业网关、SSO 或数据库容量：

| 场景 | 需要观察的结果 |
| --- | --- |
| 普通业务容量已用满 | 已登录操作者仍能加载核验页面，并通过同一正式入口读取原 Run、检查原 Tool 和核验原结果；处置容量本身仍有界 |
| 服务进入 `DRAINING` / `DRAINED` | 新业务被拒绝，原事实核验在当前权限下可达；服务关闭或失败后遵守后端拒绝 |
| 控制或核验响应丢失、随后权限失效 | 保留原请求的不确定性，恢复入口不绕过认证；恢复权限后观察原状态或明确重试同一原请求 |

## 3. 实现原业务凭证查询

`ProofResolver.resolve(domain, original)` 收到原域与 `ToolInspection`，后者包含原部署 binding digest 和最终调用。实现应按以下顺序完成：

1. 根据可信的原应用记录定位原业务 scope、resource key、business key 和目标查询合同。
2. 确认该查询器属于 `original.bindingDigest()`。原版本不可用时返回不可用，不选择同名新版本作为回退。
3. 以原最终调用构造 `BusinessOperation.of(scope, resourceKey, businessKey, original.invocation())`。
4. 返回 `BoundProofQuery`，其中的 query 只查询目标上该原操作的现有凭证，按适配器合同约束实际 I/O，不派发、不重试、不取消业务操作。查询后保留 Longo 原证据材料与再次写入目标业务是不同步骤，正式 Managed 查询器的边界见下一节。

`DurableAgentOperations` 会再次核对 binding digest、operation 的最终调用绑定和查询所得 proof 的 operation 身份。它无法替应用证明凭证真实：目标适配器必须验证响应来源、原 key、资源、最终意图与结果。构造 `BusinessProof.result(...)` 本身不是认证。

`UNKNOWN`、`UNVERIFIABLE`、`OPERATION_CONFLICT` 和其他非 `OPERATION_RESULT` 分类均不提交结果。查不到回执、查询异常、超时、凭证缺失都不能作为“未执行”证明。即使得到整项未执行证明，该核验入口也不授权重新派发；新的业务动作需经过自己的当前接纳、批准和权限合同。

已有真实例子的装配见 [CampaignOperations](../../examples/campaign-publish-consumer/src/main/java/example/campaign/CampaignOperations.java)。它用原配置、原 binding、原调用和目标回执组合接口；其中 loopback 认证、可切换 proof 和故障控制是验收夹具，不能直接作为生产身份服务。

### 3.1 使用已注册 Managed 业务的原查询器

原应用已经通过 `ManagedApplications.businessAssembly(...)` 装配业务 Host 时，可直接从该原 assembly 取得 proof resolver：

```java
import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.time.Duration;

var originalProofs = ManagedApplications.businessProofs(
        originalAssembly, Duration.ofSeconds(10));
var operations = service.operations(
        trustedDomain, currentAccess, originalProofs, existingAudit);
```

`originalAssembly` 和 `trustedDomain` 均来自可信启动注册；`currentAccess` 与 `existingAudit` 仍由应用提供。该工厂按原部署、原适配器、原批准 preparation 和原最终调用查询，不由 HTTP 请求创建映射，也不回退到最新版本。[ManagedCampaignConsumer](../../examples/campaign-publish-consumer/src/main/java/example/campaign/ManagedCampaignConsumer.java) 已使用这条装配路径；它与上一例的自定义 resolver 是两个现有接入方式。

这里的“只读”指不派发或修改目标业务。正式查询器拿到经验证的永久 typed receipt 后，会先将原回执及其规范 Tool 结果保留为 Longo 的不可变材料，再返回带引用的证明。材料保留还不等于结果已确认、Agent 已采用或获得新派发权限。`DurableAgentOperations` 在查询返回后继续复查当前管理与资源权限；后来撤权、审计失败或响应丢失，都不能回滚已经保留的原事实。具体实现见 [ManagedApplications](../../services/longo-service/src/main/java/io/github/ohyusu/longo/service/application/ManagedApplications.java) 与 [PostgresManagedBusinessRuntime](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresManagedBusinessRuntime.java)。

传入的 `Duration` 必须大于零且不超过一分钟。它表示目标查询请求的期限，在返回的 query 实际执行时开始计算；这个同步桥不会中断适配器线程，也不提供整个 HTTP 调用的硬性总时限。各阶段分别需要实际 I/O 约束：

| 阶段 | 时限责任 |
| --- | --- |
| 查找原部署、preparation 与批准材料 | 发生在目标 query 开始之前，遵守原数据源的连接获取和 SQL 时限 |
| 查询目标永久凭证 | 本次目标查询的 deadline 传给可信适配器；适配器与 Host 负责有限的连接获取、网络和语句等待 |
| 保留 Longo 原回执材料 | 不由目标查询的 `Duration` 包住，继续遵守自身数据源时限 |
| HTTP 请求与正文交付 | 网关、服务 executor 与页面各有观察预算；页面的 30 秒见第 5 节 |

因此，示例的 `Duration.ofSeconds(10)` 不能解释为“从 HTTP 请求开始到响应交付最多十秒”。JDBC `setQueryTimeout` 约束语句执行，pgJDBC 的连接、读取和取消信号时限也分别作用于不同 I/O；它们不会自动合成整个业务流程的期限。接入方需按实际适配器配置和验证各阶段上限。已经发生的原操作或已保留的证明不会因观察超时而变成“未执行”。相关接口语义见 [Java 21 Statement](https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Statement.html) 和 [pgJDBC 连接参数](https://jdbc.postgresql.org/documentation/use/)。

## 4. 权限与协议

| 入口 | 当前权限与作用 |
| --- | --- |
| 页面及静态资源 | `READ_OPERATIONS`；页面入口本身也需认证 |
| 运行状态、ActiveWork、Timeline | `READ_OPERATIONS` 加原 Run 权限；不返回 Tool 输入/结果载荷 |
| 原 Tool inspection | `INSPECT_RECOVERY_PAYLOAD` 加原 Run 和资源权限 |
| 原 Tool reconcile | `RECONCILE_TOOL_RESULT` 与独立的 `INSPECT_RECOVERY_PAYLOAD`，加原 Run 和资源权限 |

凭据每次操作重新认证；长 I/O 后、返回载荷前和结果提交边界再次核对原稳定身份与当前权限。凭据轮换可以保留同一稳定 actor；凭据映射到另一 actor 后不得借用原请求的权限。外部身份服务和业务提交不处于一个事务中：提交之后撤权或响应丢失不会撤销已经提交的事实。

相对 `mountPath` 的协议：

| 方法与路径 | 请求内容 |
| --- | --- |
| `GET /v1/runs/{runId}` | 无 body；读取原 Run |
| `POST /v1/runs/{runId}/work` | `{}` 或原 cursor / limit；读取有界 ActiveWork 页 |
| `POST /v1/runs/{runId}/timeline` | `{}` 或原 cursor / limit；读取固定快照 Timeline 页 |
| `GET /v1/runs/{runId}/tools/{effectRef}/inspection` | 无 body；读取原最终 Tool 与 binding |
| `POST /v1/runs/{runId}/tools/{effectRef}/reconcile` | 原 review revision、处理理由及可选审计关联 |

`effectRef` 是 ActiveWork 响应提供的 URL-safe 引用。直接客户端也可对原 effectId 的 UTF-8 字节执行无 padding Base64URL；服务会解码并校验规范原 Effect 身份。不要使用 Tool name、Run ID 或可变序号代替该引用。

所有 POST 使用 `Content-Type: application/json` 与 `X-CFA-Operations: 1`。计数、revision、sequence、limit 均使用规范十进制字符串，避免 JavaScript number 舍入。请求上限 16,384 bytes，响应上限 4 MiB；页大小默认 50、最大 200。未知字段、重复 JSON 字段、不规范数值、路径编码和带 query 的路径会被拒绝。

核验请求例子：

```json
{
  "expectedReviewRevision": "9",
  "reason": "核实原发布操作的目标回执",
  "auditContextId": "incident-27"
}
```

reason 为必填有界文本，不包含控制字符；auditContextId 为可选有界关联标识。body 不接受 actor、result、proof、business key、binding override 或 continuation。服务从认证上下文取得审计 actor，从原查询器取得业务结果，从既有 Longo/CF 链路生成并裁决 continuation。

## 5. 操作步骤与结果解释

1. 从业务关联记录取得原 Run ID，在页面查找运行。
2. 读取待处理记录。仅在确有原 Tool 待核验事项时进入“核验凭证”；状态查看权限并不授予载荷读取权限。
3. 必要时使用“查看原调用”核对最终参数和原部署 binding，填写处理理由及审计关联。
4. 提交核验后，服务查询原目标凭证。已知结果进入原 Longo 观察与 CF Effect resolution；不启动新的目标写入。
5. 根据响应和原 Run/业务凭证分别判断，不把任一单个状态当成全部成功。

| 观察 | 含义与下一步 |
| --- | --- |
| `resultSubmitted=false` | 目标证明不足或冲突，原事实仍未结清；先恢复原凭证来源/材料/权限 |
| `resultSubmitted=true` | 原结果提交返回；不等于 Agent 已采用，也不等于业务一定成功 |
| `toolOutcome=SUCCEEDED` | Tool 合同返回已知结果；该结果仍可能是业务 `REJECTED`，须按原领域合同解释 |
| 原 Run 为 `CANCELLED` | 取消事实保持；结清晚到原结果不会重新打开该 Run |
| HTTP `reconciliationOutcome=UNKNOWN` 或连接断开 | 不能证明未提交；观察原状态，或重试同一原 Effect/review revision 与核验请求 |
| HTTP `reconciliationOutcome=NOT_ATTEMPTED` | 本次调用尚未进入核验；不代表该原业务操作从未发生 |
| HTTP 成功正文缺少字段、类型或组合不合法、指向另一 Run，或失败正文不符合错误协议 | 本次响应不能确认核验结果；页面保留 `UNKNOWN` 与同一原请求 |

提交后的重复查询/响应恢复无需原 Effect 仍在 ActiveWork 中。已完成事项可能从该页消失，不能据此换 key 或重新执行业务 WRITE。保留原核验请求的 occurrence、review revision、reason 和审计关联；若得到原 revision 冲突，先检查当前原事实，再由有权操作者决定下一步，不盲目更换 revision 以覆盖冲突。

页面在更新核验状态前，核对成功正文的布尔 `resultSubmitted`、`proofKind`、`toolOutcome`、原请求的 Run ID 与合法 Run 状态，并检查字段之间的组合。HTTP 200 或能解析成 JSON 都不单独构成确认；例如空对象或字符串 `"false"` 不会被当成合法结果。失败响应也须符合错误协议，才能接受本次 `NOT_ATTEMPTED`；仅出现这个字符串不足以消除不确定性。401/403 仍按 HTTP 状态清除已披露正文。

页面从发出请求到读完响应正文共等待 30 秒。如果同源核验请求在收到响应头前断开，页面会在剩余时间内向同一地址重发一次原请求，保留其正文和审计关联。再次断开、收到重定向、响应正文读取失败或等待超时时，页面保留原请求及 `UNKNOWN`。操作者可以查看当前状态，或明确重试同一核验请求。观察超时不会取消业务操作，也不能证明 `NOT_ATTEMPTED`。

页面在当前打开期间保留同一重试命令，并在独立处理记录中标明原 Run 与 Effect；查看其他运行不会覆盖尚未确认的请求。第一次响应丢失后，后续重试的 NOT_ATTEMPTED 或暂不可读证明不能消除此前 UNKNOWN，只有原结果提交得到确认才解除该不确定性。401/403 会清除已披露正文，同时保留尚未确认的原请求以便恢复权限后处理。页面不是持久恢复 authority；关闭/重载后应从业务关联记录与原运行重新定位事项。Session 取消入口和这里的事实核验是不同操作；本入口不增加 pause/resume/cancel 命令。

## 6. 采用与验证边界

这条路径需要五组已存在的应用能力：原 Host、当前身份、原资源授权、版本化只读 proof resolver、现有审计出口。文档中的挂载类只装配这些能力，没有新增通用业务 WRITE 类型，也没有复制原执行状态。是否降低首次接入成本，仍需未参与内核开发的实际应用作者和真实业务测量；受控示例运行成功不能代替人类采用数据。

长期回归位于：

- [DurableAgentOperationsTest](../../services/longo-service/src/test/java/io/github/ohyusu/longo/service/operations/DurableAgentOperationsTest.java)：原身份、授权、原版本、结果分类和提交边界。
- [DurableOperationsHttpHandlerTest](../../services/longo-service/src/test/java/io/github/ohyusu/longo/service/operations/DurableOperationsHttpHandlerTest.java)：真实 loopback HTTP 的认证/权限、原命令重试、丢响应与迟到撤权；native/proof 是受控记录协作者，不冒充真实数据库。
- [Operations 页面响应回归](../../scripts/operations-response.test.mjs)：Node 内置测试直接加载正式页面脚本和 HTML，以最小 DOM 与 fetch 替身驱动事件，覆盖异常正文、原请求保留及合法响应；它验证页面知识状态，不代替真实浏览器、网关或数据库验收。现有 CI 的 Node 任务包含该门禁，也可在仓库根执行 `node --test scripts/operations-response.test.mjs`。
- [Campaign 独立消费者](../../examples/campaign-publish-consumer/README.zh.md)：真实 PostgreSQL 目标与原 receipt；具体成功分母、模式、制品与限制以对应原始执行记录为准。

在已准备配对 CF 制品的显式 Maven repository 上，可运行既有 Service 测试模块：

```bash
./mvnw -B -ntp -Pcompileflow-durable -pl :longo-service -am \
  -Dmaven.repo.local="$LONGO_M2" \
  -Dtest=DurableAgentOperationsTest,DurableOperationsHttpHandlerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

先将 `LONGO_M2` 设置为实际已准备的 repository；该命令不会替代原制品/源码一致性检查。定向 HTTP 合同回归、真实业务 SQL 恢复、企业网关/SSO 部署和正式资格是分别验证的范围。当前发布和生产状态仍以项目原资格账本为准。
