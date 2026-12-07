# PostgreSQL 旧备份恢复演练

[English](POSTGRES_RECOVERY_DRILL.md) | 简体中文

恢复数据库只能恢复该备份时点的本地事实。外部业务可能已经完成，旧 Run、旧预算或
空 receipt 不能授权再次执行。恢复、应用工件兼容和原 writer 隔离归应用/部署层；
CF 内核继续只执行准确的 native Process 协议。

## 可重复的真实演练

`PostgresRestoreDrillConformanceTest#oldBackupRequiresWriterIsolationAndIndependentReceiptWatermarkBeforeRecovery`
实际调用 PostgreSQL 的 `pg_dump` 和 `pg_restore`，不使用模拟快照。每次由 UUID 创建并清理
三个专用数据库：CF+Longo source、CF+Longo restored、独立 business authority。只允许隔离和
删除本次创建的数据库，不修改管理 URL 指向的数据库或其他共享业务数据库。

1. 同事务受理一个完成型 Tool 的 Agent Run，模型只生成一次 Tool 调用。原生 Tool 处于
   RUNNING、目标业务尚未执行时，dump 全部 CF+Longo 表、schema 与 migration history。
2. 放行业务；独立 target 在自己的事务中提交 mutation、永久 receipt 和 watermark。
   source 的 Agent/Process/Session 完成，因此 source 与外部 authority 都比备份更新。
3. 关闭原 Host，撤销业务 target 的原 writer 能力，并将本次 source 数据库设置为
   `ALLOW_CONNECTIONS false`、终止 source 已有连接。验证旧 source 不可连接，晚到的
   原 writer 业务修改在 target 事务内被拒绝；此 fence 属于应用，不写入 CF schema。
4. 将旧 dump 恢复到另一个空库。验证原 admission 保持不变、Run 仍未完成、accepted prefix
   回到备份时点，Session 尚未 settle。构造恢复 Host，但不开启 worker。
5. UNKNOWN 或 UNVERIFIABLE 只保留待核实；不重派、不生成新业务 key，也不把空查询转换成
   OPERATION_NOT_EXECUTED。独立 authority 的 exact scope/resource/business key/intent receipt
   和 watermark 均验证后，才显式开启恢复 Host。
6. 旧 RUNNING Effect 进入已有 native reconciliation，通过原业务 result 完成；验证业务修改
   总计一次、模型总计一次、未 redispatch、投影/settle/release 完成，原 admission 仍可回放。

完成型 Tool 让本案例不需要恢复后的新模型调用。它不证明回滚 Provider 的本地计费记录就能
恢复实际额度；含 Provider 调用的生产恢复仍要核对独立计费事实并重新授权预算。

## 运行

预先启动一台本次测试专用的 PostgreSQL 17。管理角色需要创建/删除测试数据库、禁止测试
source 新连接并终止其连接的权限。应用及 migration 依赖由当前两仓配对构建提供。

```sh
export LONGO_RECOVERY_ADMIN_URL=jdbc:postgresql://127.0.0.1:53336/postgres
export LONGO_RECOVERY_ADMIN_USER=postgres
export LONGO_RECOVERY_ADMIN_PASSWORD=''
export LONGO_POSTGRES_BIN=/opt/homebrew/opt/postgresql@17/bin
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=PostgresRestoreDrillConformanceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`LONGO_POSTGRES_BIN` 可指向环境预装的匹配 PostgreSQL 工具目录。口令仅通过子进程环境传递，
不写入命令行或证据文件。缺少管理 URL 时测试被 JUnit 跳过；发布门禁必须拒绝该跳过结果。

每次执行保留 `target/postgres-restore-drill/<uuid>/`：

- `old-cf-cfa.dump`：实际用于 restore 的测试快照；只含本次虚构数据。
- `pg_dump.log`、`pg_restore.log`：实际工具执行结果。
- `evidence.json`：快照 SHA-256、accepted prefix 水位、业务水位、隔离/fence 结果、
  UNKNOWN/UNVERIFIABLE 阻断、dispatch/model/reconcile 计数和最终投影结论。
- Surefire XML：精确测试方法、时间、失败和跳过情况。

生产演练需要各真实 target 提供可验证的 writer fencing、幂等或准确结果查询。
没有这些能力的旧请求仍是 UNKNOWN/UNVERIFIABLE，应保持停止并交由业务核实。
本演练不能替代托管数据库 failover、网络分区、备份加密、跨区域恢复或长期容量验收。

## 提交确认与连接复用

备份演练不能替代日常提交的持久性。CF 的事务提交不能替另一个业务库或证据库刷盘；
每个拥有事务的组件都必须在对外确认前落实自己的提交合同。Longo 的模型记账、
业务 receipt、独立 evidence 写入和 target-only refund authority 在自己的事务中
仅把 `synchronous_commit=off` 提升为 `on`；local、remote_write、on、remote_apply
都已等待本机 WAL 刷盘，因此保留其原备库等待策略。设置只在本事务有效，
不修改连接池的永久默认值。借用 CF admission 事务的 evidence 写入继续由 CF 的原事务
负责，不另开事务或提前 commit。

模型记账和独立 evidence 写入在开启事务、执行第一条查询之前设置 READ COMMITTED，
完成后恢复借来连接的原隔离级别。不要把隔离级别设置移到持久性查询之后；
PostgreSQL 不允许在事务已有查询后改变该事务的隔离级别。

`PostgresAccountingCommitDurabilityConformanceTest` 使用真实 PostgreSQL，在 JDBC commit
前读取实际服务端设置。它覆盖 off、local、remote_write、on、remote_apply 五种连接初始值，
验证模型原 attempt、远端 WRITE 前的原意图登记、原业务 mutation 与 receipt，以及 SQL 失败
回滚；连接归还时必须恢复初始同步设置、REPEATABLE READ 和 auto-commit。
`PostgresEvidenceCommitDurabilityTest` 与 `TargetOnlyPostgresRefundAuthorityTest`
另行验证 evidence 和目标业务 authority 的自有提交边界。

运行本节回归必须显式提供指向隔离测试库的 `LONGO_DURABLE_TEST_URL`、
`LONGO_DURABLE_TEST_USER` 和相应测试所需的管理 URL；缺环境而 skipped 不能算通过。
这些测试证明事务设置、已提交原事实和连接恢复，不是断电、同步备库或主从切换演练。
`on` 按部署配置等待同步备库；仍需要正确的 `fsync`、存储和数据库拓扑。
提交 ACK 丢失仍是未知结果，必须查询原操作，不能据异常重派业务 WRITE。

参考 PostgreSQL 17 的 [WAL 配置](https://www.postgresql.org/docs/17/runtime-config-wal.html)、
[SET TRANSACTION](https://www.postgresql.org/docs/17/sql-set-transaction.html)
和 [set_config](https://www.postgresql.org/docs/17/functions-admin.html)。

## 容量和公平性的独立证据

现有 CF 回归已验证 dispatch/reconcile 容量隔离、预留 claim 槽、被阻塞调用下的余量获取、
活跃 runtime 容量加一仍完成、lease renewal 分块和公平性。它们与本演练共同检查有限资源下的
恢复路径，不提供吞吐、P99、RTO/RPO 或“生产压测已完成”的数值承诺。
