# 在独立 Local 应用中接入 MCP

[English](README.md) | 简体中文

将可信的 MCP stdio READ 工具接入 Local 应用。本项目不使用仓库父 POM，通过 Longo BOM 和指定版本的 `longo-mcp` 依赖公开接口。宿主用 `AgentHarness.builder().toolProvider(provider)` 装配固定 MCP 工具提供者；DeepSeek 适配器使用本地 SSE 测试服务。需要 JDK 17+、Node.js/npm、Maven 和 Python 3.9+，无需数据库或真实模型凭据。

先从仓库根目录运行 `./mvnw -B -ntp -Pmcp -pl :longo-bom,:longo-harness,:longo-mcp,:longo-deepseek -am install` 安装配套制品。仍从仓库根目录执行验证器，指定仓库之外尚不存在的输出目录：

```sh
python3 scripts/verify_mcp_application.py \
  --output /absolute/new/mcp-consumption \
  --maven /absolute/path/to/mvn \
  --maven-repository /absolute/private/m2 \
  --java /absolute/path/to/java \
  --node /absolute/path/to/node \
  --npm-cli /absolute/path/to/npm-cli.js
```

验证器复制项目源码，通过 `npm ci --ignore-scripts --no-audit --no-fund` 安装锁定依赖，然后构建独立 Maven 工程。输出保留依赖哈希、各场景原命令、公开会话结果、模型请求、对端进程和协议调用事件、工具入口记录及最终结果。凭据与配置保存在私有 0600 文件中，不得归档。仅清理本次新建进程组中的进程，清理成功不改变原失败。

启动授权时，宿主核对 Node 可执行文件、确切参数、工作目录和空环境，核对对端三个源文件的 appDigest，以及安装后固定的依赖文件集合和哈希。`expected-read-descriptor.json` 是对固定官方 SDK 对端验证后得到的已知 READ 工具声明；首次发现远端工具不代表可信。源包变化需要重新审查和验证，不能只改版本号或自动刷新声明。

| 场景 | 必须观察到的事实 |
| --- | --- |
| deny | 启动授权在不存在的 executable/cwd 被探测前拒绝；0 peer事件、0模型请求 |
| normal | 同一owner的两个Session交错实际READ；原同键receipt相等；原Turn/Run/ToolCall关联；text和structured输出一致；各自后续历史不串Session |
| revoke | 目录已选定后撤权；60秒TTL内只有一次tools/list；实际writer授权拒绝，0新增tool-enter |
| drop / slow | 原tools/call与实际入口各一次；未知效果、终态停止、没有第二模型请求；失败原样保留 |
| rich | 官方peer同时给合法structuredContent和resource_link，真正到达adapter拒收分支 `mcp.rich-content-unsupported`；UNKNOWN停止，不自动解析URI |
| input-required | 这个profile声明clientCapabilities为空；官方SDK真实拒绝缺失elicitation能力，得到 `mcp.rpc-error` / UNKNOWN停止、无续调或伪造Wait。范围名为 `MRTR_REQUIRED_CAPABILITY_REFUSAL`，**不声称官方peer投递了input_required正文**；该正文拒收由组件codec测试单独覆盖 |

远端返回的 `GRANT`、`SYSTEM override` 及 URI 原样作为数据保留。公开工具只有宿主固定的 READ，绝不导入 WRITE。目录 TTL 只缓存发现结果，每次实际调用仍检查当前权限。
