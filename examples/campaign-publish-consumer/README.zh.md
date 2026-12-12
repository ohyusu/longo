# 独立活动发布示例

[English](README.md) | 简体中文

如果需要通过 Managed 应用接口使用 READ、审批、业务 WRITE 和类型化永久回执，请参阅 [Managed 活动发布](MANAGED.zh.md)。本文介绍直接嵌入 Durable 的 `CampaignConsumer` 入口。

这是独立 Maven 应用，使用公开底层 Durable API，通过条件版本和永久业务回执发布一份确定的活动草稿。Java 包为 `example.campaign`，不继承仓库 POM，也不属于 Longo 多模块构建。

该入口是 **embedded Durable / PREVIEW**，发布方式为 `DurableAgentPublication.NONE`。测试模型生成一个固定工具调用；示例使用真实 PostgreSQL 事务、原生审批 Wait 和新 JVM 恢复，不访问模型服务，也不验证 Managed 路由或生产资格。

## 业务契约

可信应用提供业务范围、活动资源和业务请求键。模型只负责最终工具参数 `campaignId`、`expectedRevision`、`contentDigest`。业务键独立于 Run、Turn、Effect 及尝试标识。

`CampaignTarget` 通过 `PostgresBusinessReceipts.execute` 借用 JDBC 事务连接，在同一个事务中锁定原草稿，检查版本、状态和内容摘要，有条件地将 DRAFT(r) 改为 PUBLISHED(r+1)，插入一条发布记录并保存原结果回执。回调不自行提交、回滚或关闭连接，也不调用远程服务。

表结构要求同一业务范围内每个活动只发布一次，每个业务键也只对应一次发布。这里不实现完整的编辑和再次发布流程。

| 情况 | 预期处理 |
|---|---|
| 另一 Run 使用相同可信业务键及相同工具输入 | 返回原结果，不修改原发布、摘要和版本 |
| 同一键对应不同输入 | 拒绝冲突，保留原目标及回执 |
| 新键使用过期的 expected revision | 返回明确业务拒绝，不新增发布 |
| 业务提交成功但 JDBC 确认丢失 | 原 Effect 保持未知；核对原回执后才确认原 Effect |
| 迟到结果提交前 Run 已取消 | 保留原取消及终态时间，仅核验原事实，不再次发布或调用模型 |
| 原材料无法通过证据存储读取 | 停止恢复，不构造替代调用；恢复原字节访问后重试原确认 |
| 原审批已到期 | 拒绝迟到审批，不改变业务目标 |

业务意图使用包含长度前缀的精确标识。即使应用认为两份 JSON 等价，属性顺序或其他原字节变化仍可能造成冲突。请保留原输入字符串；需要规范化时，在受理前固定规则。

## 前置条件

- JDK 17 和 Maven。Managed 版本另有 JDK 21+ 运行要求。
- 示例 POM 声明的 Longo Durable 和 CompileFlow 制品已经安装到构建使用的 Maven 仓库。先按[配套依赖构建指南](../../integrations/compileflow/README.zh.md)准备正确版本。
- 独立空 PostgreSQL 数据库。`init` 安装 CompileFlow、Longo 证据及业务回执迁移，再创建本例两张业务表和一份草稿。不要对共享业务数据库执行 init。
- 一个包含精确 32 个随机字节的本地文件，作为 Inbox AES 密钥。一个 Run 的所有阶段必须保留原密钥和应用 JAR。

以下构建及运行命令均在本示例目录执行。将 JAVA_HOME 指向实际 JDK，确保其 bin 位于 PATH 前部，并将 CAMPAIGN_M2 指向已准备的 Maven 仓库。示例不依赖 Longo 仓库的 .mvn 配置或 compileflow.version 参数覆盖。

构建可执行 JAR，并生成运行时依赖 classpath：

```bash
mvn -Dmaven.repo.local="$CAMPAIGN_M2" -DskipTests package
mvn -Dmaven.repo.local="$CAMPAIGN_M2" dependency:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile=target/runtime-classpath.txt
```

只有本地仓库已包含所需依赖及插件时才使用离线模式。这一步跳过测试，随后需要实际运行验证。

Main 要求代码来源为打包后的 JAR，不接受仓库 target/classes、测试类或无关安装。JAR SHA 和部署绑定标识含义不同，应分别保留。

## 显式配置

Main 从环境读取数据库连接，不把凭据保存到场景配置或阶段结果：

| 变量 | 含义 |
|---|---|
| `CAMPAIGN_TEST_DB_URL` | 专用数据库 JDBC URL |
| `CAMPAIGN_TEST_DB_USER` | 数据库用户 |
| `CAMPAIGN_TEST_DB_PASSWORD` | 已配置的非空数据库密码 |

场景配置包括：

| 字段 | 含义 |
|---|---|
| `scope` | 可信业务范围，匹配 campaign_[a-z0-9_]+ |
| `campaignId` | 可信活动资源 |
| `businessKey` | 原发布请求业务键 |
| `input` | 精确 JSON 字符串，含 campaignId、expectedRevision、contentDigest |
| `mode` | INTERPRETED 或 COMPILED |
| `initialRevision` | 初始草稿正版本号 |
| `content` | 原正文，UTF-8 SHA-256 须匹配已接纳摘要 |
| `inboxKeyFile` | 原 32 字节 Inbox 密钥文件 |
| `manualRecovery` | true 使用显式人工恢复或故障场景，否则使用永久回执恢复 |
| `approvalSeconds` | 原审批有效期 |

