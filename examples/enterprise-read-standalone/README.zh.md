# 企业身份认证与有界在线读取

[English](README.md) | 简体中文

本示例演示如何将企业认证、业务资源授权和 HTTP 读取工具接入 Managed Agent。它是独立 Maven 应用，使用公开 Managed application factory、原会话服务及 CompileFlow 执行，不需要继承本仓库的 POM。固定测试模型及可变权限服务用于验证行为，不授予生产部署资格。

下面的接入入口与项目内部生成资格材料、编解码证据的验证工具不同；内部验证类型不是应用 API。

## 生产接入方式

`ReviewedEnterpriseReadHost.launch(...)` 提供经过编译的装配示例。应用传入原准备好的发布应用、自有 factory 和凭据解析器、当前权限适配器、自有 PostgreSQL 数据源与材料保护、原生效 Profile、实测运行时，以及带原兼容性和部署证据引用的 `RuntimeQualificationReader`。它委托 `RegisteredManagedExecutionHost.createReviewedWithOnlineReads`，需要原已审查 Skill 闭包、当前 ACTIVE 资格、匹配的实测运行时和有序制品，以及获准的干净停止切换证据。示例不创建资格记录或审批。

在运行时和 `SessionContractSettings.effectDisclosure` 中使用同一个 `ManagedApplications.onlineAccess(...)`，不要另行配置宽松披露策略。返回的 launch 可以交给 `ManagedServiceMain.run`：先停止 HTTP 借用方和工作进程，再关闭应用资源。源 DataSource 仍由企业管理。停止服务不会要求所有持久业务操作先结束。

开发检查可使用较简单的 `ManagedApplications.launch(factory, config, access)` PREVIEW 宿主，其输出明确为 `production qualification NOT_EVALUATED`；测试通过不会改变这一状态。

### 身份与当前权限

使用企业现有认证及权限服务实现 `ManagedApplicationAccess`：

- `authenticate(token)` 为 HTTP 请求返回经验证的当前 `SessionPrincipal`。请求体中的 actor、tenant、模型参数和元数据不能授予身份。
- `currentOwner(actor, ownerBindingRef)` 返回原稳定 owner 的当前权限。轮换 token 时保持 issuer、subject、kind 及 owner binding 不变。撤权或权限服务不可用时不授予权限。这些回调可能在源事务中执行，应使用有明确上限的本地、非阻塞权限读取；异步策略分发与时效由企业保证。
- `permitsRead(owner, target)` 检查完整目标资源的当前权限，默认拒绝。`authenticateManagement` 单独认证管理身份，默认无身份；子任务 owner 解析也需显式提供。

注入权限适配器时，宿主配置必须省略 `auth`。静态 token 表不能覆盖它。Longo 不另建授权缓存，不从 token 自行派生 owner；每次相关决定重新调用回调，企业权限服务保证其含义和时效。

### 精确资源与读取契约

在线 `Resource` 通过 `OnlineResource` 声明业务类型、目标服务、账号、命名空间、资源标识及逻辑凭据。宿主绑定的 tenant/application 补全目标。它们属于原发布契约；`kind` 只描述资源，不授予权限。

`Instance` 按确切已发布 READ 工具名提供 `OnlineReader` 回调。运行时根据原已认证 Session/Run/Turn 和注册记录构造 `OnlineReadRequest`。`onlineTool(...)` 创建的直接处理函数拒绝没有该来源的调用。回调使用绑定资源及可信 actor，模型传入的 `resourceId` 不能选择另一目标。示例通过固定工具 schema 在 HTTP 派发前拒绝额外 actor/resource 参数。

当前契约使用有限的显式资源范围。新外部调用前及结果接纳时，要求对应用声明的所有在线资源有当前访问权限。它不表达任意逐行授权；业务 API 仍需在声明的资源范围内执行传入 actor 的当前行级权限。无界全局资源不能当作逐行授权使用。

`EnterpriseReadFactory` 使用 Java HttpClient，固定 URI、禁止重定向、使用绝对运行截止时间及流式接收字节上限，每次派发解析当前凭据，并从可信请求构造 actor 请求头。`BusinessReportApi` 独立校验凭据、执行域及 actor。自带的 loopback API 和测试模型仅用于示例，实际企业需提供自己的 factory、API 和凭据。

原 HTTP Future（包括完整响应体）必须在运行截止时间和 20 秒窗口中较早的时间前完成。仅使用 `HttpRequest.timeout` 可能无法约束响应头之后的接收。凭据解析也消耗这段预算，派发前再次检查取消与到期。派发后超时或中断，取消同一个 Future，返回 `UNKNOWN` 和 `STOP`，不另发请求。已经完成的响应仍保留用于当前权限接纳检查。本地取消 HTTP 交换不能说明业务服务实际完成了什么。

### 原版本、观察与采用

准备好的 Release 保留原定义、完整 factory 实现制品、有序 JAR 集合、工具声明、资源及凭据契约。打开时重新构造并核对原发布，再接纳运行时资源。读取按原 Release 和 Durable 工具绑定选择，不使用最新 factory、资源或同名 reader。业务数据和凭据可以变化，但选择器、目标和代码契约保持原发布值。

