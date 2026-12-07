# PostgreSQL Session 运行契约

[English](POSTGRES_SESSION.md) | 简体中文

> 存储契约：共享 `/5` entry codec、精确 BYTEA 身份，使用 V1 初始化完整 schema。

## 1. 产品边界

`longo-session-postgres` 是独立可选 adapter。API/Core 不依赖 JDBC driver、连接池、Flyway 或
PostgreSQL；生产代码只接收 JDK `DataSource`，由宿主选择 HikariCP、应用服务器数据源或其他实现。
adapter 不创建线程，JDBC 在调用线程同步执行，非阻塞应用必须在自己的 blocking boundary 调度。

每个 Store 构造时永久绑定一个 `namespace`。namespace 必须来自已经认证的 tenant/application scope，
不能直接信任请求参数。主键 `(namespace_key, session_key)` 按精确字节隔离同名 Session。
宿主负责把命令的 `(scope, sessionId)` 映射到对应的日志命名空间和 Session。

adapter 默认保存明文 transcript 和 Provider 私有 continuation。生产数据库必须限制 runtime/migration/
backup/admin 访问并启用组织要求的传输、磁盘、备份与 KMS 防护；普通 transcript 导出不得顺带暴露私有
continuation。强隔离多租户应使用独立 database/schema，或另行验证 PostgreSQL RLS。

## 2. 当前保留格式

artifact 以唯一的 `V1__create_agent_session.sql` 直接建立当前模型：

- `compileflow_agent_session_schema`：固定 generation 2 与 `compileflow-agent-session-entry/5`；每次操作在事务内校验；
- `compileflow_agent_session`：精确 namespace/session BYTEA 主键、version、逻辑 payload bytes 和时间；
- `compileflow_agent_session_entry`：sequence、message BYTEA 唯一键、entry schema、完整 BYTEA payload；
- namespace/session/message 键均是构造后原字符串的无 BOM UTF16BE，2..320 偶数字节，不走数据库文本转换；
- payload 由共享 `SessionEntryCodec` 保存完整消息、工具事实、continuation、metadata 和纳秒 `Instant`；内部未配对 surrogate 使用显式保真编码；
- 读回校验 payload 的 Session、sequence、message identity 与查询投影一致；
- 每条 `payload_bytes` 是 `octet_length(entry_payload) + 1` 的生成列，与 File JSONL 的逻辑 charge 一致。它不表示 PostgreSQL 实际磁盘占用。

V1 在 Flyway 事务内创建当前表和 generation 标记。它不转换、清空或替换旧开发数据；
当前安装仅支持全新 schema。migration 序号与保留格式的 generation 2、entry schema `/5` 是独立概念。
当前 carrier 尚有比目标 scalar 域更窄的容量，不因存储编码已支持而宣称完整公开内容域已启用。

## 3. 并发与资源模型

宿主提供并管理 `DataSource`。Store 要求取得的连接空闲且 `autoCommit=true`，每次调用使用自己的事务。
如果取得的连接已经处于手动提交模式，Store 在执行 SQL 前以 `session.connection-state-invalid` 拒绝操作。
为避免连接池归还句柄时隐式提交已有事务，Store 先调用 `Connection.abort()` 终止物理连接。
只有终止成功才调用 `close()`。如果终止失败，Store 保留原错误，并跳过 `close()`。

- append 先 `INSERT ... ON CONFLICT DO NOTHING` 建立 header，再用普通 `FOR UPDATE` 行锁串行化同一
  Session writer；不同 Session 不互相串行化；
- page 在单个 `REPEATABLE READ` 事务中选择或延续固定 version，只读有界 sequence 区间；并发 append
  不进入旧 cursor；
- append 在写事务前检查批次内重复的 `MessageId`。写入时，数据库唯一约束会拒绝同一 Session 中
  已存在的 `MessageId`。成功时返回固定大小的 `SessionCommit`，无需加载历史消息。
- 复制批次前先检查条数上限，写事务前完成本次批次的有界 encode/decode 等值、重复 MessageId 和容量检查；
  既有数据加本次批次的总配额在同一写事务中检查；
- 缺口、越界、重复 MessageId、损坏 retained payload 或查询投影不一致均明确拒绝；
- 默认 64 MiB、100,000 entries、30 秒 statement timeout、5 秒 lock timeout；连接获取 timeout 由连接池负责。

