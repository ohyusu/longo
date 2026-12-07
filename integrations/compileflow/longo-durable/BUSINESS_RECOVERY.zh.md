# 业务恢复适配

[English](BUSINESS_RECOVERY.md) | 简体中文

业务是否发生由实际业务服务证明。CF 的 Effect identity、租约与 RunId 只标识执行，不是跨 Run 业务幂等键。`business` 包是可选的应用适配参考；普通 Agent、既有 Durable Tool binding 和本地 Coding 产品合同继续有效。

## 明确选择恢复合同

| 目标能力 | 装配 | 恢复承诺 |
| --- | --- | --- |
| 可重复查询 | `BusinessToolBindings.readOnly` | 重试读取；不同时间的读结果不构成互斥业务证明 |
| 永久业务 receipt / 条件版本 | `permanentReceipt` | 目标原子保存业务变更和 receipt，原 key 返回原结果 |
| 可查询远程操作 | `queryable` | 查询冻结 operation/handle；404、过期、单 attempt 失败保持 UNKNOWN |
| 无可靠恢复证明 | `manual` | 未知结果进入人工核实，不自动重发写入 |
| 有限供应商幂等窗口 | `finiteWindow` | 持久固定首次窗口，到期拒绝新派发；不声称永久去重 |

`BusinessOperation` 绑定可信 scope、业务资源、业务 key 和最终工具名/输入的长度分帧摘要，刻意不使用 RunId。scope 必须来自已认证 Host；业务 key 和 resource 关联规则来自业务域，不能由模型自行授权。当前采用精确输入字节身份，JSON 属性顺序等差异会产生冲突；规范化策略须在应用准入层固定。

`BusinessApproval` 是可信策略层生成的最终操作授权：参数、资源或 key 变化需要重新审批；派发前仍检查当前授权。它不是客户端可自行构造的签名令牌。检查之后已交给网络的请求仍存在撤权窗口；强原子撤权需要目标业务网关共同执行。

## PostgreSQL 目标参考

`PostgresBusinessReceipts` 使用独立的 `db/longo-business/postgres` migration。显式安装在业务目标数据库，使用自己的 Flyway history。CF 和 Agent 的默认迁移不会安装这些业务表。

`execute(operation, connection -> ...)` 仅允许同一连接上的有界业务 SQL。回调不能访问网络或 CF，不能自行 commit、rollback、close；业务变更与 receipt 一起提交。事务 ACK 丢失后使用原 operation 查询/重试。相同业务 key 的不同意图冲突，原成功结果不可覆盖。receipt 的保留期必须覆盖业务 key 的可重放期；没有自动过期任务。

非事务远端写使用 `registerExternal` 先记未知原操作。只有第一次返回 true 才可首次派发，其余调用必须查原操作。未知及可信冲突阻断同一业务 resource 的新写，查询和无关业务可继续。查询缺少 receipt 只能证明本地没有证据，不能证明远端未执行。

可信的互斥终局证明单独追加保存。冲突不改最早 canonical receipt；`query` 返回 OPERATION_CONFLICT，`canonicalReceipt` 只供审计，不能代替当前风险检查。工厂在校验完整 operation 后调用显式 conflict handler；可信 Host 可使用 `BusinessToolBindings.failRunOnConflict(store)` 接入 CF 的原 first-stop authority。已封口 Run 不会重开。外部业务裁决需要业务服务明确处理；此参考实现不会自动清除冲突或伪造撤销事实。

