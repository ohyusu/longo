# 企业身份与有界在线 READ

[English](README.md) | 简体中文

此独立 Maven 消费者使用公开 Managed application factory、现有 Session authority、原 CF 执行与真实 loopback 业务 HTTP API。不要求以此仓库作为 Maven parent。确定性模型及可变身份 authority 是受控验证 fixture，不授予生产部署资格。

以下应用入口区别于构建资格材料、通过内部 codec 写入证据的同版本验证代码。那些内部类型并非受支持应用 API。

## 生产接入

`ReviewedEnterpriseReadHost.launch(...)` 是经编译的装配示例。它接收原已准备 application、企业实际 factory 和 credential resolver、当前 access adapter、自有 PostgreSQL source 与 material protection、原有效 Profile、实际测量 runtime，以及带精确 compatibility/deployment 证据引用的既有 `RuntimeQualificationReader`。它委托给 `RegisteredManagedExecutionHost.createReviewedWithOnlineReads`；该路径仍要求原已审查 Skill 闭包、当前 ACTIVE 资格、匹配的实测 runtime 与有序 artifact，以及已批准的 clean/stopped-cutover 证据。不创建资格记录或审批。

同一个 `ManagedApplications.onlineAccess(...)` 对象同时安装到 runtime 和 `SessionContractSettings.effectDisclosure`。不得安装无关宽松披露策略。返回的 launch 可传入既有 `ManagedServiceMain.run`，后者先停止 HTTP 借用者和 worker，再关闭应用资源。示例传入的 source `DataSource` 为借用资源，仍由企业拥有。关闭 service 停止其本地借用者，不要求每个持久业务 operation 都达到终态。

用于应用检查与受控验证时，`ManagedApplications.launch(factory, config, access)` 提供更简单的 PREVIEW Host。其输出显式报告 `production qualification NOT_EVALUATED`。fixture 成功运行不改变此状态。

### 身份与当前 authority

使用企业已有认证与策略服务实现 `ManagedApplicationAccess`：

* `authenticate(token)` 为 HTTP 请求返回已验证的当前 `SessionPrincipal`。请求 body 的 actor、tenant、模型参数与 metadata 不建立该身份。
* `currentOwner(actor, ownerBindingRef)` 返回精确原稳定 owner 的当前权限。Token 轮换保持 issuer、subject、kind 和 owner binding 稳定。撤权或 authority 不可用时不返回权限。这些 callback 可能运行在原 source 事务边界，因此必须是有界本地/非阻塞策略读取；异步策略分发与时效保证属于企业 authority。
* `permitsRead(owner, target)` 检查完整当前业务资源。默认拒绝。`authenticateManagement` 独立且默认无 management identity。Child-owner resolution 显式且默认缺失。

注入 access adapter 时 Host 配置必须省略 `auth`。静态 token map 不得静默覆盖它。Longo 不新增 grant cache 或 token-to-owner 派生。每个相关决策都重新调用 callback；企业 authority 拥有返回决定的含义和时效。

### 精确资源与 reader 合同

声明带显式 `OnlineResource` 的在线 `Resource`：业务 kind、target authority、account、namespace、resource identity 和逻辑 credential。Host 绑定的 tenant/application 完成目标。这些字段属于原发布合同。`kind` 描述业务资源但不授予权限。

`Instance` 提供按精确已发布 READ tool 名称索引的 `OnlineReader` callback。runtime 从原已认证 Session/Run/Turn 及原 registration 提供 `OnlineReadRequest`。`onlineTool(...)` 创建的 direct tool handler 拒绝缺少该来源的调用。callback 必须使用绑定 resource 和可信 actor；名为 `resourceId` 的参数不能选择不同目标。本 fixture 在 HTTP 派发前通过冻结 tool schema 拒绝额外 actor/resource 参数。

首个合同使用有限的显式 resource scope 集合。应用在新外部 invocation 之前及 result adoption 时，要求对其声明的全部在线资源具有当前访问权限。它不表达任意行级授权。业务 API 仍在声明的有界资源内强制提供 actor 的当前行可见性。无界全局目标不得描述为逐行 grant。

