# Managed Child：应用装配与 HTTP 消费示例

[English](README.md) | 简体中文

这个独立应用通过公开 `ManagedApplications` 准备原 parent/target Release，通过既有 Managed Service 运行，并用 `AgentClient` 完成一条父子链：父 Turn 忙时接纳 child goal 1；`child_collect` 等待原子 Turn 的交付并在后继 Step 采用；同一 link 接纳 goal 2；父 Turn 采用两份原结果后完成。目标 Session 的 CREATE、独立 RunLimits UPDATE 和首个 SUBMIT 属于同一事务；follow-up 沿原 Session/configuration 提交独立子 Run。

Provider 是本目录的受控 HTTP peer。它检查真实请求、原 Run/ToolCall/goal、两次 collect 的真实输入，按固定阶段返回文本。它验证协议与来源链路，不衡量模型质量或任务泛化能力。

本示例验证两个 goal 的采用及 INITIALIZE/RESTORE；原身份恢复不得新增命令或模型调用。生产资格需独立验证。

## 当前能力边界

当前公开 Child 目标是一级子任务：目标必须是独立 Session/configuration authority，不能再声明 Child Session/goal 额度，也不能带独立 Memory 或 Context 配置。父子之间通过原交付、`child_collect` 与后继 Step 的采用证明连接；目标不继承父 Agent 的 Memory/Context，也没有递归子 Agent 树的公开保证。这是当前 `PostgresChildTarget` 实际校验的范围。

本目录的两个 goal 顺序执行、复用同一个 link；它不证明两个 child 同时 pending。多 child 并发、提交后 ACK 丢失、采用前崩溃和取消后的迟到结果由独立真实 PostgreSQL conformance fixture 验证，结果须绑定当次制品和日志，不能从本例的成功推导。

## 独立安装 JAR

Client 与 `host/` 各有独立 POM，没有仓库 parent。Client 只依赖 Client/Jackson；Host 依赖 Service 提供的公开作者入口。先按[配套依赖指南](../../integrations/compileflow/README.zh.md)将同一版本的 CF/Longo 制品安装到指定 Maven 仓库，然后分别构建：

```sh
mvn -Dmaven.repo.local="$LONGO_CHILD_M2" package dependency:copy-dependencies
mvn -f host/pom.xml -Dmaven.repo.local="$LONGO_CHILD_M2" package dependency:copy-dependencies
```

为两个应用各保存一个固定、有序、只含 JAR 的 classpath：应用 JAR 在首位，其后为该 POM 的依赖 JAR。下文以 `$LONGO_CHILD_CLIENT_CP`、`$LONGO_CHILD_HOST_CP` 表示。准备 Release 后不要更换、增添或重新编译这些 JAR；重启使用原 classpath 内容。`target/classes`、测试 classpath 和临时覆盖类不属于运行输入。

## Provider 与应用定义

先建立本次专用 control 目录及私有 token 文件。peer 配置如下，`evidenceDirectory` 必须尚不存在：

```json
{"schema":"example.child-model-peer/1","port":0,"credentialFile":"/absolute/private/model-token","evidenceDirectory":"/absolute/new/peer-evidence","controlDirectory":"/absolute/control"}
```

```sh
python3 host/tools/child_model_peer.py /absolute/peer.json
```

从 `peer-evidence/ready.json` 读取真实 endpoint，分别保存 parent 与 target 定义；它们只有应用数据，不选择类、插件或权限：

```json
{"schema":"example.managed-child-definition/1","role":"parent","endpoint":"http://127.0.0.1:PORT/generate"}
```

```json
{"schema":"example.managed-child-definition/1","role":"target","endpoint":"http://127.0.0.1:PORT/generate"}
```

公开作者入口的首参是 control 目录。准备 parent 时显式调用 `prepare-children`；普通 target 使用 `prepare`：

```sh
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control prepare-children /absolute/parent.json /absolute/new/parent-bundle
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control prepare /absolute/target.json /absolute/new/target-bundle
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control inspect /absolute/new/parent-bundle
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control open-check /absolute/new/parent-bundle /absolute/private/model-token
```

`open-check` 只校验原 bundle、当前 application JAR 和公开 factory 的资源打开/关闭；不访问数据库，也不调用模型。正式服务使用声明的凭据身份 `{"authorityId":"child-peer","logicalId":"model"}`。本示例 control 文件只协调受控 peer，不授予 Child 权限。

## 公开 Host 的首次启动与原身份恢复

本入口调用 `ManagedApplications.run(..., factory)` 的 `serve-children` 分支，仍由 `ManagedServiceMain` 管理原 Service、HTTP 与 CF workers。示例没有包内端点桥或第二个运行时。

完整字段见 [INITIALIZE 模板](host/config/initialize.template.json) 和 [RESTORE 模板](host/config/restore.template.json)。它们使用当前 `cfa.managed-read-host/v1` 配置，以闭合的 `children` 声明额度及目标。示例父 Session 只声明 `CHILD_SESSIONS`，不声明更新、暂停或前台 Publication。替换模板中的数据库/私有文件路径和两个真实 Release 引用；`defaultReleaseRef` 必须是 `prepare-children` parent，target 的 `releaseRef` 必须来自普通 `prepare`。

