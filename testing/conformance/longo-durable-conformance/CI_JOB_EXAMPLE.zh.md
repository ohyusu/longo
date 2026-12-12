# CI 作业工具：复用原 Effect 等待最终结果

[English](CI_JOB_EXAMPLE.md) | 简体中文

这个参考实现的工具契约是“为指定源码版本运行 CI，并返回最终结果”。CI 接受提交只说明作业已启动，不能提前作为工具成功交给模型。实现使用现有的 `DurableToolBinding.reconcile`；生产 Core 和 CF 无需新增状态或接口。

参考代码位于：

- [CiJobToolExample.java](src/test/java/io/github/ohyusu/longo/durable/conformance/CiJobToolExample.java)：绑定、原作业查询与取消。
- [CiJobToolConformanceTest.java](src/test/java/io/github/ohyusu/longo/durable/conformance/CiJobToolConformanceTest.java)：真实 Longo Host、CF Worker、PostgreSQL 与可重开的本地 CI 作业文件。

## 作者需要提供什么

作者实现业务特定的 `CiService`，负责提交、按原身份查询、取消原作业，以及将已验证的 CI 回调持久化。绑定组装只需一次：

```java
var binding = CiJobToolExample.bind(
        resolvedTool,
        implementationDigest,
        EffectRecoveryPlan.reconcile(
                1, 720, Duration.ofSeconds(5), Duration.ofHours(1)),
        ciClient,
        nativeEngine::getRun);
```

`Harness` 演示了 Host 构造时尚未取得 `nativeEngine` 的组装顺序。这里传入的读取函数必须查询原 CF Run，不能读取另建的业务取消标志。测试用 `completesRun()` 让 CI 最终结果直接完成本次 Agent 请求；普通工具也可以在确认后继续 Agent 循环。

这个封装集中处理了每个作者原本需要重复书写的 execute/reconcile 结果映射与取消检查。它仍是可复制的业务参考代码，并未成为通用挂起工具 API。

本例可以按原操作键查询并取消作业，所以对 `RUNNING` 作业采用有上限的核验。最终结果未确认时返回 `UNKNOWN`，核验预算耗尽后转人工。可回调的长任务优先选择[显式 Wait](../../../integrations/compileflow/longo-durable/ASYNC_BUSINESS_OPERATIONS.zh.md)。

## 事实与生命周期

| 事实 | 权威归属及处理 |
| --- | --- |
| 原作业身份 | `DurableEffectContext.idempotencyKey()`，即同一个 CF Effect ID。提交、查询、取消、回调都绑定这个身份及原输入。 |
| CI 已接受或仍在运行 | CI 作业事实已知，最终工具结果尚未确认。execute 返回 `UNKNOWN`，桥接层让原 Effect 进入冻结的 RECONCILE 策略；不会向模型提交最终失败。 |
| 回调先于 execute 返回 | CI 服务先持久化终态，再确认回调。下一次对账读取这个事实，不依赖尚未创建的 WaitToken 或内存回调表。 |
| 提交响应丢失 | 对账按原 Effect ID 查询。查不到也保持未知；示例不会重新提交，也不会把“未找到”当作“确定未执行”。 |
| Host 重开 | 新的 Host 和 CI 客户端读取相同的 CF、Agent 证据及外部作业事实，继续原 Effect。 |
| 取消 | 读取 CF 的首个持久停止意图，以同一个 stop intent 请求取消原作业。状态查询不可用时，仍可调用独立可用的取消接口；没有原停止意图不得取消。请求成功不等于作业已经取消。 |
| 取消后迟到成功 | 保留真实的作业成功结果，结算原 Effect。原 Run 的取消决定保持不变，Agent 不恢复执行。 |
| 长时间没有终态 | 对账次数或恢复期限耗尽后进入现有人工复核流程。作者需要按 CI 时长设置有限预算，不能把这条路径当成无限等待。 |

默认 `WAIT_CONFIRMED` 停止策略会保留未决 Effect，直到原作业结果得到确认。示例没有先完成“提交作业”的 Effect 再裸接一个 Wait，因此取消不会丢失仍在外部运行的作业身份。

