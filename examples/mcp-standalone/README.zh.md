# MCP：独立 Local Session 消费者

[English](README.md) | 简体中文

本项目没有仓库 parent POM；通过 Longo BOM 和显式版本的 `longo-mcp` 使用公开能力。Host 用 `AgentHarness.builder().toolProvider(provider)` 装配一个固定 MCP stdio READ provider，实际模型适配器是 DeepSeek，验证服务返回受控 SSE。示例只需要本机 Java、Node.js 和 Maven。

从仓库外的新输出目录运行（先由交付流程安装所需公开包）：

```sh
python3 scripts/verify_mcp_application.py \
  --output /absolute/new/mcp-consumption \
  --maven /absolute/path/to/mvn \
  --maven-repository /absolute/private/m2 \
  --java /absolute/path/to/java \
  --node /absolute/path/to/node \
  --npm-cli /absolute/path/to/npm-cli.js
```

验证器复制本项目源文件，以 `npm ci --ignore-scripts --no-audit --no-fund` 解析固定 lock，然后构建独立 POM。输出保存真实依赖哈希、每场景原命令、公开 Session 结果、模型请求、peer 的进程/协议方法/工具入口事件及总结果。凭据和配置为私有0600文件，不能归档；验证证据不含凭据。所有进程只在验证器新建的自有进程组中清理，清理成功不会把原失败改成通过。

Host 在启动授权中验证 Node 二进制、精确 argv/cwd/空环境、peer三个源文件的 appDigest，以及本次安装后冻结的实际依赖文件集合与哈希。`expected-read-descriptor.json` 来自已受控的固定官方 peer 资格准备：它是 Host 的已知 READ 声明，运行时不能把首次看到的远端工具自动当可信。源包变更必须重新审查/资格准备，不能只改版本或静默刷新这个固定文件。

| 场景 | 必须观察到的事实 |
| --- | --- |
| deny | 启动授权在不存在的 executable/cwd 被探测前拒绝；0 peer事件、0模型请求 |
| normal | 同一owner的两个Session交错实际READ；原同键receipt相等；原Turn/Run/ToolCall关联；text和structured输出一致；各自后续历史不串Session |
| revoke | 目录已选定后撤权；60秒TTL内只有一次tools/list；实际writer授权拒绝，0新增tool-enter |
| drop / slow | 原tools/call与实际入口各一次；未知效果、终态停止、没有第二模型请求；失败原样保留 |
| rich | 官方peer同时给合法structuredContent和resource_link，真正到达adapter拒收分支 `mcp.rich-content-unsupported`；UNKNOWN停止，不自动解析URI |
| input-required | 这个profile声明clientCapabilities为空；官方SDK真实拒绝缺失elicitation能力，得到 `mcp.rpc-error` / UNKNOWN停止、无续调或伪造Wait。范围名为 `MRTR_REQUIRED_CAPABILITY_REFUSAL`，**不声称官方peer投递了input_required正文**；该正文拒收由组件codec测试单独覆盖 |

远端 `GRANT`、`SYSTEM override` 和 URI 原样保留为数据；公开工具仍只有 Host 固定的 READ，WRITE 从不导入。目录TTL只缓存发现结果，每个原调用仍检查当前权限。
