# Managed Service 外部消费验收

[English](MANAGED_SERVICE.md) | 简体中文

Managed READ 消费验收通过薄 Java Client 和 HTTP 调用独立服务 JVM，使用两个专用 PostgreSQL 数据库与现有 CF Durable worker。控制恢复测试使用独立第三个数据库，直接调用实际 PostgreSQL 服务及 recoverOnce 接口；观察测试使用第四个数据库。测试模型输出固定结果，以便控制调用和故障发生的时机；工具实际读取 SQL 订单数据，另用 SQL 核对调用次数及业务表。

## 运行

需要 Java 21 或 25、PostgreSQL 17，以及与本仓库配套的 CF `2.0.0-SNAPSHOT` 本地制品。先按[配套依赖指南](../../../integrations/compileflow/README.zh.md)安装固定版本的 CF 源码制品，并继续使用同一个 Maven 仓库。下面的数据库必须是新建的专用测试数据库；fixture 创建迁移表、业务表和执行事实，不适用于业务数据库。

```sh
export JAVA_HOME=/path/to/jdk-25
export PATH="$JAVA_HOME/bin:$PATH"
export LONGO_MANAGED_TEST_URL_A=jdbc:postgresql://127.0.0.1:5432/cfa_managed_test_a
export LONGO_MANAGED_TEST_URL_B=jdbc:postgresql://127.0.0.1:5432/cfa_managed_test_b
export LONGO_MANAGED_CONTROL_TEST_URL=jdbc:postgresql://127.0.0.1:5432/cfa_managed_control_test
export LONGO_MANAGED_OBSERVATION_TEST_URL=jdbc:postgresql://127.0.0.1:5432/cfa_managed_observation_test
export LONGO_PROTOCOL_TEST_USER=postgres
# Set LONGO_PROTOCOL_TEST_PASSWORD for the local test database.
export LONGO_MANAGED_TEST_EVIDENCE=/absolute/path/to/test-evidence
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=ManagedV1ConsumerConformanceTest,ManagedControlRecoveryConformanceTest,ManagedObservationConformanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

A、B、CONTROL、OBSERVATION 必须是四个不同的专用数据库。未设置 A URL 时跳过 8 项消费者用例，未设置 CONTROL URL 时跳过 1 项控制恢复用例，未设置 OBSERVATION URL 时跳过 7 项观察用例；跳过不是通过。A 已设置但 B 缺失时消费者用例会失败。每次改变发布 classpath 后使用新的专用测试数据库，因为数据库会保留原执行域、发布和资格声明的身份，不能删除 guard 或重标旧材料以绕过校验。同一测试内的 SIGKILL/新 JVM 恢复使用同一数据库、发布与稳定主体。

## 场景与证据边界

| 用例 | 实际验证 |
|---|---|
| 类型化独立客户端 | 消费者单独使用 `--release 21` 编译，compile classpath 仅 API/Protocol/Client；运行只增加 Protocol 声明的 jackson-core。关闭借用 handle 后原提交继续，SIGKILL/新服务 JVM 后查回原 create/submit receipt，完成两轮 SQL 读取；严格输出/材料、固定页、非空事件、真实READ/APPLIED及公开effect-evidence、PARTIAL Effects 和缺失 Interaction 的类型错误均由公开 API 消费 |
| 正式 Main | 真实子 JVM 通过 ManagedServiceMain 加载受信 bootstrap，提供 HTTP create/submit/SQL 结果，正常关闭后宿主资源清理恰好一次 |
| 两轮只读工具 | HTTP create/submit、第二轮已提交历史、4 次模型与 2 次 SQL 工具调用、公开内容摘要/长度/真实值、业务表不变 |
| 同键并发 | 8 个客户请求得到同一原回执；改变 intent 拒绝；只执行一次 |
| 丢响应并强杀 | 代理收到实际 202 后丢弃下行响应；杀死服务 JVM；新 JVM 查到同一回执并完成一次执行 |
| 两个隔离域与固定观察 | Turn/command/material/cursor 跨域拒绝；commands/turns/interactions 原快照页在后续提交后字节不变；原 tail 返回新命令和 Turn 的非空真实事件，篡改 cursor 拒绝；新凭据保留原 owner，旧凭据不可读取 |
| 取消与接纳边界 | 首 Turn 实际 BOUND 后取得 CONTROL_AUTHORITY_ACK，SQL 证实原 Run、delivery_seq ≥ 1 与 CANCEL_CALL_ACK；后 Turn 被同一 Session gate 留在 QUEUED 并 SESSION_ATOMIC 取消；同库新 JVM 的真实 worker 推进最终 CANCELLED，原回执保留且零模型/工具调用；过期 deadline 与超出规范字节限额不占接纳槽 |
| 缺失历史部署 | 重启后原 create 回执仍可返回；新 key 在接纳前明确材料不可用，数据库接纳计数不变 |

另有 `ManagedControlRecoveryConformanceTest` 1 项实际 PG 恢复端口测试：三个稳定主体的控制命令超过单批上限 2；当前权限撤销使前两项保持 PENDING，但不饿死后项；恢复权限后原命令在原 Run 上取得 ACK，原回执字节不变、总 Run 数为 3、模型/工具调用为零。该测试直接调用既有 recoverOnce，不经过 HTTP，也不证明独立进程重启或 Run 已达最终终态；这些边界由上表相应用例分别验证。

## 审批写入、恢复及发布管理

Managed conformance 使用独立数据库、受控模型与真实服务/worker。推荐从 Longo 仓库根目录运行测试编排器：

先按[配对依赖指南](../../../integrations/compileflow/README.zh.md)准备制品，继续使用同一个终端。编排脚本会清除 `MAVEN_ARGS`，请显式传入该仓库。

```sh
python3 scripts/verify_managed_v2.py \
  --local-repository "$pair_dir/repository" \
  --java-home "$JAVA_HOME" \
  --postgres-bin /path/to/postgresql/bin \
  --with-v1 \
  --evidence /absolute/new/directory/outside-checkout
```

编排器创建并关闭自己拥有的 PostgreSQL 进程，输出每次运行的证据。使用 --test 和 --expected-tests 可选定单独的测试；精确选择范围以脚本参数和 JUnit 报告为准。不要将同名数据库复用于不同候选制品。

| 测试类 | 验证职责 |
|---|---|
| ManagedV2ConsumerConformanceTest | 精确批准、业务键、丢 ACK、同意/拒绝、权限撤销、期限和 Effect 披露 |
| ManagedV2CrashRecoveryConformanceTest | 独立进程强杀与原身份恢复 |
| RegisteredManagedHostConformanceTest | 受信 Host、固定发布及目标权限边界 |
| ManagedV3ReleaseConformanceTest | 原 Release 路由和不确定结果 |
| ManagedV3AdmissionConformanceTest | 在线 Release 接纳策略 |
| ManagedMainManagementConformanceTest | 正式 Main 的管理入口 |
| ManagedReleaseDependenciesConformanceTest | Release 依赖的精确查询和交接 |

测试类的环境变量和条件注解定义了实际数据库及场景范围。未提供环境变量导致的跳过不是通过；不能把单一测试的结果外推为其他故障窗口、JDK、生产角色或完整 Profile 的资格。

## 安全与结果判定

受控模型只证明协议和机制，不证明真实模型质量。业务执行证据以独立 SQL 事实、原 command receipt、原 Run 与 Effect 关联为准。已经派发但不可确认的写入保持 UNKNOWN；只读取原证据不得新增业务执行。所有候选的资格必须绑定实际制品、数据库、依赖与本次执行报告。