外部 CI 必须支持稳定的客户端操作键和按该键查询，或者在业务接入层已有等价的持久关联。仅在响应里返回一个无法从原键查询的随机 job ID，响应丢失后就不足以完成这条恢复路径。客户端还必须绑定响应身份、拒绝输入冲突，并使用每次调用提供的 I/O 截止时间。

## 离线运行验证

测试不连接模型服务或真实远端 CI。它需要真实的本机 PostgreSQL 和已构建的配对 CF 依赖；“离线”指业务依赖受控，不表示省略数据库。

使用 JDK 21 或更高版本，从 Longo 根目录运行以下命令。`CF_SOURCE` 必须指向 [upstream.ref](../../../integrations/compileflow/upstream.ref) 固定提交的 CompileFlow 工作区，不能使用任意 SNAPSHOT。具体见[配套依赖指南](../../../integrations/compileflow/README.zh.md)；各项目使用自己的 Maven Wrapper。`LONGO_DURABLE_TEST_URL` 必须指向明确隔离的测试 PostgreSQL，测试角色需要 `CREATEDB`；每个用例创建随机数据库，保留现场供失败诊断，不清理其他数据库。

```bash
set -eu
export TEST_M2="$PWD/target/ci-job-example-maven-cache"
export CF_SOURCE="$PWD/../compileflow"
export CF_REV="$(cat integrations/compileflow/upstream.ref)"
mkdir -p "$TEST_M2"

(
  set -eu
  cd "$CF_SOURCE"
  test "$(git rev-parse HEAD)" = "$CF_REV"
  ./mvnw -B -ntp -Dmaven.repo.local="$TEST_M2" \
    -pl compileflow-durable/compileflow-durable-postgresql,compileflow-durable/compileflow-durable-runtime,compileflow-tbbpm \
    -am -DskipTests install
)

export LONGO_DURABLE_TEST_URL='jdbc:postgresql://127.0.0.1:15432/cfa_ci_fixture'
export LONGO_DURABLE_TEST_USER='cfa_ci_fixture'

./mvnw -B -ntp -Dmaven.repo.local="$TEST_M2" \
  -Pcompileflow-durable,compileflow-integration,compileflow-durable-conformance \
  -pl testing/conformance/longo-durable-conformance -am \
  -Dtest=CiJobToolConformanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

新 Maven 缓存首次需要下载构建依赖；缓存准备完成后，上述两次 Maven 调用均可加 `-o`。使用已有测试域时按其配置设置 `LONGO_DURABLE_TEST_PASSWORD`。没有测试 URL 时，JUnit 会跳过本类，不能把跳过视为验证通过。

四个场景分别在 COMPILED 和 INTERPRETED 模式运行：

1. 回调先于提交响应，重复相同回调幂等，冲突结果被拒绝；最终仍是同一个 Effect。
2. CI 持久接受后丢失响应，关闭 Host，重开 CI 客户端，在 Host 停机期间记录回调，再重开 Host 完成原任务。
3. 取消请求已记录但取消结果未确认，Run 尚不终结；重开后接受原作业的迟到成功，Effect 结算而 Run 保持取消。
4. 状态查询持续失败时先保留 UNKNOWN 和失败诊断；收到原 CF 停止意图后，通过独立可用的取消接口确认原作业取消，保持同一个 Effect、操作键、输入和 stop intent，仍只提交一次。

断言读取原生 `cf_durable_effect`，检查唯一 Effect、`dispatch_attempts=1`、实际对账次数、未决期间无人工复核及最终结算。业务文件另行检查实际提交调用数和作业数均为 1。测试输出 `CI_EXAMPLE` 行记录每个场景的原 Run/Effect 身份及实际计数。

## 明确的边界

本地 CI stub 用原子文件替换保存一个作业，测试只同时使用一个客户端实例；验证的是客户端与 Host 实例重开，不是多进程并发、断电恢复或真实 CI 接入认证。回调通过受控方法注入，未提供 HTTP Webhook 服务、签名校验或跨租户授权。

回调不会直接唤醒 CF。这里按冻结的 `recoveryDelay` 查询，因此观察延迟和查询成本真实存在。这是利用现有原语核对外部操作结果的参考实现，不是通用事件驱动等待、定时任务平台或任意 Java 调用栈续接能力。对于通过显式持久化 Wait 与回调处理正常异步业务进度的场景，见[异步业务操作示例](../../../examples/durable-async-operation-standalone/README.zh.md)。
