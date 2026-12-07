# 独立活动发布消费者

[English](README.md) | 简体中文

当前公开 `ManagedApplicationFactory` READ + WRITE 入口、原 Managed 审批、类型化永久 receipt 及已安装 package 验证 driver，见 [Managed 业务 WRITE 消费者](MANAGED.zh.md)。以下各节描述独立 embedded `CampaignConsumer` 入口及其有界证据。

此独立应用消费文档中定义的低层 Durable API。它使用条件版本和永久业务 receipt 发布一份精确活动 draft。其 package 为 `example.campaign`；Maven POM 无仓库 parent，不是 reactor module。

`CampaignConsumer` 入口支持范围为 **embedded Durable / PREVIEW，publication contract NONE**。受控模型生成一个固定 Tool call。示例执行实际 PostgreSQL 事务、native approval Wait 和全新 JVM 恢复。不发出 provider 请求，不证明模型质量、Managed 路由、生产资格或完整 FINAL Profile。

## 业务合同

可信应用提供 scope、活动资源及业务请求 key。模型仅提供最终 `campaignId`、`expectedRevision` 和 `contentDigest` Tool 输入。业务 key 独立于 Run、Turn、Effect 和 attempt 身份。

`CampaignTarget` 使用从 `PostgresBusinessReceipts.execute` 借用的 JDBC connection。在同一事务中锁定原 draft，检查 revision/state/digest，有条件地将 `DRAFT(r)` 变为 `PUBLISHED(r + 1)`，插入一条 publication 并保留原结果 receipt。它不 commit、rollback 或 close 借用连接，也不在 mutation callback 内调用远程服务。

schema 允许每 scope/campaign 一条 publication，每 scope/business key 一条 publication。本例实现一次发布，不是完整的编辑再发布 workflow。

| 观察 | 要求行为 |
| --- | --- |
| 另一 Run 中相同可信业务 key 和精确 Tool intent | 返回保留的原结果；保留原 publication、digest 与 revision |
| 同 key 不同精确 intent | 拒绝冲突；保留原目标和 canonical receipt |
| 新 key 使用过时 expected revision | 返回显式业务拒绝；不创建 publication |
| 业务 commit 成功但 JDBC acknowledgement 丢失 | 在原 Effect 保留不确定性；确认该原 Effect 前核验原 receipt |
| 原 Run 在迟到事实提交前被取消 | 保留原取消及终态时间；结算原事实，不再次 publication 或调用后继模型 |
| 原 material 通过应用 evidence port 不可读 | 拒绝恢复，不编造替代 invocation；恢复未变的原字节访问后再重试原确认 |
| 原审批到期 | 拒绝迟到审批并保持业务目标不变 |

业务 intent 使用现有精确、带长度分帧的身份。JSON 属性顺序及其他原始输入字节变化，即使应用认为两个 JSON 文档等价，也可能冲突。保留原输入字符串。任何规范化策略属于接纳之前，且必须固定。

## 前置条件

- JDK 17 和 Maven。
- 示例 POM 声明的 Longo Durable 和 CompileFlow artifacts，在用于构建的 Maven repository 可用。
- 本次测试/应用运行拥有的独立空 PostgreSQL 数据库。`init` 安装已有 CF、Longo evidence 和业务 receipt migrations，再创建示例的两张业务表及一份 draft。不要针对共享应用数据库运行 `init`。
- 包含精确 32 随机字节的本地文件，作为 native Inbox AES key。每个 Run 的所有 phase 保留原 key 和原 consumer JAR。

设置 `JAVA_HOME` 为实际 JDK 目录，将其 `bin` 前置至 `PATH`。设置 `CAMPAIGN_M2` 为已准备 Maven repository。此 POM 不要求仓库 `.mvn` 配置或 `-Dcompileflow.version` override。

构建可执行应用 JAR 和 runtime 依赖 classpath：

```bash
mvn -Dmaven.repo.local="$CAMPAIGN_M2" -DskipTests package
mvn -Dmaven.repo.local="$CAMPAIGN_M2" dependency:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile=target/runtime-classpath.txt
```

仅当该 repository 已具备所需依赖和插件时使用 Maven 离线模式。跳过测试的 compile/package 步骤不是验收结果。

Main 有意要求 packaged JAR 作为 code source。不得替换为仓库 `target/classes`、conformance fixture 或无关安装。其 JAR SHA 与公开 deployment binding identity 是不同身份，必须各自保留原含义。

## 显式配置

Main 仅读取下列数据库环境变量；凭据不保存在 case 或 phase result 中：