资源权限在三个位置检查：

1. 新模型或工具外部调用前，包括实际工具派发。
2. 已观察结果被选入后续步骤时。复用原步骤来源接纳证明及 `cfa_durable_receipt` 选择事务，并检查已审查的执行资格。
3. 披露历史正文及依赖输出页时。保留的引用或分页 token 不授予永久访问权限。

在途请求期间撤权不代表业务响应不存在。CompileFlow 保存原观察，Longo 的原选择记录 STOP，阻止该结果进入下一次模型调用。以后恢复权限不会改写已有决定，也不会改写命令回执或抹去外部事实。

## 受控验证

完整 Managed 平台及此 HTTP 客户端需要 Java 21 或以上。先[构建配套 CompileFlow 依赖](../../integrations/compileflow/README.zh.md)，按仓库验证构建安装匹配的 Longo 制品。使用配套构建的同一 Maven 仓库，在 Longo 源码根目录编译独立应用：

```bash
mvn -f examples/enterprise-read-standalone/pom.xml package dependency:copy-dependencies -DincludeScope=runtime
```

通过包含应用及运行时依赖的固定、有序 JAR classpath 运行，不使用 classes 目录，也不要在 prepare 和 launch 之间改变 JAR 集合。发布记录会绑定这些确切制品。

`EnterpriseReadHttpVerification` 不需要数据库，通过自有 loopback API 检查公开 reader 回调：完整响应、响应头和首字节后正文停滞、保留中断标记、接收字节上限、派发前取消或到期。正文停滞场景在关闭客户端时保持服务端阻塞，因此仅返回调用方超时、却没有停止 HTTP 交换的实现无法通过。每个已派发场景要求恰好一次业务 HTTP 请求。下面的命令还设置外层进程截止时间；保留 JSON 输出，再执行持久化集成验证。

使用安装包保留的 `classpath.list` 构建 classpath，预先创建专用 loopback 测试数据库：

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

每次使用新输出目录。后续读取或恢复同一 Release 时保持应用 JAR、平台 JAR、有序 classpath 及原 bundle 不变；修改实现应产生新发布。受控示例有三次已受理 HTTP 读取。迟到读取要求公开状态 `FAILED`、原 Run 的 emission code 为 `read.resource-forbidden`，保留原 `tool` 回执和独立 `tool:result` 选择，且不再调用下一次模型。检查验证原摘要和 Run，再解码 `DurableStore.Envelope`。公开终态与原业务结果仍是两项不同事实。

`EnterpriseReadVerification` 接受四个参数：

```text
new-output-directory
jdbc:postgresql://127.0.0.1:<port>/longo_read_<run>
longo_read_<run>
FIXTURE_PASSWORD_ENVIRONMENT_NAME
```

数据库必须已存在、仅供本测试使用并由测试操作者拥有。入口显式安装原迁移、准备 Release、通过 `ManagedAgentService.assemble` 启动服务、执行公开 HTTP 客户端，再关闭本地资源。它不创建数据库或停止 PostgreSQL。保留 JSON 结果及确切制品和源码指纹。

验证覆盖实际报告读取及公开材料、错误 owner 拒绝、Bearer 轮换后原回执不变、撤权后的历史材料和缓存页拒绝、业务凭据轮换、模型伪造 actor/resource、新派发前拒绝，以及在途响应保留原回执但 STOP、不进行后继模型调用。只读 SQL 检查原 Run 及回执标识，不授予权限或构造结果。

`OriginalReadReleaseCheck accept <bundle>` 检查原 JAR 集合是否仍可在不创建运行时资源的情况下加载。使用故意修改的应用 JAR 副本执行 `OriginalReadReleaseCheck reject <bundle>`，验证同名实现不能替代原发布。请保留原 JAR 用于恢复。

本项目还提供三个独立入口：`ManagedProgressVerification`、`ManagedProgressDisclosureVerification` 和 `ManagedOperationsVerification`。它们使用相同的四参数格式，分别验证公开进度预览及原操作恢复接口。每次进度验证使用新的 `longo_progress_<run>` 数据库，操作恢复验证使用 `longo_operations_<run>`；登录角色必须拥有数据库并与数据库同名。分别保存各自结果，不能用某一项通过代替其他项。

## Local 所有者的生命周期

Local 应用使用 `AgentHarness` 和 `HarnessAgent` 现有资源管理方式。一个进程可以共享不可变基础设施，按逻辑会话或租户创建有明确容量的 owner，不必把 Agent owner 设为整个进程的单例。Local 会话及轮次上限是生命周期内的接纳限制；关闭借用 `SessionHandle` 不会退还名额。关闭 handle 仅解除关联，不取消、封存、删除或持久化业务会话。

明确 owner 的范围和限制，先停止借用方再关闭 owner，原生命周期结束后创建新 owner。需要跨进程保留执行时选择 Durable/Managed。