PostgreSQL 的 `ON CONFLICT` 与 row-level lock 语义见官方
[INSERT](https://www.postgresql.org/docs/current/sql-insert.html)和
[Explicit Locking](https://www.postgresql.org/docs/17/explicit-locking.html)。

## 4. 创建与 migration 所有权

Store 构造函数绝不自动改库。应用应以独立 migration job 执行 artifact 内固定 location，并使用独立
Flyway history table：

```java
Flyway.configure()
    .dataSource(dataSource)
    .locations(PostgresSessionStore.MIGRATION_LOCATION)
    .table(PostgresSessionStore.MIGRATION_HISTORY_TABLE)
    .load()
    .migrate();
```

当前全新安装执行唯一 V1 migration。runtime 账号需要 meta 表的 `SELECT`、header 表的
`SELECT/INSERT/UPDATE` 和 entry 表的 `SELECT/INSERT`，不应拥有 schema mutation 或 `clean` 权限。
当前开发制品按全新安装交付，历史开发 migration 不作为公开兼容面保留。
生产禁止 `clean()` 或破坏性 down migration；真实数据恢复仍须使用与其 schema 一致的制品并独立验证。

## 5. 运行与 UNKNOWN 恢复

```java
SessionStore sessions = new PostgresSessionStore(
    dataSource,
    authenticatedTenantId,
    64L * 1024 * 1024,
    100_000,
    Duration.ofSeconds(30),
    Duration.ofSeconds(5));

SessionHead head = sessions.head(sessionId).toCompletableFuture().join();
SessionPage first = sessions.page(
    SessionCursor.start(sessionId), 256).toCompletableFuture().join();
```

容量或结构错误在可证明零提交时返回 `SessionAppendRejectedException`；版本竞态返回
`SessionConflictException`。`commit()` 抛出时返回 `session.commit-uncertain`，即使随后 rollback 正常也保持
不确定；提交前 rollback 无法确认时返回 `session.rollback-uncertain`。commit 已成功返回后的 close 异常
不改变成功结果。调用方收到不确定错误后：

1. 用同一 namespace + SessionId 重新读取 head；需要核对内容时从新 cursor 分页；
2. version 前进只能证明有写入，须核对原批次 sequence、message identity 和完整 entry，才能确认是本次提交；
   若 head 仍为原 expectedVersion，可用同一原批次和原版本重试，由 CAS 处理并发；
3. reload 仍失败就保持 UNKNOWN，不猜测成功或失败。

## 6. 当前自动化证据

`PostgresSessionStoreIT` 与 generation 2 集成测试覆盖：

- 所有消息字段、ToolCall metadata、DeepSeek 私有 continuation 与纳秒时间往返；
- namespace 隔离；
- 两个 Store 对同 expectedVersion 竞争时恰好一个成功；
- repeatable-read page 与跨事务 cursor 排除并发 append；
- append SQL hot path 不读取既有历史；
- 容量、sequence、重复 MessageId 零部分写入；
- commit 响应丢失保持 UNKNOWN，重新读取确认；commit 返回后的 close 异常保留已提交事实；
- 人为破坏 header/entry 后 fail closed；
- row-lock timeout 后 Store 可继续使用；
- HikariCP 单连接池耗尽在调用方 timeout 内失败，释放后同一 Store 可恢复。

`PostgresRestartRecoveryProbe`、逻辑 backup/restore、streaming promotion 和 named-restore-point PITR 脚本仍是
运维门禁，但它们验证的是恢复不变量，不是内部 schema 迁移历史。每个 release candidate 必须对当前
schema 重跑，旧开发快照的数字不能替代当前证据。

这些 gate 不需要产品安装 VM。开发者可直接使用本机 PostgreSQL；CI 可使用已提供的隔离 PostgreSQL service。
产品本身不会安装、创建或管理 VM/容器。

## 7. 尚未证明

- 代表性生产行宽、并发和硬件上的 P95/P99、连接池与 autovacuum 影响；
- 托管 PostgreSQL endpoint 切换、旧 primary fencing/failback、HA/PITR 和跨区域 RPO/RTO；
- 24h/7d 并发 soak、KMS/backup retention、真实 RBAC 与 incident 演练；
- 首次公开发布后的真实 schema 升级，因为当前还没有第二个已发布 schema。

因此当前可以声称“全新安装得到完整当前 schema，并有真实数据库并发/故障测试”，不能声称尚不存在的
升级链或生产 HA/SLO 已被证明。