| 变量 | 含义 |
| --- | --- |
| `CAMPAIGN_TEST_DB_URL` | 自有数据库 JDBC URL |
| `CAMPAIGN_TEST_DB_USER` | 数据库用户 |
| `CAMPAIGN_TEST_DB_PASSWORD` | 已配置的非空数据库密码 |

case 文件提供以下字段：

| 字段 | 含义 |
| --- | --- |
| `scope` | 匹配 `campaign_[a-z0-9_]+` 的可信自有 namespace |
| `campaignId` | 可信活动资源 |
| `businessKey` | 原应用发布请求 key |
| `input` | 包含 `campaignId`、`expectedRevision` 和 `contentDigest` 的精确 JSON 字符串 |
| `mode` | `INTERPRETED` 或 `COMPILED` |
| `initialRevision` | seed draft 的正版本号 |
| `content` | 原内容，其 UTF-8 SHA-256 必须匹配已接纳 digest |
| `inboxKeyFile` | 自有且保留的 32 字节 Inbox key 路径 |
| `manualRecovery` | 显式人工恢复/故障场景为 `true`，否则为永久 receipt 恢复 |
| `approvalSeconds` | 原审批生命周期 |

跨 Run replay 场景还使用 `existingPublication` 和 `priorStateFile` 观察已有 publication 并比较原 receipt。这些不会将 Run ID 转为业务幂等 key。

将 `CAMPAIGN_CASE_DIR` 设置为目标绝对 case 目录后，生成新的本地示例：

```python
import hashlib
import json
import os
import uuid
from pathlib import Path

case_dir = Path(os.environ["CAMPAIGN_CASE_DIR"]).resolve()
case_dir.mkdir(parents=True, exist_ok=True)
key_file = case_dir / "inbox.key"
descriptor = os.open(key_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(descriptor, "wb") as stream:
    stream.write(os.urandom(32))

content = "Reviewed campaign launch content"
campaign_id = "campaign-launch"
operation_input = {
    "campaignId": campaign_id,
    "expectedRevision": 1,
    "contentDigest": hashlib.sha256(content.encode("utf-8")).hexdigest(),
}
configuration = {
    "scope": "campaign_" + uuid.uuid4().hex,
    "campaignId": campaign_id,
    "businessKey": "publication-" + uuid.uuid4().hex,
    "input": json.dumps(operation_input, separators=(",", ":"), ensure_ascii=False),
    "mode": "INTERPRETED",
    "initialRevision": 1,
    "content": content,
    "inboxKeyFile": str(key_file),
    "manualRecovery": False,
    "approvalSeconds": 120,
}
with (case_dir / "case.json").open("x", encoding="utf-8") as stream:
    json.dump(configuration, stream, ensure_ascii=False, indent=2)
    stream.write("\n")
```

对已接纳 Run 保留 case、state、Inbox key 和 packaged consumer。消费者记录原语义配置 digest 和精确 deployment binding，并在后继 phase 前复查。当前新 WRITE 权限单独检查，不从旧审批恢复。变化的业务 key 或 deployment 为新 intent，不得复用旧审批。另一 Run 使用新 state 文件。state 文件为应用 fixture 记录；原 PostgreSQL Run/Effect/Wait 及业务 receipt 仍为各自 authority。

## 运行 Main

可执行接口为：

```text
java -cp <consumer.jar:runtime-classpath> example.campaign.CampaignConsumer \
  <phase> <case.json> <state.json> <phase-result.json>
```

例如，在类 Unix Host 上构造 classpath：

```bash
CAMPAIGN_CP="target/campaign-publish-consumer-1.0.0.jar:$(cat target/runtime-classpath.txt)"
```

正常运行依次使用独立 JVM 调用：

```bash
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer init \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/init.json"
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer prepare \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/prepare.json"
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer approve \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/approve.json"
```

`prepare` 启动一次受控模型调用并保留真实 native approval pending。`approve` 重开原审批并完成原 event。CLI 代表可信本地测试 actor，并非网络认证服务或人类审批 UI。暴露 API 的 Host 必须在调用前认证 actor 并授权原 Run 及业务资源。

每个 phase 需要独立 result 路径。失败时保留进程日志，包括在写出 phase result 前发生的验证失败。结果不明确时不得盲目重复 WRITE。

## 恢复与故障场景

单独故障场景使用全新自有 case/database。在 `prepare` 前设置 `manualRecovery`；不得在 Run 中途切换已接纳合同。

commit acknowledgement 场景使用：

