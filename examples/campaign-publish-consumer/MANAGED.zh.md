# Managed 业务 WRITE 消费者

[English](MANAGED.md) | 简体中文

此入口使用与已安装产品相同的公开应用作者合同、原 Release、Managed Session HTTP API、审批采纳及 Operations proof resolver。独立业务目标是 PostgreSQL 中的条件活动发布。

该同版本验证消费者使用内部 material codec 进行资格及证据检查。它们不属于受支持应用作者合同。

本例提供的资格和访问策略是**受控集成 fixture**。本地资格 reader 显式使用 `INTEGRATION_TEST`，其 ACTIVE 记录仅授权已记录的 fixture runtime 和 deployment。不改变已安装 distribution 的 `NOT_GRANTED` 状态，不建立企业 SSO、不授予生产 runtime 资格，也不证明任意 Java 写入。

## 应用合同

[ManagedCampaignFactory.java](src/main/java/example/campaign/ManagedCampaignFactory.java) 是普通 `ManagedApplicationFactory` 实现。一个 description 声明 SQL READ 和业务 WRITE，一个 instance 提供其原 callback。`ManagedApplications.prepare/open/load` 保留并重开精确定义和 artifact 闭包。`ManagedApplications.businessAssembly` 使用现有 `RegisteredManagedExecutionHost`；`businessProofs` 将原 receipt 查询挂载到现有 Operations gate。

adapter 提供以下独立职责：

| 职责 | 要求的输入与行为 |
| --- | --- |
| `identify` | 纯粹的原最终 `ToolCall` 与已接纳 submit 事实；固定业务 scope、resource key、request key 及精确原始输入摘要。它在准备阶段调用，绝不用于重建历史 operation。 |
| `permitsDispatch` | 对原发起人、实际审批 actor、service executor 和精确原目标的当前权限。 |
| `execute` | 经验证的原 preparation、approval 与 native dispatch context。在实际 mutation 边界再次检查权限，通过 `BusinessProof` 返回类型化永久 `BusinessReceipt`。 |
| `permitsReceipt / queryReceipt` | 检查原永久 receipt 的当前权限，独立于发出新 WRITE 的权限。不执行 execute、不生成新 key、不替换为最新版本。 |
| `viewRef / permitsDisclosure` | 实际 viewer 查看原目标、业务 key、输入及结果的当前权限。缓存 material reference 不代表披露授权。 |

第一方 binding 只绑定一次原 Managed runtime。已发布 Release 的 adapter 和授权 callback 不可被后续 factory instance 替换。

公开 approval view 保留精确业务 key 和最终输入字符串。JSON 格式、key 顺序、空白及 Unicode 都是获批 intent 的一部分。私有 prepared-operation digest 与公开 view digest 含义独立；审批提交原私有 `preparedCallRef`。

## 目标事务与结果含义

[CampaignTarget.java](src/main/java/example/campaign/CampaignTarget.java) 使用 `PostgresBusinessReceipts.executeReceipt`。在同一个借用 JDBC 事务中锁定固定原资源，检查条件 revision/state/digest，写入 publication，并将最终原结构化 Tool result 与独立目标 knowledge 一起保存。

| 目标 receipt | Tool result | 业务 effect |
| --- | --- | --- |
| `PUBLISHED / CONDITIONAL_PUBLISH` | 带原结构化结果的 `SUCCEEDED` | `APPLIED` |
| `REJECTED / STALE_REVISION`、digest 冲突或 mutation 边界受控撤权 | `SUCCEEDED`，因为已取得永久业务决定 | `NOT_APPLIED` |
| 目标结果无法验证 | 不伪造永久 receipt | `UNKNOWN`；查询原 operation |
| adapter 返回结果但缺少必需 typed receipt | Managed completion 被拒绝 | 不授予 retry；原 receipt 恢复仍可用 |

Tool 执行 outcome、runtime 结果 admission 与目标 effect knowledge 相互独立。目标业务拒绝不是 runtime `ResultAdmission.REJECTED`。Tool handler 成功本身无法证明业务 effect。公开 `TARGET_RECEIPT` 证据必须引用精确保留 receipt，并关联原 operation、原目标及原 Tool result。

