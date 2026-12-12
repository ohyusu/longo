# Managed 业务写入：活动发布

[English](MANAGED.md) | 简体中文

本示例通过与安装版相同的公开应用接口、Release、Managed Session HTTP API、审批和 Operations 核验入口，在 PostgreSQL 中执行有条件的活动发布。它演示业务写入发生后如何凭原回执恢复，而不是重新执行发布。

同版本测试程序还使用内部材料编解码器核验资格及记录；这些类型不是公开应用接口。

本例使用**受控集成测试**的访问策略和资格记录。资格读取器明确选择 `INTEGRATION_TEST`，`ACTIVE` 记录的范围为 `INTEGRATION_TEST_ONLY`，仅授权记录中的测试运行时和部署，不改变安装包的 `NOT_GRANTED` 状态，不建立企业 SSO、生产资格或任意 Java 写入保证。

## 应用契约

[ManagedCampaignFactory.java](src/main/java/example/campaign/ManagedCampaignFactory.java) 实现 `ManagedApplicationFactory`。描述信息声明 SQL 读取及业务写入，实例提供实际回调。`ManagedApplications.prepare/open/load` 保存并重新打开原定义及完整制品集合。`ManagedApplications.businessAssembly` 使用 `RegisteredManagedExecutionHost`，`businessProofs` 将原业务回执查询接入 Operations。

适配器各方法的职责如下：

| 方法 | 输入与行为 |
|---|---|
| `identify` | 根据最终 ToolCall 和已受理的原提交记录，确定业务范围、资源键、请求键及原始输入摘要。只在准备时计算，不用于重新推导历史操作。 |
| `permitsDispatch` | 检查原发起人、实际审批者、服务执行者及目标的当前权限。 |
| `execute` | 使用经核验的原准备记录、审批和原生派发上下文。在实际业务修改前再次检查权限，通过 BusinessProof 返回类型化永久 BusinessReceipt。 |
| `permitsReceipt / queryReceipt` | 检查当前权限并读取原永久回执。查询权限与新写入权限分开，不执行写入、不更换业务键或版本。 |
| `viewRef / permitsDisclosure` | 检查实际查看者能否读取原目标、业务键、输入及结果。缓存材料引用不授予披露权限。 |

每个绑定只装配到原 Managed 运行时一次。发布后不能用新 factory 实例替换原适配器或授权回调。

公开审批视图保留确切业务键和最终输入字符串，包括 JSON 格式、属性顺序、空白及 Unicode。私有准备摘要和公开视图摘要各有不同用途；审批提交原私有 `preparedCallRef`。

## 目标事务与结果含义

[CampaignTarget.java](src/main/java/example/campaign/CampaignTarget.java) 通过 `PostgresBusinessReceipts.executeReceipt`，在同一个借用 JDBC 事务内锁定目标，核对版本、状态和内容摘要，有条件地写入发布记录，同时保存原结构化工具结果及实际业务结果。

| 目标回执 | 工具结果 | 业务影响 |
|---|---|---|
| `PUBLISHED / CONDITIONAL_PUBLISH` | `SUCCEEDED`，含原结构化结果 | `APPLIED` |
| `REJECTED / STALE_REVISION`、摘要冲突、目标事务内撤权 | `SUCCEEDED`，表示已取得明确业务决定 | `NOT_APPLIED` |
| 无法确认目标结果 | 不创建虚假的永久回执 | `UNKNOWN`，查询原操作 |
| 适配器返回结果但缺少必需的类型化回执 | Managed 不接纳该完成结果 | 不因此授予重试权限；仍可查询原回执 |

工具执行结果、运行时结果接纳及实际业务影响是三个不同事实。业务拒绝不等于运行时 `ResultAdmission.REJECTED`；工具成功也不能单独证明业务已经发生。公开 `TARGET_RECEIPT` 必须引用原保留回执，并核对原操作、目标和工具结果之间的关系。

这里的原子性来自同库业务事务。远程 HTTP 服务或其他数据库需要提供自己的原操作回执契约，不能由适配器接口自动获得分布式原子性。

## 验证驱动

[verify-managed.py](verify-managed.py) 固定 Java 源码和资源，按照安装包的 `classpath.list` 编译独立 JAR，每个命令阶段使用新 JVM。保存源文件集合、运行时摘要、Java 路径和版本、命令、PID、日志及阶段结果。编译前后检查复制源码、资源、消费者 JAR 及安装依赖是否变化，不混用仓库 `target/classes` 或旧测试类。

`--compiler-home` 指定 JDK 17 编译器，`--java-home` 指定 JDK 21 或以上运行时。

如果使用已运行的 PostgreSQL 测试实例，提供数据库分配文件：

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

每个场景分配独立空数据库，使用 `127.0.0.1`、明确端口、`campaign_fixture` 角色及以 `longo_campaign_` 开头的库名。服务器需要密码时，通过 `CAMPAIGN_TEST_DB_PASSWORD` 环境变量提供。脚本不会删除这些已有数据库。同一场景各阶段保持相同加密密钥和制品。

在 Longo 源码根目录配置以下路径，并使用 target 下尚不存在的输出目录：

```bash
python3 examples/campaign-publish-consumer/verify-managed.py \
  --package "$MANAGED_PACKAGE" \
  --compiler-home "$JDK17_HOME" --java-home "$JAVA_HOME" \
  --output "$PWD/target/campaign-verification" \
  --case exact --database-map "$DATABASE_MAP"
```