`EnterpriseReadFactory` 展示真实 Java `HttpClient` callback：固定 URI、禁止 redirect、绝对 runtime deadline、流式接收字节限制、逐 dispatch 当前 credential 解析，以及从可信 request 构建 actor headers。`BusinessReportApi` 独立验证这些 credential、domain 和 actor。随附 loopback endpoint 和受控模型有意针对 fixture；企业提供自己的已安装 factory/API 和凭据。

callback 将原 HTTP future（含整个 body）的完成约束于 runtime deadline 与声明的 20 秒窗口中的较早者。`HttpRequest.timeout` 可能在收到响应 header 后不再覆盖交换。Credential 解析消耗同一原预算，并在派发前再次检查取消或到期。派发后超时或中断取消同一个 future，返回带 `STOP` 的 `UNKNOWN`；不发出替代 HTTP 调用。已完成响应仍是供当前 authority adoption 检查的观察。取消本地 HTTP 交换不能证明业务 server 完成了什么。

### 原版本、观察与采用

prepared release 保留原 definition、完整 factory 实现 artifact、有序 JAR 闭包、tool 声明、resource 和 credential 合同。open 在接纳 live handle 前重建并比较该精确 publication。reader dispatch 按原 release reference 和精确 durable tool binding 选择。不查询最新 factory、resource 或同名 reader。reader 可观察变化的业务数据并解析轮换凭据；其 selector、target 和 code contract 保持已发布原值。

当前 resource authority 在三个不同边界检查：

1. 新 model/tool 外部调用前，包括精确 tool dispatch。
2. 已观察结果被选择用于后继 Step 时。使用既有 Step-source adoption proof 和原 `cfa_durable_receipt` selection transaction，包括与已审查执行资格组合。
3. 披露历史 payload 或依赖 output page 时。保留引用及缓存 page token 不授予持续访问权限。

不能仅因 authority 在真实业务 response 在途时被撤销而丢弃 response。CF 保留原观察；Longo 的原 selection 记录 STOP，阻止该 response 进入另一模型调用。后来恢复权限不改写原已选择结果。撤权也不改写 command receipt 或抹除外部事实。

## 受控验证

完整 Managed 平台及此 HTTP client owner 使用 Java 21 或以上。先通过仓库正常已验证构建安装匹配 Longo artifacts，再构建此独立 consumer：

```bash
mvn -f examples/enterprise-read-standalone/pom.xml package dependency:copy-dependencies -DincludeScope=runtime
```

从包含此 consumer 及其 runtime 依赖的显式、固定、有序 JAR classpath 运行。不要使用 classes 目录，也不要在 prepare 与 launch 间改变 JAR 集合：publication 捕获这些精确 artifacts。

`EnterpriseReadHttpVerification` 无数据库地针对自有 loopback API 执行公开 reader callback。检查完整 response、header 与首字节后停滞的 body、中断且保留 interrupt flag、接收字节上限、派发前取消/到期。停滞 case 在关闭 client owner 时保持 server body 阻塞，因此 caller timeout 若留下运行中的 HTTP 交换则验证失败。每个已派发 case 要求恰好一次业务 HTTP 调用。以下命令施加外层进程 deadline。保留 JSON 输出，再运行独立 durable 集成验证。

对于 packaged platform，直接由保留的 `classpath.list` 构建 classpath。本例使用已创建的专用 loopback fixture 数据库：

