# Managed Context 独立消费者

[English](README.md) | 简体中文

客户端经公开 Client 和 Session 契约消费 Managed Retrieval，不依赖仓库 parent 或 CF worker。独立 Host 与验收驱动使用同版本协议实现生成和校验材料，内部编码器不是应用扩展 API。本示例只验证声明的 Retrieval 场景。

客户端验证一条完整轨迹：

1. 创建显式声明检索策略的 PG Session，提交前台 Turn。
2. 在真实模型请求被门控时，8 次并发提交同一准备命令，验证原回执相同。
3. 来源读取开始后释放前台；观察 `publication=SEALED`、前台成功、整体仍 `RUNNING`。
4. 后继 Turn 完成时原来源仍 `RUNNING`；记录后继历史位置。
5. 释放原来源，观察原工作成功及旧 Run 结算，确认旧 publication 和后继历史均不被改写。
6. 新 Turn 通过 `SubmitRequest.withContext` 使用精确候选，验证实际回答、采用记录及 context revision。
7. 原 Host 正常停止并确认资源释放后，使用同数据库、密钥、发布包和依赖重新启动；第二 Client JVM 查询原5个命令、采用记录及输出材料，核对回执字节、原digest/长度/正文与入口计数未增加。

预期入口计数为 Provider 3、source 1、rank 1、Tool 0；三个原生 Run 完成。回执恢复、撤源、CAS、回滚和强杀窗口由对应的独立一致性测试验证。

## 构建与运行

在配套版本的公共制品完成安装后，从独立目录运行：

```sh
mvn -B package dependency:copy-dependencies -DoutputDirectory=target/runtime
java -cp 'target/managed-context-consumer-1.0.0.jar:target/runtime/*' \
  example.managedcontext.ManagedContextClient exercise client.json new-evidence
java -cp 'target/managed-context-consumer-1.0.0.jar:target/runtime/*' \
  example.managedcontext.ManagedContextClient verify client.json new-evidence recovery.json
```

`client.json` 严格包含以下字段；凭证保存在所引用的本地文件，输出中不记录凭证：

```json
{
  "schema": "example.managed-context-http/1",
  "sessionBaseUri": "http://127.0.0.1:8080",
  "credentialFile": "/absolute/path/business-token",
  "issuerId": "context-consumer",
  "subjectId": "context-owner",
  "policyId": "lookup",
  "commandPrefix": "managed-context-original",
  "controlDirectory": "/absolute/path/owned-controls"
}
```

服务实际地址直接采用 Host 的 `READY` URI，Client 自行添加 `/v1` 路由。原命令 scope/key 在重试和恢复时保持；运行失败后保留 `new-evidence`、原数据库和门控记录，不通过更换 key 伪装恢复成功。

## 受控 Host 的核验约定

这是应用示例的本地门控协议，不是产品 HTTP API。Host 必须使用真实注册的新 Context 图、原 CF worker 与 PG authority，并在实际入口记录以下事实：

| 门控/事实 | Host 行为 |
|---|---|
| 用户输入 `MANAGED_CONTEXT origin` | 实际 provider 入口创建 `origin-entered`，等 `origin-release` 后正常回答 |
| 策略 `lookup` 来源 | 实际 reader 入口创建 `source-entered`，等 `source-release` 后返回授权文档 `RETRIEVED_FACT: retention=30 days` |
| 用户输入 `MANAGED_CONTEXT successor` | 普通完成，不等待旧来源 |
| 用户输入 `MANAGED_CONTEXT adopt` | 检查实际模型请求中的检索正文及完整历史后缀，只有证据存在才回答 `RETRIEVED:30 days` |
| `probe.json` | 原子替换 JSON，`providerEntries`、`toolEntries`、`sourceReads`、`rankerEntries` 从实际入口递增；稳定观察期间字节保持不变 |

客户端只创建两个 release 文件；不会代 Host 生成 entered 记录或修改计数。所有门控必须位于本次专属目录，不能覆盖其他运行的记录。默认每个观察边界 40 秒；失败保留最后一次原观察，不自动扩大超时。

配套 `host/` 是单独的 POM 与服务 JVM，显式使用 `ManagedApplications.prepareContext` 和实际来源绑定；Client 的依赖不包含服务、PG 或 CF。受控模型 peer 通过真实 HTTP 接收模型输入，结果只验证传输与执行合同，不代表线上模型质量。
