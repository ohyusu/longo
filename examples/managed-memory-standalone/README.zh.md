# Managed explicit Memory public consumer

[English](README.md) | 简体中文

这个独立应用使用公开 `ManagedApplications`、原 Managed Service、HTTP Client 和 PostgreSQL 事务域。Host 用普通 `prepare` 生成原 Agent 图，通过 `serve-memory` 显式组合 `MEMORY` 能力。没有新增 Memory 服务、配置格式、自动提取、向量检索或独立调度器。

本示例的 Provider 是可审查的受控 HTTP peer，只验证实际输入、来源传播与撤销边界；它不代表模型质量、完整 Memory 资格或竞争优势。

本示例验证同 owner 的双 Session、历史继承、原来源撤销，以及原数据库、Release、密钥和身份下的重启恢复。恢复不得新增模型调用。

## 固定安装制品后运行

将同一候选的 CF/Longo 依赖安装至 LONGO_MEMORY_M2 指定的 Maven 仓库，再分别从本目录和 host/ 执行：

```sh
mvn -Dmaven.repo.local="$LONGO_MEMORY_M2" package dependency:copy-dependencies
```

使用保存的固定有序 JAR classpath（包括应用 JAR）做 prepare、inspect、serve；不要在 prepare 后更换 classpath 内容。`$LONGO_MEMORY_HOST_CP` 和 `$LONGO_MEMORY_CLIENT_CP` 分别表示这两个独立应用的精确 classpath。Client POM 只有 Client 与 Jackson，无数据库或 Host 权限。

先为 peer 创建私有凭据文件和新证据目录配置，启动后从 `ready.json` 读取原 endpoint：

```json
{"schema":"example.memory-model-peer/1","port":0,"credentialFile":"/absolute/private/peer-token","evidenceDirectory":"/absolute/new/peer-evidence"}
```

```sh
python3 host/tools/memory_model_peer.py /absolute/peer-config.json
```

应用 definition 只有应用数据：

```json
{"schema":"example.managed-memory-definition/1","endpoint":"http://127.0.0.1:PORT/generate"}
```

```sh
java -cp "$LONGO_MEMORY_HOST_CP" example.managedmemory.ManagedMemoryHost /absolute/control prepare /absolute/definition.json /absolute/new/bundle
java -cp "$LONGO_MEMORY_HOST_CP" example.managedmemory.ManagedMemoryHost /absolute/control serve-memory /absolute/host.json
```

Host 使用当前 `cfa.managed-read-host/v1` 严格配置，完整字段参见 [通用作者文档](../managed-application-standalone/README.zh.md)。复用原 source、inbox/material keys、Release bundle 和 owner。该应用唯一模型凭据的逻辑身份为 `{"authorityId":"memory-peer","logicalId":"model"}`；其 `secret` 用既有 file/env secret 表达。业务 actor 至少授予独立的 `CREATE_SESSION`、`SUBMIT`、`READ`、`CONTRIBUTE_MEMORY`、`REVOKE_MEMORY_SOURCE`、`USE_MEMORY`，贡献和撤销不从 READ/USE 推导。权限配置按原方式在新 Host 进程生效。

Client 配置：

```json
{"schema":"example.managed-memory-http/1","sessionBaseUri":"http://127.0.0.1:PORT","credentialFile":"/absolute/private/business-token","issuerId":"memory-consumer","subjectId":"memory-owner","commandPrefix":"memory-original-01","controlDirectory":"/absolute/control"}
```

`sessionBaseUri` 按原 HTTP Client 指向 service base URI。`controlDirectory` 必须与 Host 首参一致；Host 在其 `provider-entries` 下写真实请求/响应，不改变请求或授权。

```sh
java -cp "$LONGO_MEMORY_CLIENT_CP" example.managedmemory.ManagedMemoryClient exercise /absolute/client.json /absolute/new/consumer-evidence
```

真实链路要求四次 Provider 调用：原 P；使用精确 claim A；没有显式 Memory 的 history-only B；撤销后的 clean。peer 检查 A 实际进入 Provider、B 实际继承 A、clean 排除被撤销派生内容且保留同一原 USER 消息。客户端通过同 owner 的两个 Session 贡献、使用、派生 `Output(B)` 并撤销原 P，验证 A 和派生 claim 均不可用、晚到贡献确定拒绝且原 key 未接纳。所有成功命令重放保持原回执。

停止并重启 Host 后，保持同一数据库、Release、密钥、actor/owner 与 commandPrefix，只更新 Client 实际监听地址；第二 JVM 只读原命令和原材料：

```sh
java -cp "$LONGO_MEMORY_CLIENT_CP" example.managedmemory.ManagedMemoryClient verify /absolute/client.json /absolute/consumer-evidence /absolute/new/recovery-result.json
```

验证阶段必须零新 Provider 调用；停止原 peer 后其 `result.json` 应记录四阶段全部通过。保留各阶段原 JSON、请求/响应、命令、JAR 哈希、进程身份和原失败，不以重新创建 Session 或重发新 key 修复失败。PG、Host、Provider 的创建与停止只由本次正式验证 owner 管理；源码不启动或停止已有数据库。
