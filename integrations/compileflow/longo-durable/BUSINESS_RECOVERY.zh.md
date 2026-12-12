# 业务操作如何安全恢复

[English](BUSINESS_RECOVERY.md) | 简体中文

假设工具发出了一笔退款请求，但没有收到响应。重新运行 Agent 并不能告诉你退款是否已经发生，只有实际业务系统能证明这个结果。CompileFlow 标识 Run 和 Effect，并管理其执行及恢复；租约或 Run ID 不是跨 Run 的业务幂等键。

可选的 `business` 包提供这类场景的适配器，但不会为已有工具绑定自动增加恢复保证。普通 Agent、既有 Durable 工具绑定及本地编码流程不必使用它们。

## 明确选择恢复契约

根据目标业务系统实际提供的保证选择绑定：

| 目标能力 | 绑定 | 恢复方式 |
|---|---|---|
| 可重复读取 | `BusinessToolBindings.readOnly` | 按配置重试读取；不同时间的读结果不一定相同 |
| 永久回执或条件版本 | `permanentReceipt` | 目标原子提交业务变更及回执，使用原键返回原结果 |
| 可查询的远端操作 | `queryable` | 查询原操作或句柄；404、记录过期、单次尝试失败仍为 UNKNOWN |
| 无可靠结果证明 | `manual` | 人工核实原结果，不自动重发写入 |
| 有限幂等保留期 | `finiteWindow` | 固定首次截止时间，到期禁止新派发；不保证永久去重 |

`BusinessOperation` 将已认证的业务范围、目标资源、稳定业务键、工具名称、输入类型及原始输入通过带长度前缀的摘要绑定，刻意不包含 Run ID。业务键及资源由应用根据可信业务规则确定，不能由模型自行授权。JSON 属性顺序变化会改变原始输入，可能导致冲突。如果应用需要规范化输入，应在准入前固定规则。

`BusinessApproval` 授权的是最终操作。参数、资源或业务键变化时需要重新审批，派发前还要检查当前权限。授权由可信策略代码提供，不是客户端可以自行构造的授权令牌。请求已经发出后，可能在撤权之后才抵达目标；要实现原子撤权，需要目标业务网关配合。

## PostgreSQL 目标参考

在目标业务数据库中显式安装 `db/longo-business/postgres` 下的迁移，并使用独立 Flyway 迁移历史。CompileFlow 和 Longo 默认迁移不会创建这些业务表。

`PostgresBusinessReceipts.execute(operation, connection -> ...)` 在提供的事务连接上执行有上限的业务 SQL。回调不能访问网络或 CompileFlow，也不能自行提交、回滚或关闭连接。业务变更与原回执一同提交。提交确认丢失时，使用同一操作查询或重试。同一业务键下不同意图构成冲突。回执需要覆盖业务键可重放的整个期间；适配器不自动清理它们。

对于无法纳入本地事务的远端写入，首次派发前调用 `registerExternal`。只有第一次返回 true 才允许发送原请求，后续尝试必须查询原操作。结果未知或存在冲突时，阻止同一资源的新写入；读取及无关资源的操作仍可继续。本地缺少回执不能证明远端未执行。

互相矛盾的可信终局证明会分别保存，不覆盖最早的规范回执。`query` 返回 OPERATION_CONFLICT，`canonicalReceipt` 仅供审计使用。绑定先核对证明与原操作是否一致，再调用冲突处理函数。可信宿主可通过 `BusinessToolBindings.failRunOnConflict(store)` 向 CompileFlow 请求停止；已经封存的 Run 不会重开。业务服务必须自行处理冲突，适配器不会自动清除冲突或编造撤销结果。