```bash
(
set -e
export LONGO_MANAGED_PACKAGE=/absolute/path/to/managed-enterprise
export LONGO_CONSUMER_JAR="$PWD/examples/enterprise-read-standalone/target/enterprise-read-consumer-1.0.0.jar"
LONGO_READ_CLASSPATH="$(python3 - <<'PY'
import os
from pathlib import Path
package = Path(os.environ["LONGO_MANAGED_PACKAGE"]).resolve()
consumer = Path(os.environ["LONGO_CONSUMER_JAR"]).resolve()
jars = [consumer] + [
    package / line.strip()
    for line in (package / "classpath.list").read_text().splitlines()
    if line.strip()
]
if any(not jar.is_file() or jar.suffix != ".jar" for jar in jars):
    raise SystemExit("An original classpath artifact is missing")
if any(os.pathsep in str(jar) for jar in jars):
    raise SystemExit("A JAR path cannot be represented literally in the native classpath")
print(os.pathsep.join(str(jar) for jar in jars))
PY
)"
export LONGO_READ_CLASSPATH
python3 - <<'PY'
import os, subprocess
subprocess.run(["java", "-cp", os.environ["LONGO_READ_CLASSPATH"],
                "example.enterprise.EnterpriseReadHttpVerification"], check=True, timeout=20)
PY
: "${LONGO_READ_FIXTURE_PASSWORD:?set the password for the dedicated database owner}"
export LONGO_READ_FIXTURE_PASSWORD
java -cp "$LONGO_READ_CLASSPATH" example.enterprise.EnterpriseReadVerification \
  "$PWD/target/enterprise-read-verification-new" \
  jdbc:postgresql://127.0.0.1:5432/longo_read_example \
  longo_read_example LONGO_READ_FIXTURE_PASSWORD
java -cp "$LONGO_READ_CLASSPATH" example.enterprise.OriginalReadReleaseCheck \
  accept "$PWD/target/enterprise-read-verification-new/bundle"
)
```

每次运行使用新输出目录。对该 release 的后续读取或恢复，保持 consumer JAR、全部 platform JAR、顺序和生成的原 bundle 不变。新实现产生新 publication。受控 fixture 使用三次已接纳 HTTP READ。迟到 READ 必须有公开 lifecycle `FAILED`、原 Run emission code `read.resource-forbidden`、自身原 `tool` receipt 和独立 `tool:result` selection，且无第二模型调用。emission 检查验证原 digest 和 Run，再解码既有 `DurableStore.Envelope`；公开 lifecycle termination 与原业务 outcome 仍是独立 view。

`EnterpriseReadVerification` 接收四个参数：

```text
new-output-directory
jdbc:postgresql://127.0.0.1:<port>/longo_read_<run>
longo_read_<run>
FIXTURE_PASSWORD_ENVIRONMENT_NAME
```

数据库必须已存在、专用于该受控测试并由测试操作者拥有。此入口显式安装原 migrations、准备 release、通过 `ManagedAgentService.assemble` launch、执行公开 HTTP client，再停止本地 owner。它既不创建数据库也不停止 PostgreSQL。将其 JSON 结果及精确 artifact/source 指纹与测试运行一起保留。

消费者检查真实 HTTP report READ 和公开 material、错误 owner 拒绝、bearer 轮换且原 receipt 相同、resource 撤权后历史 material 与缓存 page 拒绝、业务 credential 轮换、模型 actor/resource 伪造、在新外部 dispatch 前拒绝，以及在途 response 以原 receipt 保留并具有独立 STOP selection 且无后继模型调用。只读 SQL 检查原 Run 及 receipt identity；SQL 不授予权限或编造结果。

`OriginalReadReleaseCheck accept <bundle>` 验证原 JAR 闭包仍可在无 live handle 下加载。用故意改变的 consumer JAR 副本执行 `OriginalReadReleaseCheck reject <bundle>`，验证同名实现不能替代原 release。为恢复保持原 JAR 不变。

同项目中的 `ManagedProgressVerification`、`ManagedProgressDisclosureVerification` 和 `ManagedOperationsVerification` consumer（存在时）针对独立自有数据库执行各自公开 progress 和原 operations 路由。每个 progress verifier 使用新 `longo_progress_<run>` 数据库，operations verifier 使用 `longo_operations_<run>`。每种情况 LOGIN role 必须拥有数据库且与数据库同名。输出是独立证据；一个 consumer 通过不替代其他 consumer。

## Local owner 生命周期

Local adoption 复用 `AgentHarness` 和已有 `HarnessAgent` 所有权合同。进程可共享不可变基础设施，同时为其逻辑 session/tenant 创建显式有界 owner；Agent owner 无需成为进程级 service singleton。Local session/turn 上限是生命周期接纳限制，而不是关闭借用 `SessionHandle` 就静默返还 slot 的池。关闭 handle 仅 detach，不取消、seal、删除或持久化其业务 session。

显式选择 owner 边界与限制，在关闭 owner 前停止借用者，在预期生命周期结束后创建全新 owner。需要跨进程存续的 session 使用 Durable/Managed。此变化不增加 Local registry、第二 history store 或替代生命周期状态机。