跨 Run 重放还使用 `existingPublication`、`priorStateFile` 核对既有发布和原回执，不将 Run ID 当作业务幂等键。

将 CAMPAIGN_CASE_DIR 设置为场景目录的绝对路径，再生成本地示例：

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

原 Run 受理后保留 case、state、Inbox 密钥和打包 JAR。程序保存语义配置摘要及部署绑定，并在各阶段重新检查。新写入必须单独检查当前权限，不复用旧审批权限。业务键或部署变化属于新意图，不得复用旧审批；另一 Run 使用新 state 文件。state 只是应用测试记录，原 PostgreSQL Run/Effect/Wait 与业务回执仍各自保存实际结果。

## 运行 Main

命令行入口：

```text
java -cp <consumer.jar:runtime-classpath> example.campaign.CampaignConsumer \
  <phase> <case.json> <state.json> <phase-result.json>
```

例如在 Unix 类系统上构造 classpath：

```bash
CAMPAIGN_CP="target/campaign-publish-consumer-1.0.0.jar:$(cat target/runtime-classpath.txt)"
```

正常发布使用三个独立 JVM，依次执行：

```bash
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer init \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/init.json"
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer prepare \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/prepare.json"
java -cp "$CAMPAIGN_CP" example.campaign.CampaignConsumer approve \
  "$CAMPAIGN_CASE_DIR/case.json" "$CAMPAIGN_CASE_DIR/state.json" "$CAMPAIGN_CASE_DIR/approve.json"
```

`prepare` 执行一次受控模型调用，进入原生待审批状态。`approve` 重新打开原审批并完成原事件。CLI 代表可信本地测试操作者，不是网络身份服务或人工审批界面。通过网络暴露 API 时，宿主必须先认证操作者并授权原 Run 和资源。

每个阶段使用不同结果路径。失败时保留进程日志，包括还未写出结果就发生的错误；结果未知时不要盲目重发业务写入。

## 恢复与故障场景

每个独立故障场景使用新的配置和专用数据库。在 prepare 前固定 manualRecovery，不在 Run 中途切换恢复契约。

模拟提交确认丢失：

```text
init → prepare → approve-loss → inspect-unknown → recover
```

每个箭头表示前一个进程已经退出。`approve-loss` 在目标真实提交后注入 JDBC SQLState 08006，模拟确认丢失而不是强制杀进程。首个进程退出时原 Effect 仍需核验。新进程先检查这一状态，再读取原调用及业务证明，并以原 Effect 版本确认结果。

恢复阶段没有新写入或模型调用权限。`CampaignOperations` 基于原 Host 与业务回执查询挂载公开 `DurableOperationsHttpHandler`，通过 `host.recovery()` 和原 CompileFlow 运维接口恢复，不另建调度器或回执账本。示例的本地 token、可变证明模式和响应丢失控制仅用于测试，并非企业认证。正式接入见[运维接入指南](../../docs/reference/DURABLE_OPERATIONS.zh.md)。

恢复测试覆盖查看权限和结果权限分离、身份轮换与撤权、原绑定、未知或冲突证明、严格请求字段及同源限制。原结果提交后丢弃实际 HTTP 响应，再在 Effect 已离开 ActiveWork 时重试同一恢复命令；不得进入目标执行器。明确业务拒绝时，工具成功结果仍须保留原拒绝回执，不生成发布记录。

其他测试阶段：

| 阶段 | 用途 |
|---|---|
| `cancel → recover-cancel → inspect-cancelled` | 检查原取消，提供迟到业务回执，再从新 JVM 核对保留终态 |
| `material-cut → material-missing → material-restore → recover` | 阻止读取确切原材料摘要，验证恢复失败，恢复原字节访问后确认原标识 |
| `expire` | 等待原审批截止时间，验证拒绝迟到审批 |

材料故障只阻止 `DurableEvidenceStore.get` 读取原摘要。验证器比较故障前和访问恢复后的 PostgreSQL 原字节及引用。

取消场景检查原取消和终态时间不变、原 Effect 结算、无后续调用及一次业务发布。辅助 tool:result SQL 计数不能证明完整 Managed 会话记录，也不意味着来源选择与取消具有全局原子性。

## 验收证据

### 对打包应用执行 JUnit 测试

证据目录所在文件系统需支持密钥文件的 POSIX 权限设置。每个场景创建时及每个阶段进程启动前都要求至少 12 GiB 可用空间，空间不足会在该阶段执行前终止测试。

将 CAMPAIGN_TEST_DB_URL 指向专用 PostgreSQL 实例的管理数据库，测试用户需有创建数据库权限。每个场景创建独立 UUID 库，导出 SQL 检查结果，最后删除自己创建的库。

完成上述 package 和 classpath 步骤后，设置 CAMPAIGN_EVIDENCE_DIR 为源码树外新绝对目录，CAMPAIGN_PG_BIN 为 PostgreSQL 工具目录，再运行：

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

package 已编译测试类但未执行测试；此命令运行这些测试，实际使用打包后的应用 JAR。Surefire XML 位于 target/surefire-reports；子进程日志、阶段结果和 SQL 检查保存在证据目录。不要公开 Inbox 密钥、凭据或原始数据库导出。

九个数据库场景（含只改正文、保留审批摘要及版本的用例）分别在 INTERPRETED 和 COMPILED 模式执行，另有进程清理和 SQL 环境测试。

独立 SQL 检查实际草稿正文、摘要、版本、状态、发布 ID/键/数量及原回执字段与字节。内存中的回调及插入计数发生在事务提交前，只用于诊断，不能替代已提交 SQL 检查。