重复 `--case` 选择场景；`--compile-only` 只构建独立应用 JAR，无须数据库分配文件。`--retained-root` 可跨场景共享不可变 JDK 和制品。

上面的单库映射只验证 `exact` 正常路径。执行全部场景时去掉 `--case exact`，在 `cases` 下分别为 `exact`、`lost_ack`、`cancelled`、`revoke_target`、`revoke_dispatch`、`stale_revision`、`digest_conflict`、`untyped` 和 `tampered_original` 配置独立的数据库。

## 独立空 PostgreSQL 集群

如果没有已分配测试库，[verify-owned-managed.py](verify-owned-managed.py) 可以根据明确 Java、PostgreSQL 和安装包路径创建独立本地实例，生成测试凭据，结束时只停止自己的实例。证据目录必须尚不存在。每个场景使用独立库，每个阶段使用新 JVM：

```bash
python3 examples/campaign-publish-consumer/verify-owned-managed.py \
  --java "$JAVA_HOME/bin/java" \
  --pg-bin "$PG_BIN" \
  --consumer-jar "$CONSUMER_JAR" \
  --runtime-classpath-file "$RUNTIME_CLASSPATH_FILE" \
  --evidence-dir "$EVIDENCE_DIR"
```

classpath 文件以平台路径分隔符列出各 JAR。执行前后核对每个 JAR 的 SHA，不解析 SNAPSHOT 依赖，也不使用 classes 目录。

该脚本包含 15 个场景和 68 个阶段，覆盖正常发布、版本过期、内容冲突、已执行或拒绝后的确认丢失与恢复、取消后迟到回执、派发前或实际修改时撤权、缺少类型化证明、查询期间撤权。`--cases` 可以选择部分场景；部分通过不等于完整矩阵通过。

每个成功阶段还需通过独立 SQL 检查，核对草稿、版本、正文、发布标识及原业务键。目标操作执行后，验证器根据固定场景和已提交发布记录检查全部八个回执字段，要求原类型化回执。业务拒绝的工具结果为成功，但目标知识为 `NOT_APPLIED`。核验前公开 Effect 保持 `UNKNOWN`；取消后迟到回执即使证明 NOT_APPLIED，也不能改写原 Session 终态。

报告将独立业务查询得到的预期 `expectedTargetKnowledge` 与公开 Effect 观察分开。`receiptSemanticFieldsVerified` 仅在目标已执行的阶段为 true；初始化、待审批及派发前拒绝不应有目标回执。

## 场景断言

使用安装包的脚本定义九个隔离场景：

1. READ → 公开审批 → WRITE → 原回执，检查带空格的业务键及 Unicode 正文。
2. 目标提交成功但 JDBC 确认丢失。新 JVM 观察未知；查询期间撤权则拒绝确认，拒绝非类型化人工证明，再通过原类型化回执核验 Effect。
3. 目标提交后取消。原控制命令为 `APPLIED`，有界原生停止封存后续执行。Session Turn 为 `CANCELLED`，业务 Effect 仍为 `UNKNOWN`、可查询。核验只更新原业务影响知识，不改变原终态、时间、可选原因码及因果命令，也不改变原取消受理、确认及原生完成时间。
4. 派发受理后、目标修改前撤权。目标提交明确 NOT_APPLIED 回执，无业务修改。
5. 派发前撤权。终态为 FAILED，无最后一次模型请求、零目标执行调用、无目标回执。
6. 条件版本过期。成功取得工具结果不代表业务接受。
7. 正文摘要冲突。不发布活动，保存原拒绝回执。
8. 目标提交后适配器省略类型化回执。自动和人工完成均拒绝该证明，恢复查询原类型化目标回执。
9. 最终参数字节、目标或业务键变化，不能代替原发布定义或复用原审批。

恢复检查零新增目标派发、原回执键与摘要不变、原 submit 回执不变、原审批及接纳引用不变，以及原 Effect 已不在 ActiveWork 时仍可重放同一恢复命令。另一个新 JVM 查询已完成的恢复，不触发新模型提议或业务写入。

执行结束与目标业务结果是不同事实。原生 `BOUNDED_DRAIN` 封存可以保留原 UNKNOWN 操作用于后续回执查询及人工核验，但不允许重新派发。Session 核对原生封存，拒绝仍可运行的工作、Wait 或 timer，保留原未结算数量及封存标识；其他停止策略仍遵循各自条件。`CANCELLED` 不代表 NOT_APPLIED，不撤销已经在途的请求，也不免除回执核验义务。本例通过原控制回执、确认、首次取消命令及原 Run 验证取消来源，并跨 JVM 核对完整公开终态，不假定可选原因码或因果命令一定存在。

终态读取使用公开 `SessionReads`，共用一个累计预算。只在收到明确 `VIEW_CHANGED / OBSERVE` 读取冲突时重新读取；不重试业务命令，也不忽略权限、完整性及其他读取错误。

每次读取 `Interaction.material`，将公开 Java writer 的原字节保存为 `*.public-view.json`。对应的 `*.prepared-view-request.json` 独立从原 Interaction 取得范围、Session、Turn、交互 ID、版本、私有准备引用及公开视图引用。SDK 验证器使用两份原文件，不从待验证视图推导期望标识。

通过 `result.json` 和各阶段报告查看所选场景的结果。
