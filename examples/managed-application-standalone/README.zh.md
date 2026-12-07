# 用户自有 Research 应用：Local 与 Managed

[English](README.md) | 简体中文

此独立 Maven 项目定义自己的 Agent、两个 READ 工具及 DeepSeek model。它消费公开 Longo artifacts，不使用仓库 parent POM。`ResearchAgent` 包含全部业务行为。`ResearchManagedFactory` 是公开 `ManagedApplicationFactory` 合同的薄 adapter，无需改动 Service 源码或增加 read/orders 分支。

示例搜索有界不可变 source catalog，并读取原始内容及 citation URI。绝不获取 source URL。`search_sources` 最多返回五个匹配项；`read_source` 返回一个原始 source。它刻意作为第二个普通应用和 Provider，区别于打包的文档查询/OpenAI 示例。

Local 业务示例使用受支持的应用入口。可选 Managed deployment 和 verification driver 也使用同版本内部 codec 进行精确 material 与 evidence 检查。这些属于第一方 verification helper，而非应用扩展 API。

如需在同一 Session 进行前两轮对话，先运行[嵌入式快速入门](../longo-example-harness/README.zh.md)。Research 示例进一步将应用业务代码与可选服务部署分离。Local driver 执行一个已接纳 Turn，其中包含多请求 model/tool loop；这些模型请求不是多个独立的对话 Turn。

公开的 [ManagedApplicationFactory](../../services/longo-service/src/main/java/io/github/ohyusu/longo/service/application/ManagedApplicationFactory.java) 是 deployment classpath 上受信任的应用作者。本例在完整内容保留于原始 definition 的 resource 上发布静态 READ 工具。Session READ 权限管理这些已发布 resource 的披露；它不授权访问任意外部数据库或私有服务。此 READ 示例不启用 dynamic contributor、question interaction、WRITE 工具或 tool-driven run completion。Factory 不是 sandbox，也不是远程加载的插件。

## 从 Local 开始

默认 POM 编译 `ResearchAgent`、`ResearchSpec` 和 `ResearchLocalMain`。其完整依赖图为 Local，不解析 CF、Service、Client、Skills 或 PostgreSQL artifact。业务实现和 definition 与可选 Managed build 共用。

Local 要求 **JDK 17+**。Maven 和应用使用匹配的 `JAVA_HOME`：

```sh
export JAVA_HOME=/absolute/path/to/jdk17-or-newer
export PATH="$JAVA_HOME/bin:$PATH"
```

Longo 是 Developer Preview snapshot；这些说明不假定已经发布到 Maven Central。从 Longo checkout 安装公开 Local 依赖图及 BOM：

```sh
./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-deepseek -am install -DskipTests
```

此步骤准备 artifact，不构成测试证据。下列命令在 checkout 外构建本独立项目的副本，并消费其打包 JAR。需要 Python 3.10+，不需要数据库或云凭据：

```sh
python3 scripts/verify_managed_application.py --local-only \
  --output /absolute/new/local-consumer \
  --java "$JAVA_HOME/bin/java" --maven "$PWD/mvnw"
```

真实 DeepSeek adapter 与自有 loopback SSE fixture 通信。检查要求三次模型请求、原始 search/read 两个结果，以及原始 duplicate-submit identity。它验证完整解析后的 Local 依赖图，而不是在 Managed build 后移除不想要的依赖。通过时在 `result.json` 写入 `"passed": true` 与 `"mode": "LOCAL_ONLY"`，并在 `evidence/` 和 `runtime/` 下保留精确命令、有序 JAR 及 digest。这是受控协议消费，不代表真实 Provider 质量或跨进程恢复。

`--output` 必须是 checkout 外尚不存在的目录。如果 artifact 安装至显式 Maven repository，使用 `--maven-repository /absolute/path/to/installed-maven-repository`。脚本清理其自有 provider 与生成的 credential；不创建 service、不检查数据库配置。

手动构建应用时，将此示例复制到 checkout 外，并在副本中运行：