有限幂等窗口采用数据库首次保存的截止时间，重启或配置修改都不能延长它。已经发出或获得许可后暂停的请求，仍可能在目标清理去重记录之后到达。例如，[Stripe 幂等请求说明](https://docs.stripe.com/api/idempotent_requests)明确有记录保留策略。需要更强保证时，应选择永久回执或条件更新。

### 原证据和目标事务的提交持久性

每个事务负责自己的记录持久性。另一个数据库中稍后的 CompileFlow 提交，不能代替业务库或证据库的 WAL 刷盘。

`PostgresBusinessReceipts`、`PostgresDurableEvidenceStore` 自有的 `put`/`confirm` 写入，以及 `PostgresRefundAuthority` 在事务主体执行前保证本机 WAL 刷盘。仅将继承的 `synchronous_commit=off` 在当前事务内提升为 `on`，保留已经等待本机 WAL 刷盘的 `local`、`remote_write`、`on` 和 `remote_apply`，不改变部署选择的备机等待方式。普通读取不改变连接设置。

自有证据写入在同一个 READ COMMITTED 事务中保存并核对原字节，归还连接前恢复借用的隔离级别。`confirmSelected` 参与原 Managed 来源事务，不另开事务。退款目标遵循自己的授权检查、操作标识及订单锁，不调用 CompileFlow，也不改变原 UNCONFIRMED 恢复协议。

无法设置所需事务条件时，不执行目标变更，也不确认保存成功。如果提交确认丢失，查询原回执；之后一次成功回滚不能证明此前的提交失败。数据库的 `fsync`、`full_page_writes`、备机配置、存储及故障切换由部署负责。

`PostgresEvidenceCommitDurabilityTest` 在真实 PostgreSQL 上验证原字节、回执写入、提交设置、连接恢复、配置失败及提交后确认丢失。`TargetOnlyPostgresRefundAuthorityTest` 使用已核验的测试输入检查真实退款事务及回执。这些测试不能代替备机可见性、故障切换或完整 Managed 审批流程验证。

## 原写入已发生、响应丢失后的公共核验入口

业务回执证明操作结果。Longo 核对回执是否属于原工具调用，准备对应执行结果。CompileFlow 根据原 Effect 的版本及 Run 状态决定能否继续执行。三者分别记录不同事实。

Longo 在派发前保存 `tool:request` 索引。宿主重启后，`host.recovery().toolInvocation(runId, effectId)` 读取原工具及已批准输入。回调不能提供替换帧、续接状态、业务键或重新执行指令。如果原索引、部署或证据不可用，应停止，而不是根据当前配置重构一份近似请求。

以下适配器读取原业务回执，再通过公共恢复 API 提交。调用前，认证操作者并检查原 Run 和资源的权限。三个业务标识值必须来自首次派发时的可信规则；通过 `host.operator().listActiveWork(...)` 获取当前的 `ActiveEffect`。

```java
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolResultResolution;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRun;

final class VerifiedBusinessRecovery {
    static ProcessRun settle(
            DurableAgentHost host, PostgresBusinessReceipts business,
            RunId runId, ActiveEffect effect,
            String authenticatedScope, String originalResource, String originalBusinessKey,
            AuditPrincipal authenticatedActor, String auditContextId) {
        var original = host.recovery().toolInvocation(runId, effect.effectId());
        var operation = BusinessOperation.of(
                authenticatedScope, originalResource, originalBusinessKey, original);
        var proof = business.query(operation);
        if (!proof.operation().equals(operation)
                || proof.kind() != BusinessProof.Kind.OPERATION_RESULT) {
            throw new IllegalStateException("Original business result is not established");
        }
        return host.recovery().confirmToolResult(new ToolResultResolution(
                original, effect.effectId(), effect.reviewRevision(),
                proof.result().orElseThrow(), authenticatedActor,
                "Queried the original business receipt", auditContextId));
    }
}
```

远端查询或人工核实也可以生成 `ToolResultResolution`，但应用需先验证证据来源并核对原操作。一次 HTTP 失败、查不到记录、幂等键过期或 UNKNOWN 都不能证明原操作结果。有冲突的回执也不是无争议结果。已确认的工具失败同样属于明确结果；CompileFlow 的 CONFIRM_SUCCEEDED 表示核验得到 Effect 结果，不代表业务成功。

### 重试、取消与撤权的准确保证

- 保存原观察后、选择新结果前，Longo 重新读取 Run。已停止或正在取消的 Run 保留观察记录，但不选择新结果用于执行。
- 来源选择与取消不在同一事务中。并发停止可能发生在来源准备之后；CompileFlow 仍保留终态或取消状态，不推进或恢复已结束的 Run。准备结果不等于 Agent 已接纳结果。
- 相同核验结果复用原观察及选择，不同结果不能覆盖原观察。如果保存证据后发生原生版本冲突，重新读取原 Effect，并使用相同证据重试，而不是再发一次业务写入。
- 新派发已到期或撤权，不能否定已经发生的事实。恢复接口不会派发工具；检查和核验仍需当前权限，后续执行也遵循各自的权限检查。
- 保留原业务回执、部署及证据，尤其是 `tool:request` 引用的 `ToolRecoveryRequest.input.frameRef`。清理时必须保留这些材料。目前没有自动清理这类记录的协议。

`BusinessToolRecoveryConformanceTest` 在编译及解释执行方式下提交真实业务 SQL、丢失响应、重建宿主、禁用新写入，并通过公共恢复 API 确认原结果。它还测试保存观察后发生的取消和版本冲突、使用新版本及原证据重试、不重复写入、不恢复终态。它使用底层 PREVIEW 宿主，不测试 Managed Release 撤权，也不证明 Managed 来源选择和取消具有全局原子性。

## 可运行企业示例与回归

`EnterpriseBusinessWorkflowConformanceTest` 在真实 PostgreSQL 上分别用编译及解释方式执行退款与活动发布。方案提出、评估、执行都是普通工具调用，进入已接纳的会话记录并消耗工具预算。第二个 Run 使用同一业务操作时，读取原回执而不再修改业务数据。预算耗尽时，不派发执行工具。

运行此测试类时，将 `LONGO_DURABLE_TEST_URL` 指向专用测试实例，并为测试角色授予 CREATEDB。每个参数化场景创建并删除自己的数据库；该场景的多个 Run 和恢复宿主使用同一数据库。

`BusinessAdapterConformanceTest` 覆盖跨 Run 并发业务键、意图冲突、回滚、真实提交确认丢失、未决资源阻断、固定截止时间、证明分类、最终参数审批及撤权。缺少专用数据库 URL 时被跳过的用例不能算通过。

### 独立条件发布应用

[活动发布示例](../../../examples/campaign-publish-consumer/README.zh.md)是独立 Maven 应用，包含打包后的主类、真实业务 SQL 及测试。它将可信范围、资源、业务键及最终输入绑定到原配置和部署标识，使用原生 Wait 审批。目标版本、内容摘要、一次活动发布及回执在同一事务提交。

跨 Run 业务去重与原 Run/Effect 的结果核验分别验证。Run ID 不能代替业务键。验证器覆盖原提交确认丢失后的新 JVM 恢复、原业务键上的意图冲突及原证据暂时不可读。SQL 失败或结果未知不能当作已知业务拒绝。

示例使用嵌入式底层 Durable PREVIEW 宿主及 `DurableAgentPublication.NONE`，不是 Managed Session 部署。应用负责认证及授权审批者。已发出请求的撤权窗口、外部证据冲突及实际部署的验证要求仍然适用。
