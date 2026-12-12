# Research 应用：从 Local 接入到 Managed 部署

[English](README.md) | 简体中文

这个独立 Maven 应用定义自己的 Agent、两个只读工具和 DeepSeek 模型。`ResearchAgent` 实现业务逻辑，`ResearchManagedFactory` 通过公开的 `ManagedApplicationFactory` 接口接入 Managed 服务。不需要继承 Longo 仓库的 POM，也不需要修改服务端源码。

Agent 在有大小上限的固定资料目录中搜索和阅读。它不会访问资料中记录的 URL。`search_sources` 最多返回五条匹配资料，`read_source` 返回一份原始资料及其引用 URI。与安装包中的文档查询示例相比，这是使用另一套业务逻辑和模型服务的独立应用。

Local 示例使用公开应用接口。Managed 的测试程序还使用同版本内部编解码器核对材料与执行记录；应用不应依赖这些内部测试类型。

如果想先体验同一个会话里的两轮对话，请运行[嵌入式快速入门](../longo-example-harness/README.zh.md)。本例将业务逻辑与可选服务部署分开，Local 程序只提交一个 Turn，其中包含多次模型和工具调用。一次模型调用不是一轮独立对话。

[ManagedApplicationFactory](../../services/longo-service/src/main/java/io/github/ohyusu/longo/service/application/ManagedApplicationFactory.java) 是部署 classpath 上的可信应用代码。本例的只读工具访问发布定义中完整保留的资料，会话 READ 权限可以控制这些资料的披露，但不授权访问任意外部数据库或私有服务。本例不启用动态上下文提供方、提问交互、写入工具或结束型工具。Factory 不是沙箱，也不是远程插件加载器。

## 从 Local 开始

默认 POM 编译 `ResearchAgent`、`ResearchSpec` 和 `ResearchLocalMain`。依赖只包含 Local 所需模块，不引入 CompileFlow、Service、Client、Skills 或 PostgreSQL。Managed 模式复用相同的业务定义和实现。

Local 需要 **JDK 17+**。Maven 和应用使用同一 Java 安装：

```sh
export JAVA_HOME=/absolute/path/to/jdk17-or-newer
export PATH="$JAVA_HOME/bin:$PATH"
```

当前是开发者预览版，以下步骤不依赖 Maven Central 上已经发布的制品。在 Longo 仓库根目录安装 Local 所需制品和 BOM：

```sh
./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-deepseek -am install -DskipTests
```

安装后，可以运行独立消费者验证。脚本在仓库外构建应用副本，并实际使用打包后的 JAR。需要 Python 3.10+，不需要数据库或付费模型密钥：

```sh
python3 scripts/verify_managed_application.py --local-only \
  --output /absolute/new/local-consumer \
  --java "$JAVA_HOME/bin/java" --maven "$PWD/mvnw"
```

真实 DeepSeek 适配器连接脚本创建的本地 SSE 测试服务。测试要求三次模型请求、原始搜索及读取结果、重复提交返回原 Turn，并检查整个 Local 依赖集合，而不是先构建 Managed 再删去不需要的依赖。通过时，`result.json` 包含 `"passed": true` 及 `"mode": "LOCAL_ONLY"`；`evidence/` 和 `runtime/` 保存实际命令、JAR 顺序与摘要。它验证协议接入，不评估真实模型质量或跨进程恢复。

`--output` 必须是仓库外尚不存在的目录。制品安装到自定义 Maven 仓库时，加上 `--maven-repository /absolute/path/to/installed-maven-repository`。脚本自行清理测试服务及生成的凭据，不创建 Managed 服务，也不读取数据库配置。

手动构建时，将示例复制到仓库外，在副本目录运行：

```sh
mvn -B -ntp clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=runtime/lib
cp target/research-application-1.0.0.jar runtime/lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar
```

将这些普通 JAR 按明确顺序加入 classpath，运行 `example.research.ResearchLocalMain <definition-file> <model-credential-file> <prompt-file> <new-result-file>`。程序检查 Service、CompileFlow 和 PostgreSQL 类未进入 Local classpath；会话句柄使用与 Managed 客户端相同的类型化 Session API。

### 为后续对话 Turn 保留 Local owner