```sh
mvn -B -ntp clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=runtime/lib
cp target/research-application-1.0.0.jar runtime/lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar
```

使用这些普通 JAR 的显式有序 classpath，运行 `example.research.ResearchLocalMain <definition-file> <model-credential-file> <prompt-file> <new-result-file>`。driver 检查 Service、CF 和 PostgreSQL class 均不存在。其 handle 使用与 Managed client 相同的 typed Session API。

### 为后续对话 Turn 保留 Local owner

[ResearchLocalMain](src/main/java/example/research/ResearchLocalMain.java) 在 try-with-resources scope 中拥有一个 `ResearchAgent` 和一个 `HarnessAgent`。Harness 借用 model 和 tools；Harness owner 关闭后，`ResearchAgent.close()` 关闭自己的 DeepSeek model。示例保留原 SUBMIT key，验证重复提交返回同一 Turn。它不在新进程中重开该 Turn。

要进行另一对话 Turn，应保持同一 owner 和 Session 存活，等待前一 Turn 的 terminal observation，再以新 command key 提交新输入，如嵌入式快速入门所示。不要为每个输入新建 Harness 并期望恢复先前 authority。`SessionHandle.close()` 仅解除观察者连接，既不关闭 Session，也不补充 capacity。Local owner 在其生命周期最多接纳 64 个 Session；共享 Session API 默认每 Session 累计接纳 128 个 Turn，CREATE 可设更低上限。每 Turn 的执行预算相互独立，并在接纳时固定。精确上限及清理职责参见 [Local 生命周期预算与所有权](../local-session-standalone/README.zh.md#local-生命周期预算与所有权)。

打包 Local 检查证明依赖隔离及受控协议路径，不测量新用户首次成功接入耗时、真实任务质量或总模型费用。

## 需要恢复能力时增加 Managed

准备和运行 Managed 应用需要 **JDK 21+**、[配套的 CompileFlow 依赖](../../integrations/compileflow/README.zh.md)，以及一个明确指定的 PostgreSQL 数据库。准备制品之前，请切换到相应的 Java 版本。在 Longo 仓库根目录执行：

```sh
./mvnw -B -ntp -pl longo-bom -am install -DskipTests
./mvnw -B -ntp -Pcompileflow-durable \
  -pl services/longo-service,services/longo-client,models/longo-deepseek \
  -am install -DskipTests
```

在此示例全新的外部副本中，显式选择 `managed` profile：

```sh
mvn -B -ntp -Pmanaged clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=runtime/lib
cp target/research-application-1.0.0.jar runtime/lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar
```

该 profile 加入 Service、Client 和 Skills，编译 Managed 与 promotion entrypoint。下文普通 verification mode 自动选择该 profile。Local 与 Managed 分别使用全新输出目录；`clean` 删除陈旧编译 class，同时 `runtime/lib` 也必须是新目录，以免保留另一 profile 的依赖。

- 准备：`example.research.ResearchManagedMain prepare <definition-file> <new-bundle>`。
- 不打开应用资源的 inspect：`example.research.ResearchManagedMain inspect <bundle>`。
- 显式 source migration：`example.research.ResearchManagedMain admin-install <install-config>`。
- 运行 HTTP 与 worker：`example.research.ResearchManagedMain serve <host-config>`。

preparation 使用打包后的应用，绝不使用 `target/classes`，并使用精确有序 classpath 而非通配符迭代。verifier 记录 `local.classpath` 与 `managed.classpath`。Managed 仍为 PREVIEW；profile 选择依赖与入口，不授予生产资格。

### 强审批 WRITE 有独立运行时边界

为此 READ 应用选择 `managed` 不会启用审批驱动的业务写入。同一公开 `ManagedApplicationFactory` 支持显式 `BusinessWrite` 声明及原始 `ManagedBusinessAdapter` instance。`ManagedApplications.businessAssembly` 将它们安装到 `PostgresManagedBusinessRuntime`，使用声明 `BUSINESS_OPERATIONS` 的 `pg-session` profile、独立 ACTIVE runtime qualification，以及原始固定 resource 与 receipt 合同。独立应用参见[业务 WRITE 消费者](../campaign-publish-consumer/MANAGED.zh.md)。

[PostgresDurableAgentApplication.requireManagedRuntime](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresDurableAgentApplication.java) 要求原始 profile 选中的 runtime：Business、Workspace 或固定 Refund reference。它检查精确 Session binding、受保护 material store、interaction material owner 及 effect disclosure owner。仅加入 `EffectKind.WRITE` 不授予这些合同中的任何一项。业务 target 必须将实际 mutation 与永久原始 receipt 原子绑定；其现有 Operations proof resolver 查询该 receipt，不执行另一 WRITE。Research 示例及验证仍限制在其声明的 READ 路径，不授予生产资格。

## Definition 与 Host 配置

应用 definition 为 schema `cfa.research-agent/v1` 的严格 JSON：

```json
{
  "schema": "cfa.research-agent/v1",
  "definitionVersion": "research-v1",
  "instructions": "Use the published sources and preserve their citation URIs.",
  "model": {
    "endpointUri": "https://api.deepseek.com/v1",
    "endpointAuthorityId": "deepseek",
    "accountId": "my-account",
    "modelId": "YOUR_SUPPORTED_MODEL",
    "credentialAuthorityId": "host-secrets",
    "credentialLogicalId": "research-model"
  },
  "modelResponseWindowMillis": "30000",
  "toolTimeoutMillis": "10000",
  "sources": {
    "policy": {"title": "Retention policy", "uri": "https://example.org/policy", "text": "The retention period is 30 days."}
  }
}
```

数据在 Release 中原样保留，并绑定 factory artifact、完整有序 runtime JAR 闭包，以及声明的 model/tool 行为。preparation 仅调用 `describe`，无需 secret，不打开 model client。仅在原始闭包与声明匹配已安装应用后才调用 `open`。source definition 限制为 1 MiB、1–128 个 source；此 author 最多支持 16 个静态 READ tool 和 16 个已发布 resource。opening 时核验 model 的精确 runtime class、id 和 capability，以及每个 tool 的完整 spec、effect 和 timeout。

当前 host schema 为 `cfa.managed-read-host/v1`。要求 `mode: "PREVIEW"`、source scope 和 execution scope、PostgreSQL source config、inbox/material encryption key、精确 prepared release bundle、默认 release、独立 business/management authentication 及 loopback listen address。每个 release config 包含 `credentials: [{"authorityId":"host-secrets","logicalId":"research-model","secret":{"env":"RESEARCH_MODEL_KEY"}}]`。logical reference 必须精确匹配该 Release；未知或额外 reference 均拒绝。secret 可来自环境变量或私有普通文件，绝不能写入 definition 或 Release。

若为新建 Session 启用 Session update 与 Turn pause control，加入 `"sessionControls":{"maxSessionUpdates":"8","maxSessionPauseCauses":"8"}`。两字段均为必填 canonical 无符号十进制字符串；update 接受 0–65536，累计 pause cause 接受 0–1024。正数独立声明 `SESSION_UPDATES` 或 `TURN_PAUSE`；零表示不声明该能力。两值不可同时为零；两项都不需要时省略 `sessionControls`。已有 Session 保留原 CREATE profile；修改 host config 不会升级它们或授予生产资格。pause 与 resume 还要求各自的 business authentication 权限。

同一 schema 接受可选 `sessionForks` 和 `children` 声明。Fork bounds 独立于 Session controls 启用 `SESSION_FORKS`。Child 声明使用 `serve-children` 入口。可选 Session controls 与 Fork bounds 仅作用于 parent；每个 target 单独声明 Publication 与一次用于初始配置的 update，后续 goal 必须原样复用该配置。每项存在的声明均采用闭合结构和显式上限；省略 parent 声明不会增加 parent capability。

verifier 使用生成的 credential 写出完整可工作的 host-config 示例。`admin-install` 接受独立 `cfa.managed-read-install/v1` 文件，仅有 `schema` 和 `source`。它对部署方显式提供的数据库应用现有 migration；既不创建 database/role，也不作为 `serve` 的一部分运行。

Managed host 拥有有界 source connection pool（最多 16 个连接、两个 idle、borrow timeout 三秒）。物理连接保留三秒 connect timeout 和 20 秒 socket timeout。应用借用该 source；host 在 HTTP server、worker 和应用资源之后关闭它。administrative installation 拥有并关闭自己的独立 pool。

application factory 是受信任应用代码，而非 sandbox。其 constructor/`describe` 不得有 I/O；若 `open` 失败须清理部分打开的资源。成功的 `Instance` 向 service 提供一个明确 cleanup owner。此 Research 示例中 Session-owner READ 授权完整已发布 resource。对于受保护的在线业务 resource，同一公开 author 合同要求显式 resource 声明、可信 callback 和当前 target authority；见[企业 READ 消费者](../enterprise-read-standalone/README.zh.md)。

## 独立验证

```sh
LONGO_PACKAGE_TEST_URL=jdbc:postgresql://127.0.0.1:PORT/ISOLATED_DATABASE \
LONGO_PACKAGE_TEST_USER=SOURCE_LOGIN \
LONGO_PACKAGE_TEST_PASSWORD=... \
python3 scripts/verify_managed_application.py --output /absolute/new/external-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql
```

脚本拥有自己的 output directory、provider fixture 和应用进程；PostgreSQL 生命周期属于调用者。它在 checkout 外构建独立 POM，检查精确 JAR 来源，证明 preparation/invalid closure 不联系 provider，并通过 Local 和 Managed 执行相同 Research 业务代码。真实 DeepSeek adapter 在每种 mode 下接收三次 SSE response；fixture 在后续请求中检查原 ToolCall ID 和原 catalog 两个结果。Managed 随后在全新 JVM 重启，恢复原 CREATE/SUBMIT receipt 及精确 output material，不产生另一 provider call 或 native Run。未声明 credential 在 Session admission 前失败。

这是受控协议与应用消费 oracle。不测量真实模型任务质量，不授予生产资格，不宣称 WRITE authority 或证明二进制升级兼容性。PREVIEW 仍为显式。

## Managed pause 与重启验证

安装上述当前 artifact 后，通过 `LONGO_PACKAGE_TEST_URL`、`LONGO_PACKAGE_TEST_USER` 和 `LONGO_PACKAGE_TEST_PASSWORD` 提供全新隔离的 loopback PostgreSQL database。密码保留在环境中；命令不接收 database secret。使用含 `java`、`javac` 与 `jar` 的 JDK installation（Managed host 要求 JDK 21 或以上）：

```sh
export LONGO_PACKAGE_TEST_URL=jdbc:postgresql://127.0.0.1:PORT/ISOLATED_DATABASE
export LONGO_PACKAGE_TEST_USER=SOURCE_LOGIN
# Set LONGO_PACKAGE_TEST_PASSWORD in the environment before running.
python3 scripts/verify_managed_application.py --pause-only \
  --output /absolute/new/external-pause-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql \
  --maven-repository /absolute/path/to/installed-maven-repository
```

`--output` 必须是 checkout 外全新目录；若已安装 artifact 位于 Maven 已配置 repository，`--maven-repository` 可省略。verifier 应用 source migration，但不创建或停止 PostgreSQL。它拥有并停止自己的 provider fixture 和 service process。

此 mode 从独立 POM 构建原 Research 应用，在创建 Session 前声明 Session update 和 Turn pause control。首个实际 Tool 完成后持有第二个 provider response，以同一个 pause key 并发提交八个请求，再提交一个不同 cause，然后让已接纳 response settle 到 PAUSED。三个不同 service JVM 使用同一 Release bundle、database 和 encryption key：第二个移除原 actor 的 RESUME 权限，在允许读取的同时必须拒绝 release；第三个恢复 grant 并释放各原 cause。仅释放第一个 cause 必须仍保持 Turn 暂停。这检查在 restart 时生效的权限变化，而非 live permission reload。

HTTP consumer 单独编译，从自有 JAR 运行，恰有四个依赖 JAR：API、Protocol、Client 及 Protocol 声明的 Jackson Core dependency。除基础进程设置外，其环境仅包含 HTTP business token；不接收 database credential、model credential 或 host encryption key。它持久化原 canonical CREATE/SUBMIT/pause/release receipt，在后续 client JVM 重建其 identity，并对照 authenticated command read 核验字节。verifier 独立将这些字节与 source database 比较，并检查 native hold、已结算普通 lease 和全部 Tool dispatch attempt。最终所需计数为一个 Session、一个 Turn、一个 native Run、三次模型调用和两次 Tool dispatch。

结果和精确命令写入 `result.json` 与 `evidence/`，包括 client receipt、source snapshot、provider observation 和 JAR hash。通过与否由该次 Run 的结果判定。真实 DeepSeek adapter 消费受控 SSE response；这验证协议、应用行为和 pause recovery，不代表真实模型质量或生产资格。

## Managed effect review 与 crash recovery

使用相同显式 PostgreSQL 环境变量及全新隔离 database，从 Longo checkout 运行：

```sh
python3 scripts/verify_managed_application.py --review-only \
  --output /absolute/new/external-review-directory \
  --java "$JAVA_HOME/bin/java" --maven /absolute/path/to/longo/mvnw \
  --psql psql --maven-repository /absolute/path/to/installed-maven-repository
```

repository 必须包含匹配的 Longo BOM 以及已安装的 application/service dependency。
verifier 持有第二个真实 provider response，通过现有 native API 将原已开始 native effect 标记为待 review，并检查公开 `BLOCKED/EFFECT_REVIEW_REQUIRED`。它只杀死自有首个 service process group，确认退出，丢弃被持有的 response，并针对同一 store 启动第二个 service JVM。原 receipt、固定 snapshot page 和完整 event prefix 必须存续，且不产生另一 dispatch。显式经审计 `FAIL_RUN` 随后将原 Turn 结束为 `FAILED`；不宣称未执行或已回滚。

公开 consumer 仍只有四个 client dependency 与其 HTTP token。独立私有 verifier driver 拥有测试 fault/operator authority；不创建 runtime，只经现有 API 改变 native state。只读 SQL 将公开 event 匹配原始存储事实位置：当前 read cut 可以晚于其覆盖的 review event。

受控 crash-recovery case 要求一个原 Session、Turn 和 Run，不重复 Tool dispatch。它不授予生产部署或真实模型质量资格。

## 持续观察验证

使用与 pause verifier 相同的环境及全新隔离 database，然后运行：

```sh
python3 scripts/verify_managed_application.py --observation-only \
  --output /absolute/new/external-observation-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql \
  --maven-repository /absolute/path/to/installed-maven-repository
```

独立四依赖 HTTP client 在两个 Session 中提交 40 个 Turn，配合并发 observer 和 160 次 read。它保留 32 个显式 snapshot，验证第 33 个被拒绝但普通 Turn read 仍有效，并在 control 变化与全新 service JVM 后比较原 output/effect page。普通 Turn collection 不消耗 snapshot slot 或 per-read retained row。此检查有 240 秒限制；保存的 cursor 保留原 300 秒 expiry。预期业务调用为 120 次 provider call 和 80 次 Tool dispatch。独立只读 phase 必须保持 authority fact 和 retained material root 不变。

Collection cursor 是 opaque、authenticated，且保留原 expiry。不支持或无效 cursor 经 observation error boundary 拒绝；client 不得制造或升级 cursor。

client 写出有界 API/phase timing record 与安全错误分类。可选 `--observation-runtime-manifest` 选择已记录验证所用、经 hash 检查的 runtime；省略时保持默认 Maven build。每次新 Run 使用全新 output directory 和 validation database，并保留原 workload 和 deadline。

## 已审查 Skill 的晋级与执行撤销

已审查 Skill 的入口为 `SkillPromotionHost`，配合用于不可变捕获的 `SkillPromotionMaterials` 和用于公开 HTTP 消费的 `SkillPromotionClient`。它在原 READ profile 上组合显式 `REVIEWED_SKILLS`、`SESSION_UPDATES` 和 `TURN_PAUSE` capability。普通 `ResearchManagedMain serve` PREVIEW 配置不启用已审查 Skills。

Java 集成按以下顺序进行：

1. 使用 `SkillSnapshot.capture` 捕获声明的 package root，随后保留 `SkillSnapshotCodec` manifest bytes 及每个 referenced chunk。`SkillReview` 固定该 snapshot、review policy、loader artifact/ABI 和实测 runtime；其 findings 需要实际 review evidence。Host 的 independent-author 声明不能证明文字从未复制自模型。此处不支持已知来自 Session/Memory 的 origin。
2. 向 `ManagedApplications.prepare(factory, definition, inputs)` 传入 `new SkillPublicationInputs(snapshot, policy, review, evidence)`，写出返回的 bundle。重启时使用 `load(factory, bundle)` 和 `open(prepared, factory, credentials, scope)`；各返回的 `Opened` owner 保持存活直到 worker 停止。loading 恢复原始 package bytes，即使 authoring directory 已改变或消失。
3. 可信第一方 Host 使用 `RegisteredManagedExecutionHost.createReviewed(...)`，传入原 publication、execution domain、material scope、实际 `MeasuredRuntime`、可信 `RuntimeQualificationReader` 及精确 Release-to-compatibility/deployment-evidence map。每项 ACTIVE qualification 必须覆盖同一 deployment evidence；profile 的 `qualificationRef` 为该 evidence digest。review 或 `deploymentEvidence(...)` 自身均不授予 qualification。默认 `create(...)` 拒绝此 reviewed-Skill 路径。
4. 通过 `ManagementClient` 读取 `policy()`，使用 `replacePolicy(new ReleaseAdmissionPolicyUpdate(expectedRevision, releaseRef, admittedReleases), originalKey)` 晋级或回滚。新 Session 选择 default；已有 Session 保留原 Release。紧急撤回使用 `executionEligibility(releaseRef)`，再调用 `revokeExecution(new ReleaseExecutionRevocationRequest(expectedExecutionRevision, releaseRef), originalKey)`。revocation 有独立权限和 revision，不能通过改变 publication policy 撤销。保留原 request/key；`Unconfirmed` response 要求经 `command(originalKey)` 恢复，而非生成新 command identity。

安装当前 artifact 后，使用上文验证说明中的数据库环境变量。下列每次调用均要求其**自有全新隔离 database**及 checkout 外新输出目录：

```sh
python3 scripts/verify_skill_promotion.py --smoke-only \
  --output /absolute/new/skill-smoke \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql

# Select a different fresh database before the full run.
python3 scripts/verify_skill_promotion.py \
  --output /absolute/new/skill-full \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql
```

两者均接受 `--maven-repository` 指定已安装 artifact。脚本拥有 application/provider process，应用 source migration，将 PostgreSQL 生命周期留给调用者。Smoke 目标为 R1 → R2 → R1 和原 Session follow-up（八次 provider request、四次 READ entry）。Full 加入 queued 和 already-sent response revocation、lost-ACK 原 key 恢复、权限分离与全新 JVM identity 恢复（十次 provider request、四次 READ entry）。重新接纳永久撤销的 Release 是原 key 的已知 409 RELEASE_ALREADY_REVOKED / NOT_ACCEPTED_THIS_ATTEMPT 拒绝。

fixture 仅针对明确检查过的 clean deployment 和受控 SSE provider 签发 `INTEGRATION_TEST_ONLY` qualification。不授予生产资格、WRITE authority、真实模型质量证据或 mixed-writer online-upgrade compatibility。stopped-cutover deployment 还需可信 owner-exit evidence；此 verifier 不为该拓扑授予资格。