此同库示例的保证由事务提供。远程 HTTP service 或另一数据库必须提供自己的原操作 receipt 合同；此接口不能制造分布式原子性。

## 验证驱动

[verify-managed.py](verify-managed.py) 冻结每个消费者 Java 源码与资源，针对一份已安装 package 的有序 `classpath.list` 编译独立 JAR，并在全新 JVM 中执行每个 CLI phase。它记录完整源码文件集合、runtime hash、精确 Java 工具路径与版本、命令、PID、日志及 phase 结果。复制源码在编译前检查；最终 drift 检查覆盖新增/移除的源码、资源、独立消费者 JAR 及已安装依赖。永不覆盖仓库 `target/classes` 或旧测试 class。

用 `--compiler-home` 指定 JDK 17 compiler，用 `--java-home` 指定 JDK 21 或以上 runtime。

fixture 要求由已有运行 PostgreSQL fixture 的 owner 提供 JSON assignment 文件：

```json
{
  "schema": "example.managed-campaign-databases/1",
  "cases": {
    "exact": {
      "url": "jdbc:postgresql://127.0.0.1:5432/longo_campaign_exact",
      "user": "campaign_fixture"
    }
  }
}
```

为每个 case 分配独立空数据库。使用 `127.0.0.1` 上的 `campaign_fixture` role、显式端口及以 `longo_campaign_` 开头的数据库名。若 server 需要密码，在环境中设置 `CAMPAIGN_TEST_DB_PASSWORD`。driver 使用这些已有数据库，永不删除它们。一个 case 的所有 phase 保持相同加密密钥和 artifacts。

从 Longo 源码根目录设置以下路径，并在 `target` 下选择新输出目录：

```bash
python3 examples/campaign-publish-consumer/verify-managed.py \
  --package "$MANAGED_PACKAGE" \
  --compiler-home "$JDK17_HOME" --java-home "$JAVA_HOME" \
  --output "$PWD/target/campaign-verification" \
  --database-map "$DATABASE_MAP"
```

重复 `--case` 选择单个 case。使用 `--compile-only` 时，driver 构建消费者 JAR 而无需数据库 assignment。可选 `--retained-root` 在各 case 之间共享不可变 JDK 和 artifact 字节。

## 自有空 PostgreSQL cluster

[verify-owned-managed.py](verify-owned-managed.py) 为未分配现有 fixture 的情况提供替代路径。它接受显式 Java、PostgreSQL 和 packaged runtime 路径，使用生成的 fixture 凭据创建新的本地 cluster，成功或失败后仅停止该 cluster。证据目录必须尚不存在。每个 case 使用独立数据库，每个 phase 使用全新 JVM。

```bash
python3 examples/campaign-publish-consumer/verify-owned-managed.py \
  --java "$JAVA_HOME/bin/java" \
  --pg-bin "$PG_BIN" \
  --consumer-jar "$CONSUMER_JAR" \
  --runtime-classpath-file "$RUNTIME_CLASSPATH_FILE" \
  --evidence-dir "$EVIDENCE_DIR"
```

classpath 文件含以平台 path separator 分隔的显式 JAR 路径。driver 在执行前记录每个 JAR SHA 并在执行后检查 drift；不解析 snapshot 依赖，也不接受 class 目录。

owned driver 将检查分为十五个 case 和 68 个 phase。覆盖正常发布；陈旧 revision 与 content-digest 拒绝；对 applied/rejected 决定的 ACK 丢失、恢复和 replay；取消后原 applied/rejected receipt；派发前或 mutation 边界撤权；缺失 typed proof；以及查询期间 receipt 权限撤销。`--cases` 选择有界子集。子集或失败候选不构成完整矩阵通过。