- 可选 `sessionControls` 只声明父 Session 的更新与暂停额度，`sessionForks` 也只作用于父 Session。Child 目标独立声明 `SESSION_UPDATES`（额度为 `1`）和 `TURN_PUBLICATION`：新 link 在原 CREATE/UPDATE/SUBMIT 事务中配置一次，follow-up 始终复用同一配置，不再次更新。目标不继承父 Session 的控制额度或 Fork；其权限、RunLimits、原 qualification 和配置 revision/digest 仍由既有 owner 校验。
- `children.targets[].actor` 沿原 Host 的 `{issuer,subject,kind}`，必须精确匹配 `auth.business`。目标 owner 和当前权限由这个受信配置提供；目标注册材料不额外授予权限。
- 四项 `runLimits` 是十进制字符串，通过原 UPDATE_SESSION 冻结。其余 RunLimits 沿原默认值，示例不声称任意预算字段均可配置。
- 首次 `children.state.mode` 为 `INITIALIZE`，`path` 必须不存在。装配保存实际 target descriptor 后才启动 workers；重启改为 `RESTORE`，使用同一原文件、数据库、Release、加密密钥、owner 与固定 JAR。
- Inbox/material 的 secret 文件存储 **32 字节密钥的规范 Base64 文本**，权限应为 `0600`；不是旧验证夹具的 raw32 文件。数据库密码、业务 token、模型 token 也使用原 file/env secret 形式。

数据库创建与生命周期由部署者负责。安装原迁移使用独立的 `cfa.managed-read-install/v1` 配置（只有 `schema`、`source`）；服务启动不代替安装：

```sh
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control admin-install /absolute/install.json
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control serve-children /absolute/host-initialize.json
```

首次启动成功后 state 文件采用 `cfa.managed-child-target-state/1`，恰有 `schema`、`targets`；每个 target 含 `targetId`、`bindingRef` 和原 `descriptor`。它是唯一发现与恢复材料。不要自行拼出 bindingRef、替换 descriptor 或通过删除原文件刷新 target scope。重启调用同一个 main 与 `host-restore.json`，不会重写原 state 字节。

## 公开消费者

Client 从 Host 保存的 `children.state.path` 读取实际 target 引用，以 `targetId` 选择精确成员。state 不是授权，也不是独立命令账本。此目录没有额外的 `target.json` marker。

Client 配置：

```json
{"schema":"example.managed-child-http/1","sessionBaseUri":"http://127.0.0.1:PORT","credentialFile":"/absolute/private/business-token","issuerId":"child-consumer","subjectId":"child-owner","commandPrefix":"original-child","controlDirectory":"/absolute/control","targetStateFile":"/absolute/child-target-state.json","targetId":"controlled-child"}
```

```sh
java -cp "$LONGO_CHILD_CLIENT_CP" example.managedchild.ManagedChildClient exercise /absolute/client.json /absolute/new/consumer-evidence
```

成功场景为 5 次 Provider 调用、3 个原 Run、1 个目标 Session、2 个 goal。Client 验证原 key 重放、同一 link 的 goal revision、原 CREATE/UPDATE/SUBMIT、完整交付材料、两次原 collect 和显式 `RunTranscript` 采用位置。保留返回的原命令、目标 descriptor、Release、配置、凭据和数据库。

停止并重启同一 Host 后，仅更新客户端配置中的服务地址。第二 JVM 用 READ/命令查询核原事实；不创建 Session、不提交新 key，也不补发 Provider 请求：

```sh
java -cp "$LONGO_CHILD_CLIENT_CP" example.managedchild.ManagedChildClient verify /absolute/client-restart.json /absolute/new/consumer-evidence /absolute/new/recovery-result.json
```

peer 退出时，`peer-evidence/result.json` 应记录 5 个阶段全部通过。消费者结果是协议层观察；数据库事务计数、保护材料证明与停止恢复资格仍需独立 oracle。发生 UNKNOWN 或失败时保留原事实，不能换新 key/Run 或刷新预算来把旧失败改成成功。

## 一次命令运行公开示例

构建两个独立 POM 并保存完整 JAR classpath 后，可让脚本创建自己的证据目录、私有示例凭据、受控 peer 与 Host/Client JVM。脚本只连接调用者提供的数据库、安装原迁移；不创建、启动或停止 PostgreSQL。必须使用本次专用数据库以及尚不存在的输出目录。

```json
{"schema":"example.managed-child-run/1","java":"/absolute/jdk25/bin/java","hostClasspathFile":"/absolute/host-classpath.txt","clientClasspathFile":"/absolute/client-classpath.txt","jdbcUrl":"jdbc:postgresql://127.0.0.1:PORT/OWNED_DATABASE","jdbcUser":"SOURCE_USER","jdbcPasswordFile":"/absolute/private/database-password"}
```

```sh
python3 host/tools/run_example.py /absolute/run-config.json /absolute/new/child-example
```

脚本从真实 `prepare` 输出生成两份 Host 配置，以 INITIALIZE 完成原链，再以 RESTORE 启动第二个 JVM，最后读取原身份并停止自己创建的进程。原请求、响应、命令、JAR 哈希、target state、重启结果和失败日志都保留在新目录；脚本不自动重试失败业务，也不换 key。

消费本次运行结果时，必须同时确认：脚本进程退出码为 `0`；同一新证据目录中的 `result.json` 可解析且 `passed` 严格为 `true`；`execution-report.xml` 可解析、包含完整轨迹的一个 testcase，且 JUnit 中零 failure/error、无跳过。任一文件缺失、读取失败或任一条件不满足，都不能报告场景通过；不能仅凭 `result.json`、JUnit 或终端文字中的一项判定。报告写入失败会使本次运行失败，两个文件不是原子发布事务。

重复中断下的有界收尾覆盖脚本已登记的长驻直接子进程 `peer`、`host`、`host-restart`；每个进程共用原 35 秒正常停止截止和随后 10 秒强制退出截止，中断不会刷新期限。同步 prepare/install/exercise/verify 命令仍由 `subprocess.run` 管理；上述收尾证据不扩展为所有 JVM 或未知后代均已回收。

通过结果适用于本次运行使用的制品、数据库和 HTTP 服务配置。