[ResearchLocalMain](src/main/java/example/research/ResearchLocalMain.java) 通过 try-with-resources 管理一个 `ResearchAgent` 和一个 `HarnessAgent`。Harness 借用模型和工具，先关闭 Harness，再由 `ResearchAgent.close()` 关闭自有 DeepSeek 模型。示例保存原 SUBMIT 键，重复提交返回同一个 Turn，不会在新进程中恢复该 Turn。

继续对话时，保持原 Harness 和 Session 存活，等待上一轮到达终态，再用新命令键提交下一轮输入。不要为每个输入重新创建 Harness，并期待恢复旧会话。`SessionHandle.close()` 只解除观察连接，不关闭 Session 或退还容量。一个 Local owner 在其生命周期内最多接纳 64 个会话；每个会话默认累计接纳 128 个 Turn，可以在 CREATE 时设置更低上限。各 Turn 的执行预算独立，并在受理时固定。详见[Local 生命周期预算与所有权](../local-session-standalone/README.zh.md#local-生命周期预算与所有权)。

上述检查不涉及接入耗时、真实任务效果或实际模型费用。

## 需要恢复能力时增加 Managed

准备和运行 Managed 应用需要 **JDK 21+**、[配套 CompileFlow 依赖](../../integrations/compileflow/README.zh.md)，运行时还需要显式指定的 PostgreSQL 数据库。在 Longo 仓库根目录使用对应 JDK 安装制品：

```sh
./mvnw -B -ntp -pl longo-bom -am install -DskipTests
./mvnw -B -ntp -Pcompileflow-durable \
  -pl services/longo-service,services/longo-client,models/longo-deepseek \
  -am install -DskipTests
```

在新的独立应用副本中选择 `managed` Maven profile：

```sh
mvn -B -ntp -Pmanaged clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=runtime/lib
cp target/research-application-1.0.0.jar runtime/lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar
```

该 profile 增加 Service、Client、Skills 依赖，并编译 Managed 及 Skill 发布策略入口。下面的 Managed 验证模式会自动选择它。使用配套依赖构建的同一 Maven 仓库（设置 `MAVEN_ARGS` 或显式传入 `-Dmaven.repo.local`）。Local 和 Managed 使用不同的新输出目录；除了执行 Maven clean，还要使用新的 `runtime/lib`，防止另一种模式的依赖残留。使用隔离仓库时，验证脚本需显式传入 `--maven-repository`。

- 准备发布：`example.research.ResearchManagedMain prepare <definition-file> <new-bundle>`。
- 检查发布：`example.research.ResearchManagedMain inspect <bundle>`，不打开应用资源。
- 安装数据库迁移：`example.research.ResearchManagedMain admin-install <install-config>`。
- 启动 HTTP 服务及工作进程：`example.research.ResearchManagedMain serve <host-config>`。

准备发布时使用打包后的 JAR 和明确有序的 classpath，不使用 `target/classes` 或通配符。验证脚本保存 `local.classpath` 与 `managed.classpath`。选择 Managed profile 只会改变依赖和可用入口，不会取得生产资格。

### 强审批 WRITE 有独立运行时边界

此 READ 应用选择 `managed` 后仍只有读取能力。如果需要经过审批的业务写入，应显式声明 `BusinessWrite`，提供原 `ManagedBusinessAdapter` 实例。`ManagedApplications.businessAssembly` 将它们装配至 `PostgresManagedBusinessRuntime`，要求声明 `BUSINESS_OPERATIONS` 的 `pg-session` profile、独立 ACTIVE 运行时资格，以及固定的资源与回执契约。见[业务 WRITE 示例](../campaign-publish-consumer/MANAGED.zh.md)。

[PostgresDurableAgentApplication.requireManagedRuntime](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresDurableAgentApplication.java) 检查实际运行时是否匹配原 profile（Business、Workspace 或固定 Refund 实现），还检查会话绑定、受保护的材料存储、交互材料所有者及披露检查。仅将工具设为 `EffectKind.WRITE` 不会获得这些能力。业务系统须原子提交实际修改和永久原回执；Operations 通过查询原回执进行恢复，而不是重新写入。Research 示例只验证其 READ 路径。

## 应用定义与宿主配置

应用定义使用严格 JSON，schema 为 `cfa.research-agent/v1`：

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

资料原样保存在 Release 中。发布记录还绑定 factory 制品、完整有序运行时 JAR 和声明的模型/工具行为。准备发布只调用 `describe`，无需凭据，也不创建模型客户端。只有原 JAR 集合及声明与已安装应用匹配后才调用 `open`。定义最多 1 MiB，包含 1–128 份资料；此 author 契约最多支持 16 个静态 READ 工具和 16 个已发布资源。打开应用时核对模型的实际类、ID、能力，以及每个工具的完整声明、外部影响类型和超时。

宿主配置使用 `cfa.managed-read-host/v1`。需要 `mode: "PREVIEW"`、source scope 和 execution scope、PostgreSQL 连接、Inbox/材料加密密钥、确切发布包、默认 Release、独立业务及管理认证、本地回环监听地址。每个 Release 的凭据配置示例为 `credentials: [{"authorityId":"host-secrets","logicalId":"research-model","secret":{"env":"RESEARCH_MODEL_KEY"}}]`。逻辑引用必须与发布声明一致，未知或额外引用均拒绝。密钥来自环境变量或私有普通文件，不写入定义或 Release。

若要为新会话启用会话更新或 Turn 暂停，添加 `"sessionControls":{"maxSessionUpdates":"8","maxSessionPauseCauses":"8"}`。两个字段均为必填的规范无符号十进制字符串，更新上限范围 0–65536，累计暂停原因上限范围 0–1024。正数分别声明 `SESSION_UPDATES`、`TURN_PAUSE`；零表示不启用。两者不可同时为零，不需要时省略整个配置。已有 Session 保留创建时的 Profile；修改宿主配置不会升级旧会话，也不会获得生产资格。暂停及恢复需要各自业务权限。

同一 schema 支持可选 `sessionForks` 和 `children`。分支上限独立启用 `SESSION_FORKS`；Child 使用 `serve-children` 入口。父 Session 的控制和 Fork 配置只作用于父会话；每个子任务目标独立声明 Publication 及初次配置更新，后续 goal 使用原配置。各声明只接受规定字段和显式上限；省略父配置不会自动启用能力。

验证脚本生成可用的宿主配置示例。`admin-install` 接受独立 `cfa.managed-read-install/v1` 文件，只含 `schema` 和 `source`，对指定数据库应用现有迁移，不创建数据库或角色，也不会在 `serve` 时自动执行。

Managed 宿主管理有界数据源连接池（最多 16 个连接、两个空闲连接、三秒借用超时），物理连接使用三秒连接及 20 秒 socket 超时。应用借用数据源；宿主在 HTTP、工作进程及应用资源停止后关闭它。数据库安装程序管理自己独立的连接池。

应用 factory 是可信代码，不是沙箱。构造器和 `describe` 不执行 I/O；`open` 失败时清理已创建的部分资源，成功时通过 `Instance` 交付明确的资源关闭对象。本例的会话所有者 READ 权限覆盖完整发布资料；受保护的在线业务资源仍需要明确资源声明、可信回调及当前目标权限，见[企业 READ 示例](../enterprise-read-standalone/README.zh.md)。

## 独立验证

```sh
LONGO_PACKAGE_TEST_URL=jdbc:postgresql://127.0.0.1:PORT/ISOLATED_DATABASE \
LONGO_PACKAGE_TEST_USER=SOURCE_LOGIN \
LONGO_PACKAGE_TEST_PASSWORD=... \
python3 scripts/verify_managed_application.py --output /absolute/new/external-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql
```

脚本管理新输出目录、本地模型测试服务及应用进程，数据库由调用方管理。它在仓库外构建独立 POM，检查 JAR 来源，确认准备发布或 JAR 集合不匹配时不会访问模型服务，并分别运行同一业务逻辑的 Local 和 Managed 版本。每种模式通过真实 DeepSeek 适配器接收三次受控 SSE 响应；测试服务核对后续请求中的原工具调用 ID 和两份原资料结果。Managed 随后在新 JVM 中恢复原 CREATE/SUBMIT 回执及输出材料，不新增模型调用或原生 Run。未声明的凭据在 Session 受理前被拒绝。

这些是受控协议及应用测试，不能证明生产资格、真实模型效果、写入权限或二进制升级兼容性。

## Managed pause 与重启验证

使用已安装的匹配制品及新的隔离 PostgreSQL 数据库。通过 `LONGO_PACKAGE_TEST_URL`、`LONGO_PACKAGE_TEST_USER`、`LONGO_PACKAGE_TEST_PASSWORD` 配置连接，密码保留在环境中。Managed 需要包含 java、javac、jar 的 JDK 21 或以上：

```sh
export LONGO_PACKAGE_TEST_URL=jdbc:postgresql://127.0.0.1:PORT/ISOLATED_DATABASE
export LONGO_PACKAGE_TEST_USER=SOURCE_LOGIN
# Set LONGO_PACKAGE_TEST_PASSWORD in the environment before running.
python3 scripts/verify_managed_application.py --pause-only \
  --output /absolute/new/external-pause-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql \
  --maven-repository /absolute/path/to/installed-maven-repository
```

输出目录必须位于仓库外且不存在，使用 Maven 默认仓库时可省略 `--maven-repository`。验证器执行数据库迁移，不创建或停止 PostgreSQL，只管理自己的测试模型及服务进程。

此模式在创建 Session 前声明更新和暂停能力。第一个工具完成后，暂时挂起第二次模型响应，使用同一 pause 键并发提交八次请求，再提交另一个暂停原因，随后允许原响应结算，使 Turn 进入 PAUSED。三个服务 JVM 使用同一发布包、数据库和密钥：第二个撤销原操作者 RESUME 权限，仍允许读取但拒绝释放；第三个恢复权限，分别释放原暂停原因。仅释放第一个原因后，Turn 必须继续暂停。这验证重启时生效的权限变化，不验证运行中的权限热更新。

HTTP 客户端独立编译为 JAR，只依赖 API、Protocol、Client 和 Protocol 声明的 Jackson Core。除基本环境外只接收 HTTP 业务 token，不接收数据库、模型或宿主加密密钥。客户端保存规范 CREATE/SUBMIT/pause/release 原回执，在新 JVM 中读取并核对其字节；验证程序另通过数据库检查原回执、原生暂停、已结算租约及所有工具派发。预期最终只有一个 Session、一个 Turn、一个原生 Run、三次模型调用和两次工具派发。

`result.json` 和 `evidence/` 保存实际命令、回执、数据库快照、模型观察及 JAR 摘要。以当次报告判定，不把受控 SSE 测试当作真实模型质量或生产部署证明。

## Managed effect review 与崩溃恢复

使用相同数据库环境变量、新隔离数据库及新输出目录：

```sh
python3 scripts/verify_managed_application.py --review-only \
  --output /absolute/new/external-review-directory \
  --java "$JAVA_HOME/bin/java" --maven /absolute/path/to/longo/mvnw \
  --psql psql --maven-repository /absolute/path/to/installed-maven-repository
```

本地 Maven 仓库必须包含匹配 BOM 和应用/服务依赖。验证程序暂时挂起第二次真实适配器请求，通过原生 API 将已开始的 Effect 标记为需要核验，检查公开状态为 `BLOCKED/EFFECT_REVIEW_REQUIRED`。只终止其自有第一个服务进程组并确认退出，丢弃挂起响应，使用原存储启动第二个服务 JVM。原回执、固定快照页及事件前缀必须恢复，不能再次派发。最后显式提交经审计的 `FAIL_RUN`，结束原 Turn 为 `FAILED`；这不代表外部操作未执行或已回滚。

公开消费者仍只有四个客户端依赖及 HTTP token。独立私有验证程序拥有测试故障及运维权限，只通过现有原生 API 修改状态，不创建第二运行时。只读 SQL 将公开事件对应到原存储位置；当前读取位置可以晚于其覆盖的核验事件。

测试要求原 Session、Turn、Run 各一个，无重复工具派发。

## 持续观察验证

使用暂停验证的相同环境及新的隔离数据库：

```sh
python3 scripts/verify_managed_application.py --observation-only \
  --output /absolute/new/external-observation-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql \
  --maven-repository /absolute/path/to/installed-maven-repository
```

独立 HTTP 客户端在两个 Session 中提交 40 个 Turn，执行并发观察及 160 次读取。保留 32 个显式快照后，第 33 个必须被拒绝，普通 Turn 读取仍可用；控制变化及新服务 JVM 启动后，比较原输出及 Effect 页。普通 Turn 列表不占快照名额，也不产生每次读取的持久记录。测试限制 240 秒，已保存游标仍使用原 300 秒有效期。预期 120 次模型调用及 80 次工具派发。另一个只读阶段必须不改变执行记录及保留材料的根引用。

集合游标是不透明且经过认证的值，使用原有效期。无效或不受支持的游标会产生观察错误；客户端不能自行生成或升级。

客户端保留有限 API/阶段耗时和安全错误分类。可用 `--observation-runtime-manifest` 指定经摘要验证的运行时，否则使用默认 Maven 构建。每次运行使用新输出目录、独立数据库，并保留原工作负载和截止时间。

## 已审查 Skill 的晋级与执行撤销

`SkillPromotionHost` 装配已审查 Skill，`SkillPromotionMaterials` 捕获不可变材料，`SkillPromotionClient` 调用公开 HTTP 接口。在原 READ profile 上显式启用 `REVIEWED_SKILLS`、`SESSION_UPDATES`、`TURN_PAUSE`。普通 `ResearchManagedMain serve` PREVIEW 不包含已审查 Skill。

接入步骤：

1. 使用 `SkillSnapshot.capture` 捕获声明的包目录，保存 `SkillSnapshotCodec` 清单原字节和所有引用块。`SkillReview` 固定快照、审查策略、加载器制品/ABI 和实测运行时，审查结论需要真实证据。仅声明独立作者不能证明内容从未来自模型；此处不支持已知由 Session/Memory 派生的来源。
2. 将 `new SkillPublicationInputs(snapshot, policy, review, evidence)` 传给 `ManagedApplications.prepare(factory, definition, inputs)`，保存返回的发布包。重启使用 `load(factory, bundle)`、`open(prepared, factory, credentials, scope)`；保持各 `Opened` 资源存活直至工作进程停止。加载使用原包字节，不依赖已经改变或删除的作者目录。
3. 可信 Host 调用 `RegisteredManagedExecutionHost.createReviewed(...)`，提供原发布、执行域、材料范围、实际 `MeasuredRuntime`、可信 `RuntimeQualificationReader`，以及 Release 对应的兼容性及部署证据。ACTIVE 资格须覆盖同一部署证据；Profile 的 `qualificationRef` 为其摘要。Skill 审查和 `deploymentEvidence(...)` 本身不授予资格，默认 `create(...)` 拒绝该路径。
4. 用 `ManagementClient.policy()` 读取策略，调用 `replacePolicy(new ReleaseAdmissionPolicyUpdate(expectedRevision, releaseRef, admittedReleases), originalKey)` 切换默认版本或回滚。新 Session 选择默认 Release，旧会话保留原 Release。紧急撤销先读 `executionEligibility(releaseRef)`，再调用 `revokeExecution(new ReleaseExecutionRevocationRequest(expectedExecutionRevision, releaseRef), originalKey)`。撤销有独立权限及版本，修改发布策略无法撤回。保存原请求和命令键；`Unconfirmed` 时通过 `command(originalKey)` 查询原命令，不换键重试。

使用上文数据库环境变量和匹配制品。每次调用需要自己的新隔离数据库和仓库外新输出目录：

```sh
python3 scripts/verify_skill_promotion.py --smoke-only \
  --output /absolute/new/skill-smoke \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql

# Select a different fresh database before the full run.
python3 scripts/verify_skill_promotion.py \
  --output /absolute/new/skill-full \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql
```

两种模式均支持 `--maven-repository`。脚本管理应用及模型测试进程、应用源库迁移，PostgreSQL 仍由调用方管理。冒烟验证 R1 → R2 → R1 和原 Session 后续对话（八次模型请求、四次 READ）。完整模式增加排队及已发出响应的撤权、确认丢失后原键恢复、权限分离和新 JVM 身份恢复（十次模型请求、四次 READ）。重新受理已永久撤销 Release 时，原键返回已知的 409 RELEASE_ALREADY_REVOKED / NOT_ACCEPTED_THIS_ATTEMPT。

测试只为已明确检查的干净部署及受控 SSE 模型签发 `INTEGRATION_TEST_ONLY` 资格。不授予生产资格、业务 WRITE 权限、真实模型质量或多写入者在线升级兼容性。停止后切换部署需要可信的原资源所有者退出证明，本例不验证该拓扑。