每个成功 phase 还必须通过针对精确 draft、version、content、publication identity 和原业务 key 的独立已提交 SQL 断言。目标执行后，verifier 将全部八个结构化 receipt 字段与固定 case 和已提交 publication 派生的预期比较，并要求原 typed receipt。永久业务拒绝保留成功 Tool result 和 `NOT_APPLIED` 目标 knowledge。在 receipt 核验前，公开 Effect 仍为 `UNKNOWN`；即使迟到 receipt 证明 `NOT_APPLIED`，取消仍保留原 Session termination。

phase 报告将独立目标 oracle 的预期 `expectedTargetKnowledge` 与公开 Effect 观察分开。`receiptSemanticFieldsVerified` 只在目标已执行的 phase 为 true；初始化、待审批和派发前拒绝不要求目标 receipt。

## 场景断言

已安装 package driver 定义九个隔离 case：

1. 精确 READ → 公开业务审批 → WRITE → 保留原 receipt，包含业务 key 中的空格及 Unicode 内容。
2. 目标 commit 后 JDBC ACK 丢失；新 JVM 观察不确定性；查询期间撤销 receipt 权限阻止确认；非类型化人工 proof 被拒绝；随后 typed 原查询结算原 Effect。
3. 目标 commit 后取消；原 control 变为 `APPLIED`，原有界 native stop 封存未来执行。Session Turn 变为 `CANCELLED`，原业务 Effect 仍为 `UNKNOWN` 且可查询。receipt 恢复仅改善原 effect knowledge，保留已选择 Session termination、时间戳、可选 code 和因果命令，以及原取消 admission、acknowledgement 和 native completion 时间。
4. 派发 admission 后、mutation 前撤权；目标提交显式 `NOT_APPLIED` 拒绝，不产生业务 mutation。
5. 派发前撤权；终态权限失败选择 `FAILED`，无最终模型调用、零目标 executor 入口，也不伪造目标 receipt。
6. 陈旧条件 revision；业务拒绝仍与成功取得 Tool result 区分。
7. content digest 冲突；无 publication，保留精确原拒绝 receipt。
8. 目标 commit 后 adapter 省略 typed receipt；自动及人工 completion 均拒绝非类型化 proof，恢复查询原 typed 目标 receipt。
9. 最终参数字节、资源目标或业务 key 变化不能替换原已发布定义或复用其审批。

恢复断言包括零新目标派发、原 receipt key/digest、原 submit receipt 不变、原 native approval/adoption reference，以及 Effect 离开 ActiveWork 后同一 recovery 命令 replay。另一个全新 JVM 重复已结算恢复，不产生额外模型 proposal 或目标 WRITE。

执行闭合与目标 effect knowledge 是独立事实。native `BOUNDED_DRAIN` 终态 seal 可以保留原 `UNKNOWN` occurrence 供随后 receipt 查询及 operator review；保留工作不是再次派发权限。Session 检查精确 native seal 并拒绝 runnable work、wait 或 timer。它保留真实未结算计数及原 seal identity。其他 stop policy 仍要求原 closure 条件。`CANCELLED` Turn 不证明 `NOT_APPLIED`，不会物理撤销在途外部请求，也不移除 receipt 义务。本例通过原 control receipt、acknowledgement、first-cancellation command 和 native Run 检查取消 provenance，并跨新 JVM 与迟到 receipt adoption 比较完整选定公开 termination。不推断非空公开 cancellation code 或 causal-command 字段。

终态观察在一个累计预算内复用公开 `SessionReads` helper。消费者只刷新显式 `VIEW_CHANGED / OBSERVE` 读取冲突，该冲突可在受控权限 revision 于读取期间变化时出现。不重试命令，不压制授权、完整性或其他读取失败。

每次实际 `Interaction.material` 读取都将 Java 公开 writer 的精确字节写入 `*.public-view.json`。相邻 `*.prepared-view-request.json` 独立来自原 Interaction，包含其 scope、Session、Turn、interaction ID、revision、私有 preparation reference 和公开 view reference。SDK verifier 直接消费这两个文件，不从被测 view 派生期望 identity。

读取 `result.json` 及逐 phase 报告，确认所选 case 的结果。