有限窗口使用数据库首次写入的 deadline，重试、重启、配置变更都不能延长它。窗口检查无法撤销已经持有许可但暂停的远程请求；若它在供应商删除去重记录后才抵达，仍可能重复。Stripe 的官方合同也明确幂等记录可按其保留策略清理：[Idempotent requests](https://docs.stripe.com/api/idempotent_requests)。需要更强保证时使用目标永久 receipt 或条件版本，不能用 CF lease 补造该保证。

### 原证据和目标事务的提交持久性

业务 receipt 与 Agent evidence 各自对自己的数据库提交负责。`PostgresBusinessReceipts` 的原意图登记和结果保存、`PostgresDurableEvidenceStore` 自有的 `put` / `confirm` 写入，以及 `PostgresRefundAuthority` 的目标事务，在执行事务主体前建立本机 WAL 持久性下限：仅将继承的 `synchronous_commit=off` 事务局部提升为 `on`，其余 `local`、`remote_write`、`on`、`remote_apply` 均保留。所有非 `off` 模式都会等待本机 WAL 刷盘；部署选择的备机等待语义保持原样。不能依靠另一个数据库稍后的 CF checkpoint 替这些事实提供持久化保证。原材料与 receipt 的普通读取保持借入连接的会话配置；事务提交或回滚后，事务局部设置自动退出。

Evidence 的自有写入在同一事务内保存并核对原字节，使用 READ COMMITTED，并在归还连接前恢复借入的隔离级别。`confirmSelected` 仍参与原 Managed 来源事务，由既有 CF admission 提交边界提供相同持久性要求；它不另开事务、不重新领取执行权。退款目标仍按自己的 guard、业务身份、订单锁顺序提交，不调用 CF，也不改变原 `UNCONFIRMED` 恢复协议。

无法建立上述事务设置时，不执行目标 mutation 或确认 evidence 写入成功。提交 ACK 丢失仍按原 receipt identity 查询，不能把后续成功 rollback 当成未提交证明。底层 `fsync`、`full_page_writes`、同步备机、可靠存储和故障切换由部署保证；保留 `remote_apply` 的单机回归只证明没有降低配置，不证明备机可见性或跨节点故障恢复。

`PostgresEvidenceCommitDurabilityTest` 在真实 PostgreSQL 中检查原字节与 receipt 写入、提交点设置、连接状态恢复、配置失败及真实 commit 后 ACK 丢失。`TargetOnlyPostgresRefundAuthorityTest` 的提交持久性用例检查实际目标退款 mutation 与原 receipt，但使用合成的已核验输入，仅证明目标事务边界，不证明完整 Managed Session 审批或资格流程。

## 原写入已发生、响应丢失后的公共核验入口

业务 receipt、Agent 结果准备和 CF 运行终态回答三个不同的问题。实际业务系统证明“有没有发生”；Longo 校验它属于原来的最终工具调用，保存观察并准备同一因果结果；CF 的原 Effect revision 与终止权威决定能否继续运行。新的 `DurableAgentHost.recovery()` 只把可信核验结果降低到既有 CF operator 协议，不增加调度器、回调账本或第二个成功状态。

原生 Tool 首次派发前会在现有 evidence store 保存不可替换的 `tool:request` 索引。重建 Host 后，`toolInvocation(runId, effectId)` 返回当时冻结的最终工具名、输入和身份，包括批准后的参数。回调不能提交自己的 continuation、frame、业务 key 或“重新执行”指令。缺少原索引、原部署或 evidence 时明确失败，不能按当前配置重建一个近似请求。

下面是完整的公共 API 适配方法。调用前由应用完成操作者认证、原 Run 和业务资源授权；三个业务身份字符串必须按首次派发时的可信规则恢复，不能直接采用回调提供的值。传入从 `host.operator().listActiveWork(...)` 最新读取的原 `ActiveEffect`。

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

远程查询或人工核验可以使用同一个 `ToolResultResolution`，但应用必须先验证证据真实性及原操作关联。某次 HTTP attempt 没执行、查询 404、供应商幂等键已过期和 `UNKNOWN` 都不是原 operation 完成证明；有冲突也不能取 canonical receipt 冒充无争议结果。已知 Tool 失败同样是“这次 Effect 已有确定结果”，CF 的 `CONFIRM_SUCCEEDED` 不会把失败的业务结果变成成功。

### 重试、取消与撤权的准确保证

- 保存原观察后、准备新结果前，入口重新读取 CF Run。已观察到终止或取消意图时，只补齐原事实，不新增结果选择。
- 来源选择与 CF stop 不在同一事务。若取消在最后检查之后并发提交，来源准备可能已经发生；CF 的最终提交仍保持取消/终态，不会因此推进或复活任务。准备好的候选不等于 Agent 已采用，更不等于业务成功。
- 相同核验结果重试复用原观察和已存在的选择。不同结果不能覆盖原观察。CF revision 冲突可能发生在可信观察已经保存之后；重新检查原 Effect，以相同证据重试，不能重新派发业务写入。
- 派发截止时间已过或新写入权限已撤销，不会否定原来已发生的事实。入口本身没有 Tool 调用路径；是否允许后续工作仍由原权限、来源和 CF 执行协议决定。
- 业务 receipt、原部署和 evidence 的保留由 Host 负责。未来统一清理时，`tool:request → ToolRecoveryRequest.input.frameRef` 必须作为语义引用保留；当前没有另设清理协议。

`BusinessToolRecoveryConformanceTest` 使用真实业务 SQL 提交、原响应丢失、重建 Host、禁用 Host 新写入口和公开恢复 API，分别执行 compiled/interpreted。它还在原观察已入库而确认尚未返回时提交取消，验证旧 review revision 被拒、以原证据和新 revision 重试、fresh-state 检查、零重复写入、终态不复活及无新增结果选择。该夹具使用低层 Host 的 PREVIEW 装配；禁用新写入口不等于测试了 Managed Release 撤销，`tool:result` 计数也不等于 Managed 来源事务证明。它验证的是这些确定时序，不能据此声称来源准备与取消全局原子。

## 可运行企业示例与回归

`EnterpriseBusinessWorkflowConformanceTest` 在真实 PostgreSQL 上分别运行退款和活动发布，覆盖 compiled/interpreted 两种执行模式。proposal、evaluation、execute 都是正常工具动作，出现在已接受 transcript 中并消耗同一工具预算；没有隐藏的模型生成调用。第二个 Run 重放相同业务操作只读取原 receipt，SQL 业务变更保持一次。预算不足时 execute 零派发。

运行此测试类时，将 `LONGO_DURABLE_TEST_URL` 指向专用测试实例，并为测试连接角色授予 `CREATEDB`。每个参数用例创建独立数据库，用例内的多个 Run 和恢复 Host 共用该库，用例结束后删除该库。

`BusinessAdapterConformanceTest` 覆盖并发跨 Run 业务键、不同意图冲突、SQL 回滚、真实提交 ACK 丢失、相关资源未知门禁、期限不可延长、证明分类、最终参数审批及当前撤权。真实数据库回归由 `LONGO_DURABLE_TEST_URL` 显式启用，未提供环境时不能当作通过证据。

### 独立条件发布应用

[仓外 campaign 发布消费者](../../../examples/campaign-publish-consumer/README.zh.md)提供独立POM、打包Main、业务SQL与真实JUnit。它把可信scope/resource/businessKey和最终输入固定到原应用配置与语义部署身份，使用原native Wait审批；目标的revision、内容摘要和一次publication与原receipt在同一事务中提交。跨Run业务重放与同Run/Effect核验恢复分别验证，不以RunId代替业务键。

验证需覆盖原 commit 后 ACK 丢失的新 JVM 恢复、同 key 不同 intent 的精确冲突及原 digest 暂不可读的恢复。SQL 失败或 UNKNOWN 不得误报为已知拒绝；确认必须绑定原 revision 和原字节。

这是embedded low-level Durable / PREVIEW / Publication.NONE实例，不新增Managed route，不宣称完整Session采用或生产资格。原审批的可信actor由应用认证/授权；物理请求交给外部目标后的撤权窗口、并发query/execute间冲突和当前资格继续按上述既有合同处理。