```text
init → prepare → approve-loss → inspect-unknown → recover
```

每个箭头都是一个已完成的进程边界。`approve-loss` 执行实际目标 commit 后注入 JDBC SQLState `08006`。这是 acknowledgement-loss fixture，不是 SIGKILL 实验。首个进程退出时原 Effect 必须仍需 review。新进程在读取原 invocation 和原业务 proof、确认原 Effect revision 前检查该条件。

恢复没有新目标 WRITE 权限及模型权限。`CampaignOperations` 在原 Host 和业务 receipt 查询上挂载公开 `DurableOperationsHttpHandler`；gate 使用 `host.recovery()` 和原 CF operator 协议，无第二 scheduler 或 receipt authority。其 loopback token、可变 proof mode 及自有 response-loss 控制是显式验证 fixture，并非企业 SSO。正式挂载及授权合同见[运维接入指南](../../docs/reference/DURABLE_OPERATIONS.zh.md)。

恢复 phase 验证独立 inspection/result 权限、当前 identity 轮换和撤销、精确原 binding、unknown/conflicting proof、严格封闭请求 body 和同源强制。原结果提交后丢弃实际 HTTP response，再在 Effect 已离开 ActiveWork 后重试精确原命令。重试不得进入目标 executor。已知业务拒绝时，Tool success 必须保留 rejected 业务 receipt，不创建 publication。

其他 phase 支持有界回归矩阵：

| Phase | 用途 |
| --- | --- |
| `cancel → recover-cancel → inspect-cancelled` | 观察原取消、提供迟到原业务事实，再从另一全新 JVM 检查保留终态 |
| `material-cut → material-missing → material-restore → recover` | 使精确原 digest 通过应用 evidence port 不可读，观察 fail-closed 恢复，恢复未变原字节访问并确认原身份 |
| `expire` | 等待原 native approval deadline 并验证拒绝 |

material phase 仅使原 digest 通过 `DurableEvidenceStore.get` 不可读。verifier 比较故障前和恢复访问后的原 PostgreSQL 字节与引用。

对已取消 Run，公开观察覆盖保留取消/终态时间、原 Effect 结算、无后续调用和一次业务 publication。辅助 `tool:result` SQL 计数不证明完整 Managed Session transcript 或来源选择与取消之间的全局原子性。

## 验收证据

### 执行真实 JUnit carrier

设置 `CAMPAIGN_TEST_DB_URL` 为专用 PostgreSQL cluster 管理数据库的普通 JDBC URL。测试用户必须能创建数据库。每个场景创建新的 UUID 命名数据库，导出 SQL 观察并删除该库。

完成上述 package 及 runtime-classpath 步骤后，将 `CAMPAIGN_EVIDENCE_DIR` 设置为源码树之外的全新绝对目录，将 `CAMPAIGN_PG_BIN` 设置为 PostgreSQL 二进制目录，再运行：

```bash
CAMPAIGN_PROJECT_DIR="$(pwd)"
mvn -Dmaven.repo.local="$CAMPAIGN_M2" \
  -Dcampaign.java="$JAVA_HOME/bin/java" \
  -Dcampaign.runtimeJar="$CAMPAIGN_PROJECT_DIR/target/campaign-publish-consumer-1.0.0.jar" \
  -Dcampaign.runtimeClasspathFile="$CAMPAIGN_PROJECT_DIR/target/runtime-classpath.txt" \
  -Dcampaign.evidenceRoot="$CAMPAIGN_EVIDENCE_DIR" \
  -Dcampaign.oracleSql="$CAMPAIGN_PROJECT_DIR/oracle.sql" \
  -Dcampaign.psql="$CAMPAIGN_PG_BIN/psql" \
  -Dcampaign.pgDump="$CAMPAIGN_PG_BIN/pg_dump" \
  surefire:test
```

首个 package 步骤编译 test carrier 但跳过执行；第二条命令针对 packaged application JAR 执行已编译 carrier。原 Surefire XML 写至 `target/surefire-reports`。子进程日志、精确 phase result 和 SQL 观察保留于证据目录。不要将私有 Inbox key、凭据及原始数据库导出放入公开证据包。

八个数据库场景均在 INTERPRETED 与 COMPILED 模式运行。独立测试覆盖进程清理及 SQL 环境。

独立 oracle 比较实际 draft content/digest/revision/state、publication ID/key/count 以及保留 receipt 字段与字节。内存 callback 及 insertion 计数是 commit 前取得的诊断观察，不能替代 SQL oracle。
